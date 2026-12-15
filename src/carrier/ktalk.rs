use anyhow::{anyhow, bail, Context, Result};
use async_trait::async_trait;
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{mpsc, Mutex, Notify, RwLock};
use tokio_tungstenite::tungstenite::{client::IntoClientRequest, http::HeaderValue, Message};
use tracing::{debug, info, warn};
use url::Url;
use uuid::Uuid;

use super::{CarrierLeg, LegHealth};

const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

const MAX_BATCH_RAW_BYTES: usize = 10_240;
const HI_TX_QUEUE_CAP: usize = 256;
const LO_TX_QUEUE_CAP: usize = 96;
const HUB_HI_TX_QUEUE_CAP: usize = 512;
const HUB_LO_TX_QUEUE_CAP: usize = 256;
const HUB_INBOUND_CAP: usize = 4096;
const SESSION_LANE_RX_CAP: usize = 1024;
const RX_QUEUE_CAP: usize = 2048;
const XMPP_PING_INTERVAL: Duration = Duration::from_secs(15);
const COLIBRI_PING_INTERVAL: Duration = Duration::from_secs(15);
const PEER_LATCH_TTL: Duration = Duration::from_secs(4);
const PEER_FALLBACK_TTL: Duration = Duration::from_secs(6);
const ROTATE_PERIOD_SECS: u64 = 120;
const MIN_SESSION_BEFORE_ROTATE_SECS: u64 = 15;

const HEALTH_CONNECTING: u8 = 0;
const HEALTH_UP: u8 = 1;
const HEALTH_DEGRADED: u8 = 2;
const HEALTH_REJOINING: u8 = 3;
const HEALTH_DOWN: u8 = 4;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KtalkRoomTarget {
    pub host: String,
    pub room_slug: String,
    pub origin: String,
    pub referer: String,
}

pub fn parse_room_url(raw: &str) -> Result<KtalkRoomTarget> {
    let trimmed = raw.trim();
    let parsed = Url::parse(trimmed).with_context(|| format!("parse ktalk room_url '{trimmed}'"))?;
    if parsed.scheme() != "https" && parsed.scheme() != "http" {
        bail!("ktalk room_url must use https://, got '{}'", parsed.scheme());
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| anyhow!("ktalk room_url missing host"))?
        .to_string();
    let room_slug = parsed
        .path_segments()
        .and_then(|mut s| s.find(|seg| !seg.is_empty()))
        .ok_or_else(|| anyhow!("ktalk room_url missing room path segment"))?
        .to_string();
    let origin = match parsed.port() {
        Some(p) => format!("{}://{}:{}", parsed.scheme(), host, p),
        None => format!("{}://{}", parsed.scheme(), host),
    };
    let referer = format!("{origin}/{room_slug}");
    Ok(KtalkRoomTarget {
        host,
        room_slug,
        origin,
        referer,
    })
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RoomInfoResp {
    conference_id: String,
    #[serde(default)]
    allow_anonymous: bool,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct AuthorizeSessionReq<'a> {
    name: &'a str,
    anonymous_secret: String,
    consent_on_create: bool,
    is_guest: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AuthorizeSessionResp {
    token: String,
}

#[derive(Debug, Serialize)]
struct ColibriEndpointMsgOut<'a> {
    #[serde(rename = "colibriClass")]
    colibri_class: &'static str,
    to: &'a str,
    #[serde(rename = "msgPayload")]
    msg_payload: BatchPayloadOut<'a>,
}

#[derive(Debug, Serialize)]
struct BatchPayloadOut<'a> {
    r: &'a str,
    role: &'a str,
    lane: usize,
}

#[derive(Default)]
pub struct RoomPeerFallback {
    latest: RwLock<Option<(String, Instant)>>,
}

impl RoomPeerFallback {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    async fn update(&self, ep: &str) {
        *self.latest.write().await = Some((ep.to_string(), Instant::now()));
    }

    async fn clear_if(&self, ep: &str) {
        let mut g = self.latest.write().await;
        if g.as_ref().map(|(k, _)| k.as_str()) == Some(ep) {
            *g = None;
        }
    }

    async fn get_fresh(&self) -> Option<String> {
        let g = self.latest.read().await;
        g.as_ref()
            .filter(|(_, seen)| seen.elapsed() <= PEER_LATCH_TTL)
            .map(|(ep, _)| ep.clone())
    }
}

#[derive(Default)]
struct PeerLatch {
    exact: Option<(String, Instant)>,
    fallback: Option<(String, Instant)>,
}

impl PeerLatch {
    fn update(&mut self, ep: &str, msg_lane: Option<u64>, my_lane: usize) {
        let now = Instant::now();
        self.fallback = Some((ep.to_string(), now));
        if msg_lane.is_none() || msg_lane == Some(my_lane as u64) {
            self.exact = Some((ep.to_string(), now));
        }
    }

    fn clear_all(&mut self) {
        self.exact = None;
        self.fallback = None;
    }

    fn clear_if(&mut self, ep: &str) {
        if self.exact.as_ref().map(|(k, _)| k.as_str()) == Some(ep) {
            self.exact = None;
        }
        if self.fallback.as_ref().map(|(k, _)| k.as_str()) == Some(ep) {
            self.fallback = None;
        }
    }

    async fn target(&self, room_fallback: &RoomPeerFallback, allow_broadcast: bool) -> Option<String> {
        if let Some((ep, seen)) = &self.exact {
            if seen.elapsed() <= PEER_LATCH_TTL {
                return Some(ep.clone());
            }
        }

        if allow_broadcast {
            return Some(String::new());
        }
        if let Some((ep, seen)) = &self.fallback {
            if seen.elapsed() <= PEER_FALLBACK_TTL {
                return Some(ep.clone());
            }
        }
        room_fallback.get_fresh().await
    }
}

#[derive(Debug, Deserialize)]
struct ColibriMsgIn {
    #[serde(rename = "colibriClass")]
    colibri_class: Option<String>,
    from: Option<String>,
    #[serde(rename = "msgPayload")]
    msg_payload: Option<serde_json::Value>,
    endpoint: Option<String>,
}

pub struct KtalkCarrier {
    name: String,
    max_bitrate_bps: u64,
    health: Arc<AtomicU8>,
    shutdown: Arc<AtomicBool>,
    hi_tx: mpsc::Sender<Vec<u8>>,
    lo_tx: mpsc::Sender<Vec<u8>>,
    rx_rx: Mutex<mpsc::Receiver<Vec<u8>>>,
}

impl KtalkCarrier {
    pub fn start(
        name: String,
        room_url: &str,
        display_name: String,
        max_bitrate_bps: u64,
        role_tag: &'static str,
        lane_id: usize,
        initial_delay: Duration,
        rotate_phase_sec: u64,
        room_fallback: Arc<RoomPeerFallback>,
    ) -> Result<Self> {
        let target = parse_room_url(room_url)?;
        let health = Arc::new(AtomicU8::new(HEALTH_CONNECTING));
        let shutdown = Arc::new(AtomicBool::new(false));
        let (hi_tx, hi_rx) = mpsc::channel::<Vec<u8>>(HI_TX_QUEUE_CAP);
        let (lo_tx, lo_rx) = mpsc::channel::<Vec<u8>>(LO_TX_QUEUE_CAP);
        let (rx_tx, rx_rx) = mpsc::channel::<Vec<u8>>(RX_QUEUE_CAP);

        let sup_name = name.clone();
        let sup_health = Arc::clone(&health);
        let sup_shutdown = Arc::clone(&shutdown);
        tokio::spawn(async move {
            if !initial_delay.is_zero() {
                tokio::time::sleep(initial_delay).await;
            }
            supervisor_loop(
                sup_name,
                target,
                display_name,
                role_tag,
                lane_id,
                rotate_phase_sec,
                room_fallback,
                sup_health,
                sup_shutdown,
                hi_rx,
                lo_rx,
                rx_tx,
            )
            .await;
        });

        Ok(Self {
            name,
            max_bitrate_bps,
            health,
            shutdown,
            hi_tx,
            lo_tx,
            rx_rx: Mutex::new(rx_rx),
        })
    }
}

#[async_trait]
impl CarrierLeg for KtalkCarrier {
    fn name(&self) -> &str {
        &self.name
    }

    fn max_bitrate_bps(&self) -> u64 {
        self.max_bitrate_bps
    }

    fn is_reliable(&self) -> bool {
        true
    }

    fn health(&self) -> LegHealth {
        match self.health.load(Ordering::Relaxed) {
            HEALTH_UP => LegHealth::Up,
            HEALTH_DEGRADED => LegHealth::Degraded,
            HEALTH_REJOINING => LegHealth::Rejoining,
            HEALTH_DOWN => LegHealth::Down,
            _ => LegHealth::Connecting,
        }
    }

    async fn send_packet(&self, pkt: Vec<u8>) -> Result<()> {
        if self.shutdown.load(Ordering::Relaxed) || self.health.load(Ordering::Relaxed) != HEALTH_UP {
            return Ok(());
        }
        if pkt.len() > MAX_BATCH_RAW_BYTES - 2 {
            warn!(leg = %self.name, len = pkt.len(), "ktalk dropping oversized packet");
            return Ok(());
        }
        match tokio::time::timeout(Duration::from_millis(250), self.lo_tx.send(pkt)).await {
            Ok(Ok(())) => Ok(()),
            _ => Ok(()),
        }
    }

    async fn send_priority(&self, pkt: Vec<u8>) -> Result<()> {
        if self.shutdown.load(Ordering::Relaxed) || self.health.load(Ordering::Relaxed) != HEALTH_UP {
            return Ok(());
        }
        if pkt.len() > MAX_BATCH_RAW_BYTES - 2 {
            return Ok(());
        }
        let _ = self.hi_tx.try_send(pkt);
        Ok(())
    }

    async fn recv_packet(&self) -> Result<Vec<u8>> {
        let mut rx = self.rx_rx.lock().await;
        match rx.recv().await {
            Some(pkt) => Ok(pkt),
            None => bail!("ktalk carrier '{}' closed", self.name),
        }
    }

    async fn close(&self) {
        self.shutdown.store(true, Ordering::Relaxed);
        self.health.store(HEALTH_DOWN, Ordering::Relaxed);
    }
}

#[allow(clippy::too_many_arguments)]
async fn supervisor_loop(
    name: String,
    target: KtalkRoomTarget,
    display_name: String,
    role_tag: &'static str,
    lane_id: usize,
    rotate_phase_sec: u64,
    room_fallback: Arc<RoomPeerFallback>,
    health: Arc<AtomicU8>,
    shutdown: Arc<AtomicBool>,
    hi_rx: mpsc::Receiver<Vec<u8>>,
    lo_rx: mpsc::Receiver<Vec<u8>>,
    rx_tx: mpsc::Sender<Vec<u8>>,
) {
    #[cfg(not(target_os = "ios"))]
    let http = match crate::ios_bypass::build_http_client(USER_AGENT) {
        Ok(c) => c,
        Err(e) => {
            warn!(leg = %name, err = %e, "ktalk failed to build HTTP client");
            health.store(HEALTH_DOWN, Ordering::Relaxed);
            return;
        }
    };

    let hi_rx = Arc::new(Mutex::new(hi_rx));
    let lo_rx = Arc::new(Mutex::new(lo_rx));
    let mut backoff = Duration::from_secs(1);

    while !shutdown.load(Ordering::Relaxed) {
        #[cfg(target_os = "ios")]
        let http = match crate::ios_bypass::build_http_client(USER_AGENT) {
            Ok(c) => c,
            Err(e) => {
                warn!(leg = %name, err = %e, "ktalk failed to build iOS bypass HTTP client");
                tokio::time::sleep(Duration::from_secs(1)).await;
                continue;
            }
        };
        let start = Instant::now();
        let planned_rotate = match run_session(
            &name,
            &http,
            &target,
            &display_name,
            role_tag,
            lane_id,
            rotate_phase_sec,
            Arc::clone(&room_fallback),
            &health,
            &shutdown,
            Arc::clone(&hi_rx),
            Arc::clone(&lo_rx),
            rx_tx.clone(),
        )
        .await
        {
            Ok(()) => {
                if shutdown.load(Ordering::Relaxed) {
                    break;
                }
                debug!(leg = %name, "ktalk proactive rotation, rejoining cleanly");
                true
            }
            Err(e) => {
                if shutdown.load(Ordering::Relaxed) {
                    break;
                }
                warn!(leg = %name, err = %e, "ktalk session error, rejoining");
                false
            }
        };

        if planned_rotate {
            backoff = Duration::from_secs(1);
            health.store(HEALTH_REJOINING, Ordering::Relaxed);
            tokio::time::sleep(Duration::from_millis(200)).await;
            continue;
        }

        if start.elapsed() > Duration::from_secs(30) {
            backoff = Duration::from_secs(1);
        }
        health.store(HEALTH_REJOINING, Ordering::Relaxed);

        let sleep_until = Instant::now() + backoff;
        while Instant::now() < sleep_until && !shutdown.load(Ordering::Relaxed) {
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
        backoff = (backoff * 2).min(Duration::from_secs(10));
    }

    health.store(HEALTH_DOWN, Ordering::Relaxed);
}

fn next_rotation_delay(phase_sec: u64) -> Duration {
    let now_s = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    let rem = (ROTATE_PERIOD_SECS + (phase_sec % ROTATE_PERIOD_SECS) - (now_s % ROTATE_PERIOD_SECS))
        % ROTATE_PERIOD_SECS;
    let wait = if rem < MIN_SESSION_BEFORE_ROTATE_SECS {
        115
    } else {
        rem
    };
    Duration::from_secs(wait.min(118))
}

#[allow(clippy::too_many_arguments)]
async fn run_session(
    name: &str,
    http: &reqwest::Client,
    target: &KtalkRoomTarget,
    display_name: &str,
    role_tag: &'static str,
    lane_id: usize,
    rotate_phase_sec: u64,
    room_fallback: Arc<RoomPeerFallback>,
    health: &Arc<AtomicU8>,
    shutdown: &Arc<AtomicBool>,
    hi_rx: Arc<Mutex<mpsc::Receiver<Vec<u8>>>>,
    lo_rx: Arc<Mutex<mpsc::Receiver<Vec<u8>>>>,
    rx_tx: mpsc::Sender<Vec<u8>>,
) -> Result<()> {

    let room_api = format!("{}/api/rooms/{}", target.origin, target.room_slug);
    let room_resp = http
        .get(&room_api)
        .header("Accept", "application/json")
        .header("Origin", &target.origin)
        .header("Referer", &target.referer)
        .send()
        .await
        .with_context(|| format!("GET {room_api}"))?;
    if !room_resp.status().is_success() {
        bail!("GET {} returned HTTP {}", room_api, room_resp.status());
    }
    let room_info: RoomInfoResp = room_resp
        .json()
        .await
        .context("decode /api/rooms JSON")?;
    if !room_info.allow_anonymous {
        bail!(
            "ktalk room '{}' does not allow anonymous participants",
            target.room_slug
        );
    }
    let conf_id = room_info.conference_id;

    let auth_api = format!("{}/api/authorize/session", target.origin);
    let auth_req = AuthorizeSessionReq {
        name: display_name,
        anonymous_secret: Uuid::new_v4().simple().to_string(),
        consent_on_create: false,
        is_guest: false,
    };
    let auth_resp = http
        .post(&auth_api)
        .header("Accept", "application/json")
        .header("Origin", &target.origin)
        .header("Referer", &target.referer)
        .json(&auth_req)
        .send()
        .await
        .with_context(|| format!("POST {auth_api}"))?;
    if !auth_resp.status().is_success() {
        bail!("POST {} returned HTTP {}", auth_api, auth_resp.status());
    }
    let auth: AuthorizeSessionResp = auth_resp
        .json()
        .await
        .context("decode /api/authorize/session JSON")?;

    let ws_scheme = if target.origin.starts_with("http://") {
        "ws"
    } else {
        "wss"
    };
    let xmpp_url = format!(
        "{}://{}/jitsi/xmpp-websocket?room={}&sessionToken={}",
        ws_scheme, target.host, conf_id, auth.token
    );
    let mut ws_req = xmpp_url.into_client_request()?;
    ws_req
        .headers_mut()
        .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("xmpp"));
    ws_req
        .headers_mut()
        .insert("Origin", HeaderValue::from_str(&target.origin)?);
    ws_req
        .headers_mut()
        .insert("User-Agent", HeaderValue::from_static(USER_AGENT));

    let (xmpp_ws, _) = tokio::time::timeout(
        Duration::from_secs(12),
        crate::ios_bypass::connect_ws(ws_req),
    )
    .await
    .context("xmpp websocket connect timeout")?
    .context("xmpp websocket connect")?;

    let (mut xmpp_tx, mut xmpp_rx) = xmpp_ws.split();

    xmpp_send(
        &mut xmpp_tx,
        "<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>",
    )
    .await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;

    xmpp_send(
        &mut xmpp_tx,
        "<auth xmlns='urn:ietf:params:xml:ns:xmpp-sasl' mechanism='ANONYMOUS'/>",
    )
    .await?;
    let sasl_resp = xmpp_recv_text(&mut xmpp_rx).await?;
    if !sasl_resp.contains("<success") {
        bail!("XMPP SASL ANONYMOUS failed: {}", sasl_resp);
    }

    xmpp_send(
        &mut xmpp_tx,
        "<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>",
    )
    .await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;

    xmpp_send(
        &mut xmpp_tx,
        "<iq id='bind1' type='set' xmlns='jabber:client'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/></iq>",
    )
    .await?;
    let bind_resp = xmpp_recv_text(&mut xmpp_rx).await?;
    let jid = extract_tag_text(&bind_resp, "jid")
        .ok_or_else(|| anyhow!("missing <jid> in bind response: {bind_resp}"))?;
    let nick = jid
        .rsplit('/')
        .next()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| anyhow!("invalid bound jid '{jid}'"))?
        .to_string();

    xmpp_send(
        &mut xmpp_tx,
        &format!(
            "<iq id='conf1' to='focus.meet.jitsi' type='set' xmlns='jabber:client'>\
             <conference xmlns='http://jitsi.org/protocol/focus' room='{conf_id}@muc.meet.jitsi'/>\
             </iq>"
        ),
    )
    .await?;

    xmpp_send(
        &mut xmpp_tx,
        &format!(
            "<presence to='{conf_id}@muc.meet.jitsi/{nick}' xmlns='jabber:client'>\
             <x xmlns='http://jabber.org/protocol/muc'/>\
             <c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://jitsi.org/jitsi-meet' ver='rtcmux-{nick}'/>\
             </presence>"
        ),
    )
    .await?;

    debug!(
        leg = %name,
        host = %target.host,
        room = %target.room_slug,
        nick = %nick,
        "ktalk joined MUC, waiting for peer & colibri-ws"
    );

    let peer_latch: Arc<RwLock<PeerLatch>> = Arc::new(RwLock::new(PeerLatch::default()));
    let mut colibri_handle: Option<tokio::task::JoinHandle<()>> = None;
    let (bridge_dead_tx, mut bridge_dead_rx) = mpsc::channel::<String>(4);
    let mut ping_tick = tokio::time::interval(XMPP_PING_INTERVAL);
    ping_tick.tick().await;
    let mut ping_seq: u64 = 0;

    let loop_res: Result<()> = loop {
        if shutdown.load(Ordering::Relaxed) {
            break Ok(());
        }

        tokio::select! {
            _ = ping_tick.tick() => {
                ping_seq += 1;
                let ping_stanza = format!(
                    "<iq id='xp{ping_seq}' to='meet.jitsi' type='get' xmlns='jabber:client'>\
                     <ping xmlns='urn:xmpp:ping'/></iq>"
                );
                if let Err(e) = xmpp_send(&mut xmpp_tx, &ping_stanza).await {
                    break Err(anyhow!("xmpp ping send failed: {e}"));
                }
            }
            Some(reason) = bridge_dead_rx.recv() => {
                health.store(HEALTH_REJOINING, Ordering::Relaxed);
                if reason == "rotate" {
                    break Ok(());
                }

                break Err(anyhow!("colibri-ws closed: {reason}"));
            }
            msg_opt = xmpp_rx.next() => {
                let msg = match msg_opt {
                    Some(Ok(m)) => m,
                    Some(Err(e)) => break Err(anyhow!("xmpp ws read error: {e}")),
                    None => break Err(anyhow!("xmpp ws EOF")),
                };
                match msg {
                    Message::Ping(p) => {
                        let _ = xmpp_tx.send(Message::Pong(p)).await;
                    }
                    Message::Close(_) => break Err(anyhow!("xmpp ws closed by server")),
                    Message::Text(text) => {
                        let s = text.as_str();

                        if s.contains("disco#info") && is_iq_get(s) {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let node_attr = extract_attr(s, "node")
                                    .map(|n| format!(" node='{n}'"))
                                    .unwrap_or_default();
                                let reply = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'>\
                                     <query xmlns='http://jabber.org/protocol/disco#info'{node_attr}>\
                                     <feature var='urn:xmpp:jingle:1'/>\
                                     <feature var='urn:xmpp:jingle:apps:rtp:1'/>\
                                     <feature var='urn:xmpp:jingle:apps:rtp:audio'/>\
                                     <feature var='urn:xmpp:jingle:apps:rtp:video'/>\
                                     <feature var='urn:xmpp:jingle:apps:dtls:0'/>\
                                     <feature var='urn:xmpp:jingle:transports:ice-udp:1'/>\
                                     <feature var='urn:ietf:rfc:5761'/>\
                                     <feature var='urn:ietf:rfc:5888'/>\
                                     <feature var='http://jitsi.org/tcc'/>\
                                     <feature var='https://jitsi.org/meet/jitsi-meet-source-name'/>\
                                     <feature var='http://jitsi.org/protocol/colibri'/>\
                                     </query></iq>"
                                );
                                xmpp_send(&mut xmpp_tx, &reply).await?;
                                debug!(leg = %name, "replied to Jicofo disco#info");
                            }
                        } else if s.contains("urn:xmpp:ping") && is_iq_get(s) {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let pong = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'/>"
                                );
                                xmpp_send(&mut xmpp_tx, &pong).await?;
                            }
                        } else if s.contains("session-initiate") {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let ack = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'/>"
                                );
                                xmpp_send(&mut xmpp_tx, &ack).await?;
                            }
                            if let Some(colibri_url) = extract_colibri_ws_url(s) {
                                debug!(leg = %name, "received Jicofo session-initiate, opening colibri-ws");
                                if let Some(h) = colibri_handle.take() {
                                    h.abort();
                                }
                                peer_latch.write().await.clear_all();

                                let c_name = name.to_string();
                                let c_origin = target.origin.clone();
                                let c_nick = nick.clone();
                                let c_health = Arc::clone(health);
                                let c_shutdown = Arc::clone(shutdown);
                                let c_hi_rx = Arc::clone(&hi_rx);
                                let c_lo_rx = Arc::clone(&lo_rx);
                                let c_rx_tx = rx_tx.clone();
                                let c_latch = Arc::clone(&peer_latch);
                                let c_room_fb = Arc::clone(&room_fallback);
                                let c_dead = bridge_dead_tx.clone();

                                colibri_handle = Some(tokio::spawn(async move {
                                    let res = run_colibri_ws(
                                        &c_name,
                                        &colibri_url,
                                        &c_origin,
                                        &c_nick,
                                        role_tag,
                                        lane_id,
                                        rotate_phase_sec,
                                        c_health,
                                        c_shutdown,
                                        c_hi_rx,
                                        c_lo_rx,
                                        c_rx_tx,
                                        c_latch,
                                        c_room_fb,
                                    )
                                    .await;
                                    match res {
                                        Ok(true) => {
                                            let _ = c_dead.send("rotate".to_string()).await;
                                        }
                                        Ok(false) => {
                                            let _ = c_dead.send("closed".to_string()).await;
                                        }
                                        Err(e) => {
                                            let _ = c_dead.send(e.to_string()).await;
                                        }
                                    }
                                }));
                            } else {
                                warn!(leg = %name, "session-initiate had no colibri-ws URL");
                            }
                        } else if s.contains("session-terminate") {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let ack = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'/>"
                                );
                                let _ = xmpp_send(&mut xmpp_tx, &ack).await;
                            }
                            info!(leg = %name, "received Jicofo session-terminate, waiting for peer");
                            if let Some(h) = colibri_handle.take() {
                                h.abort();
                            }
                            peer_latch.write().await.clear_all();
                            health.store(HEALTH_CONNECTING, Ordering::Relaxed);
                        } else if s.contains("<presence") && s.contains("unavailable") {
                            if let Some(from) = extract_attr(s, "from") {
                                if let Some(gone_nick) = from.rsplit('/').next() {
                                    peer_latch.write().await.clear_if(gone_nick);
                                    room_fallback.clear_if(gone_nick).await;
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
    };

    if let Some(h) = colibri_handle.take() {
        h.abort();
    }
    let _ = xmpp_tx.send(Message::Close(None)).await;
    loop_res
}

#[allow(clippy::too_many_arguments)]
async fn run_colibri_ws(
    name: &str,
    colibri_url: &str,
    origin: &str,
    self_nick: &str,
    role_tag: &'static str,
    lane_id: usize,
    rotate_phase_sec: u64,
    health: Arc<AtomicU8>,
    shutdown: Arc<AtomicBool>,
    hi_rx: Arc<Mutex<mpsc::Receiver<Vec<u8>>>>,
    lo_rx: Arc<Mutex<mpsc::Receiver<Vec<u8>>>>,
    rx_tx: mpsc::Sender<Vec<u8>>,
    peer_latch: Arc<RwLock<PeerLatch>>,
    room_fallback: Arc<RoomPeerFallback>,
) -> Result<bool> {
    let mut req = colibri_url.into_client_request()?;
    req.headers_mut()
        .insert("Origin", HeaderValue::from_str(origin)?);
    req.headers_mut()
        .insert("User-Agent", HeaderValue::from_static(USER_AGENT));

    let (ws, _) = tokio::time::timeout(
        Duration::from_secs(12),
        crate::ios_bypass::connect_ws(req),
    )
    .await
    .context("colibri-ws connect timeout")?
    .context("colibri-ws connect")?;

    let (mut ws_tx, mut ws_rx) = ws.split();
    health.store(HEALTH_UP, Ordering::Relaxed);
    let rotate_delay = next_rotation_delay(rotate_phase_sec);
    let rotate_at = tokio::time::Instant::now() + rotate_delay;
    debug!(leg = %name, nick = %self_nick, rotate_in_s = rotate_delay.as_secs(), "ktalk colibri-ws UP");

    let mut ping_tick = tokio::time::interval(COLIBRI_PING_INTERVAL);
    ping_tick.tick().await;

    let mut hi_guard = hi_rx.lock().await;
    let mut lo_guard = lo_rx.lock().await;
    let mut batch_buf = Vec::with_capacity(MAX_BATCH_RAW_BYTES);
    let mut b64_buf = String::with_capacity((MAX_BATCH_RAW_BYTES * 4) / 3 + 8);

    let res: Result<bool> = loop {
        if shutdown.load(Ordering::Relaxed) {
            break Ok(false);
        }

        tokio::select! {
            biased;
            maybe_hi = hi_guard.recv() => {
                let first = match maybe_hi {
                    Some(p) => p,
                    None => break Ok(false),
                };
                batch_buf.clear();
                append_batch_pkt(&mut batch_buf, &first);
                while let Ok(next_pkt) = hi_guard.try_recv() {
                    if batch_buf.len() + 2 + next_pkt.len() > MAX_BATCH_RAW_BYTES {
                        send_colibri_batch(&mut ws_tx, &batch_buf, &mut b64_buf, role_tag, lane_id, &peer_latch, &room_fallback, true).await?;
                        batch_buf.clear();
                    }
                    append_batch_pkt(&mut batch_buf, &next_pkt);
                }
                if !batch_buf.is_empty() {
                    send_colibri_batch(&mut ws_tx, &batch_buf, &mut b64_buf, role_tag, lane_id, &peer_latch, &room_fallback, true).await?;
                }
            }
            ws_item = ws_rx.next() => {
                match ws_item {
                    Some(Ok(Message::Text(txt))) => {
                        if let Ok(parsed) = serde_json::from_str::<ColibriMsgIn>(txt.as_str()) {
                            match parsed.colibri_class.as_deref() {
                                Some("EndpointMessage") => {
                                    let from = parsed.from.as_deref().unwrap_or("");
                                    if from == self_nick {
                                        continue;
                                    }
                                    if let Some(mp) = parsed.msg_payload.as_ref() {

                                        if mp.get("role").and_then(|v| v.as_str()) == Some(role_tag) {
                                            continue;
                                        }
                                        let msg_lane = mp.get("lane").and_then(|v| v.as_u64());
                                        if let Some(r_b64) = mp.get("r").and_then(|v| v.as_str()) {
                                            if let Ok(raw) = B64.decode(r_b64) {
                                                if !from.is_empty() {
                                                    peer_latch.write().await.update(from, msg_lane, lane_id);
                                                    room_fallback.update(from).await;
                                                }
                                                for pkt in unpack_batch(&raw) {
                                                    if rx_tx.send(pkt).await.is_err() {
                                                        break;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                Some("EndpointExpired") => {
                                    if let Some(ep) = parsed.endpoint.as_deref() {
                                        peer_latch.write().await.clear_if(ep);
                                        room_fallback.clear_if(ep).await;
                                    }
                                }
                                _ => {}
                            }
                        }
                    }
                    Some(Ok(Message::Ping(p))) => {
                        let _ = ws_tx.send(Message::Pong(p)).await;
                    }
                    Some(Ok(Message::Close(c))) => {
                        break Err(anyhow!("colibri-ws close frame: {:?}", c));
                    }
                    Some(Err(e)) => {
                        break Err(anyhow!("colibri-ws read error: {e}"));
                    }
                    None => {
                        break Err(anyhow!("colibri-ws EOF"));
                    }
                    _ => {}
                }
            }
            maybe_lo = lo_guard.recv() => {
                let first = match maybe_lo {
                    Some(p) => p,
                    None => break Ok(false),
                };
                batch_buf.clear();
                append_batch_pkt(&mut batch_buf, &first);

                while let Ok(next_pkt) = lo_guard.try_recv() {
                    if batch_buf.len() + 2 + next_pkt.len() > MAX_BATCH_RAW_BYTES {
                        send_colibri_batch(&mut ws_tx, &batch_buf, &mut b64_buf, role_tag, lane_id, &peer_latch, &room_fallback, false).await?;
                        batch_buf.clear();
                        append_batch_pkt(&mut batch_buf, &next_pkt);
                        break;
                    }
                    append_batch_pkt(&mut batch_buf, &next_pkt);
                }
                if !batch_buf.is_empty() {
                    send_colibri_batch(&mut ws_tx, &batch_buf, &mut b64_buf, role_tag, lane_id, &peer_latch, &room_fallback, false).await?;
                }
            }
            _ = ping_tick.tick() => {
                if let Err(e) = ws_tx.send(Message::Ping(Vec::new().into())).await {
                    break Err(anyhow!("colibri ping failed: {e}"));
                }
            }
            _ = tokio::time::sleep_until(rotate_at) => {

                health.store(HEALTH_REJOINING, Ordering::Relaxed);
                let drain_end = tokio::time::Instant::now() + Duration::from_millis(250);
                while let Ok(Some(Ok(Message::Text(txt)))) = tokio::time::timeout_at(drain_end, ws_rx.next()).await {
                    if let Ok(parsed) = serde_json::from_str::<ColibriMsgIn>(txt.as_str()) {
                        if parsed.colibri_class.as_deref() == Some("EndpointMessage") {
                            let from = parsed.from.as_deref().unwrap_or("");
                            if from != self_nick {
                                if let Some(mp) = parsed.msg_payload.as_ref() {
                                    if mp.get("role").and_then(|v| v.as_str()) != Some(role_tag) {
                                        if let Some(r_b64) = mp.get("r").and_then(|v| v.as_str()) {
                                            if let Ok(raw) = B64.decode(r_b64) {
                                                for pkt in unpack_batch(&raw) {
                                                    let _ = rx_tx.try_send(pkt);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                break Ok(true);
            }
        }
    };

    let _ = ws_tx.send(Message::Close(None)).await;
    res
}

async fn send_colibri_batch<S>(
    ws_tx: &mut S,
    raw_batch: &[u8],
    b64_buf: &mut String,
    role_tag: &'static str,
    lane_id: usize,
    peer_latch: &Arc<RwLock<PeerLatch>>,
    room_fallback: &RoomPeerFallback,
    allow_broadcast: bool,
) -> Result<()>
where
    S: SinkExt<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    let Some(to_target) = peer_latch.read().await.target(room_fallback, allow_broadcast).await else {
        return Ok(());
    };
    send_colibri_batch_to(ws_tx, &to_target, raw_batch, b64_buf, role_tag, lane_id).await
}

async fn send_colibri_batch_to<S>(
    ws_tx: &mut S,
    to_target: &str,
    raw_batch: &[u8],
    b64_buf: &mut String,
    role_tag: &'static str,
    lane_id: usize,
) -> Result<()>
where
    S: SinkExt<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    b64_buf.clear();
    B64.encode_string(raw_batch, b64_buf);
    let msg = ColibriEndpointMsgOut {
        colibri_class: "EndpointMessage",
        to: to_target,
        msg_payload: BatchPayloadOut {
            r: b64_buf,
            role: role_tag,
            lane: lane_id,
        },
    };
    let json = serde_json::to_string(&msg)?;
    ws_tx
        .send(Message::Text(json.into()))
        .await
        .context("colibri-ws send")?;
    Ok(())
}

#[derive(Debug, Clone)]
pub struct HubLaneSpec {
    pub name: String,
    pub room_url: String,
    pub display_name: String,
    pub max_bitrate_bps: u64,
    pub lane_id: usize,
    pub initial_delay: Duration,
    pub rotate_phase_sec: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct HubLaneStatus {
    pub id: usize,
    pub name: String,
    pub health: LegHealth,
}

pub struct InboundHubPkt {
    pub lane_id: usize,
    pub from: String,
    pub msg_lane: Option<u64>,
    pub pkt: Vec<u8>,
}

pub struct SessionRxItem {
    pub from: String,
    pub msg_lane: Option<u64>,
    pub pkt: Vec<u8>,
}

struct HubTxPkt {
    session_id: u64,
    pkt: Vec<u8>,
}

struct SessionPeerTable {
    lanes: Vec<PeerLatch>,
    room_fallback: Option<(String, Instant)>,
}

impl SessionPeerTable {
    fn new(num_lanes: usize) -> Self {
        Self {
            lanes: (0..num_lanes).map(|_| PeerLatch::default()).collect(),
            room_fallback: None,
        }
    }

    fn latch(&mut self, lane_id: usize, ep: &str, msg_lane: Option<u64>) {
        if ep.is_empty() {
            return;
        }
        let now = Instant::now();
        self.room_fallback = Some((ep.to_string(), now));
        if let Some(l) = self.lanes.get_mut(lane_id) {
            l.fallback = Some((ep.to_string(), now));
        }
        match msg_lane {
            Some(m) if (m as usize) < self.lanes.len() => {
                self.lanes[m as usize].exact = Some((ep.to_string(), now));
            }
            None => {
                if let Some(l) = self.lanes.get_mut(lane_id) {
                    l.exact = Some((ep.to_string(), now));
                }
            }
            _ => {}
        }
    }

    fn clear_if(&mut self, gone_ep: &str) {
        if self.room_fallback.as_ref().map(|(k, _)| k.as_str()) == Some(gone_ep) {
            self.room_fallback = None;
        }
        for l in &mut self.lanes {
            l.clear_if(gone_ep);
        }
    }

    fn resolve_target(&self, lane_id: usize) -> Option<String> {
        if let Some(l) = self.lanes.get(lane_id) {
            if let Some((ep, seen)) = &l.exact {
                if seen.elapsed() <= PEER_LATCH_TTL {
                    return Some(ep.clone());
                }
            }
            if let Some((ep, seen)) = &l.fallback {
                if seen.elapsed() <= PEER_FALLBACK_TTL {
                    return Some(ep.clone());
                }
            }
        }
        if let Some((ep, seen)) = &self.room_fallback {
            if seen.elapsed() <= PEER_LATCH_TTL {
                return Some(ep.clone());
            }
        }
        None
    }
}

struct KtalkHubLane {
    id: usize,
    name: String,
    max_bitrate_bps: u64,
    health: Arc<AtomicU8>,
    hi_tx: mpsc::Sender<HubTxPkt>,
    lo_tx: mpsc::Sender<HubTxPkt>,
}

pub struct KtalkMultiHub {
    lanes: Vec<Arc<KtalkHubLane>>,
    peers: Arc<std::sync::RwLock<HashMap<u64, SessionPeerTable>>>,
    shutdown: Arc<AtomicBool>,
}

impl KtalkMultiHub {
    pub fn start(specs: Vec<HubLaneSpec>) -> Result<(Arc<Self>, mpsc::Receiver<InboundHubPkt>)> {
        let (inbound_tx, inbound_rx) = mpsc::channel::<InboundHubPkt>(HUB_INBOUND_CAP);
        let peers = Arc::new(std::sync::RwLock::new(HashMap::new()));
        let shutdown = Arc::new(AtomicBool::new(false));
        let mut lanes = Vec::with_capacity(specs.len());

        for spec in specs {
            let target = parse_room_url(&spec.room_url)?;
            let health = Arc::new(AtomicU8::new(HEALTH_CONNECTING));
            let (hi_tx, hi_rx) = mpsc::channel::<HubTxPkt>(HUB_HI_TX_QUEUE_CAP);
            let (lo_tx, lo_rx) = mpsc::channel::<HubTxPkt>(HUB_LO_TX_QUEUE_CAP);

            let lane = Arc::new(KtalkHubLane {
                id: spec.lane_id,
                name: spec.name.clone(),
                max_bitrate_bps: spec.max_bitrate_bps,
                health: Arc::clone(&health),
                hi_tx,
                lo_tx,
            });
            lanes.push(lane);

            let sup_peers = Arc::clone(&peers);
            let sup_shutdown = Arc::clone(&shutdown);
            let sup_in = inbound_tx.clone();
            tokio::spawn(async move {
                if !spec.initial_delay.is_zero() {
                    tokio::time::sleep(spec.initial_delay).await;
                }
                hub_supervisor_loop(
                    spec.name,
                    target,
                    spec.display_name,
                    spec.lane_id,
                    spec.rotate_phase_sec,
                    sup_peers,
                    health,
                    sup_shutdown,
                    hi_rx,
                    lo_rx,
                    sup_in,
                )
                .await;
            });
        }

        let hub = Arc::new(Self {
            lanes,
            peers,
            shutdown,
        });
        Ok((hub, inbound_rx))
    }

    pub fn num_lanes(&self) -> usize {
        self.lanes.len()
    }

    pub fn lane_statuses(&self) -> Vec<HubLaneStatus> {
        self.lanes
            .iter()
            .map(|l| HubLaneStatus {
                id: l.id,
                name: l.name.clone(),
                health: health_u8_to_enum(l.health.load(Ordering::Relaxed)),
            })
            .collect()
    }

    pub fn register_session(&self, session_id: u64) {
        let mut g = self.peers.write().unwrap();
        g.insert(session_id, SessionPeerTable::new(self.lanes.len()));
    }

    pub fn unregister_session(&self, session_id: u64) {
        let mut g = self.peers.write().unwrap();
        g.remove(&session_id);
    }

    pub fn latch_peer(&self, session_id: u64, lane_id: usize, from_ep: &str, msg_lane: Option<u64>) {
        let mut g = self.peers.write().unwrap();
        if let Some(table) = g.get_mut(&session_id) {
            table.latch(lane_id, from_ep, msg_lane);
        }
    }

    pub fn resolve_target(&self, session_id: u64, lane_id: usize) -> Option<String> {
        let g = self.peers.read().unwrap();
        g.get(&session_id)?.resolve_target(lane_id)
    }

    pub fn create_session_legs(
        self: &Arc<Self>,
        session_id: u64,
        last_rx_unix_ms: Arc<AtomicU64>,
    ) -> (Vec<Arc<dyn CarrierLeg>>, Vec<mpsc::Sender<SessionRxItem>>) {
        let mut legs: Vec<Arc<dyn CarrierLeg>> = Vec::with_capacity(self.lanes.len());
        let mut senders = Vec::with_capacity(self.lanes.len());
        for lane in &self.lanes {
            let (tx, rx) = mpsc::channel::<SessionRxItem>(SESSION_LANE_RX_CAP);
            let leg = Arc::new(KtalkSessionLeg {
                session_id,
                lane_id: lane.id,
                hub: Arc::clone(self),
                lane: Arc::clone(lane),
                rx_rx: Mutex::new(rx),
                pending_peer: std::sync::Mutex::new(None),
                last_rx_unix_ms: Arc::clone(&last_rx_unix_ms),
                closed: AtomicBool::new(false),
                close_notify: Notify::new(),
            });
            legs.push(leg);
            senders.push(tx);
        }
        (legs, senders)
    }

    pub async fn shutdown(&self) {
        self.shutdown.store(true, Ordering::Relaxed);
        for l in &self.lanes {
            l.health.store(HEALTH_DOWN, Ordering::Relaxed);
        }
    }
}

struct KtalkSessionLeg {
    session_id: u64,
    lane_id: usize,
    hub: Arc<KtalkMultiHub>,
    lane: Arc<KtalkHubLane>,
    rx_rx: Mutex<mpsc::Receiver<SessionRxItem>>,
    pending_peer: std::sync::Mutex<Option<(String, Option<u64>)>>,
    last_rx_unix_ms: Arc<AtomicU64>,
    closed: AtomicBool,
    close_notify: Notify,
}

#[async_trait]
impl CarrierLeg for KtalkSessionLeg {
    fn name(&self) -> &str {
        &self.lane.name
    }

    fn max_bitrate_bps(&self) -> u64 {
        self.lane.max_bitrate_bps
    }

    fn is_reliable(&self) -> bool {
        true
    }

    fn health(&self) -> LegHealth {
        if self.closed.load(Ordering::Relaxed) || self.hub.shutdown.load(Ordering::Relaxed) {
            return LegHealth::Down;
        }
        health_u8_to_enum(self.lane.health.load(Ordering::Relaxed))
    }

    async fn send_packet(&self, pkt: Vec<u8>) -> Result<()> {
        if self.closed.load(Ordering::Relaxed)
            || self.hub.shutdown.load(Ordering::Relaxed)
            || self.lane.health.load(Ordering::Relaxed) != HEALTH_UP
        {
            return Ok(());
        }
        if pkt.len() > MAX_BATCH_RAW_BYTES - 2 {
            warn!(leg = %self.lane.name, len = pkt.len(), "ktalk dropping oversized packet");
            return Ok(());
        }
        let item = HubTxPkt {
            session_id: self.session_id,
            pkt,
        };
        match tokio::time::timeout(Duration::from_millis(250), self.lane.lo_tx.send(item)).await {
            Ok(Ok(())) => Ok(()),
            _ => Ok(()),
        }
    }

    async fn send_priority(&self, pkt: Vec<u8>) -> Result<()> {
        if self.closed.load(Ordering::Relaxed)
            || self.hub.shutdown.load(Ordering::Relaxed)
            || self.lane.health.load(Ordering::Relaxed) != HEALTH_UP
        {
            return Ok(());
        }
        if pkt.len() > MAX_BATCH_RAW_BYTES - 2 {
            return Ok(());
        }
        let _ = self.lane.hi_tx.try_send(HubTxPkt {
            session_id: self.session_id,
            pkt,
        });
        Ok(())
    }

    async fn recv_packet(&self) -> Result<Vec<u8>> {
        if self.closed.load(Ordering::Relaxed) {
            bail!("ktalk session leg closed");
        }
        let mut rx = self.rx_rx.lock().await;
        tokio::select! {
            _ = self.close_notify.notified() => {
                bail!("ktalk session leg closed")
            }
            item = rx.recv() => {
                match item {
                    Some(it) => {
                        *self.pending_peer.lock().unwrap() = Some((it.from, it.msg_lane));
                        Ok(it.pkt)
                    }
                    None => bail!("ktalk session leg channel closed"),
                }
            }
        }
    }

    fn on_rx_authenticated(&self) {
        if let Some((from, msg_lane)) = self.pending_peer.lock().unwrap().take() {
            self.hub
                .latch_peer(self.session_id, self.lane_id, &from, msg_lane);
            let now_ms = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_millis() as u64;
            self.last_rx_unix_ms.store(now_ms, Ordering::Relaxed);
        }
    }

    async fn close(&self) {
        if !self.closed.swap(true, Ordering::Relaxed) {
            self.close_notify.notify_waiters();
        }
    }
}

fn health_u8_to_enum(v: u8) -> LegHealth {
    match v {
        HEALTH_UP => LegHealth::Up,
        HEALTH_DEGRADED => LegHealth::Degraded,
        HEALTH_REJOINING => LegHealth::Rejoining,
        HEALTH_DOWN => LegHealth::Down,
        _ => LegHealth::Connecting,
    }
}

fn clear_peer_in_map(
    peers: &std::sync::RwLock<HashMap<u64, SessionPeerTable>>,
    gone_ep: &str,
) {
    let mut g = peers.write().unwrap();
    for table in g.values_mut() {
        table.clear_if(gone_ep);
    }
}

fn resolve_peer_in_map(
    peers: &std::sync::RwLock<HashMap<u64, SessionPeerTable>>,
    session_id: u64,
    lane_id: usize,
) -> Option<String> {
    let g = peers.read().unwrap();
    g.get(&session_id)?.resolve_target(lane_id)
}

#[allow(clippy::too_many_arguments)]
async fn hub_supervisor_loop(
    name: String,
    target: KtalkRoomTarget,
    display_name: String,
    lane_id: usize,
    rotate_phase_sec: u64,
    peers: Arc<std::sync::RwLock<HashMap<u64, SessionPeerTable>>>,
    health: Arc<AtomicU8>,
    shutdown: Arc<AtomicBool>,
    hi_rx: mpsc::Receiver<HubTxPkt>,
    lo_rx: mpsc::Receiver<HubTxPkt>,
    inbound_tx: mpsc::Sender<InboundHubPkt>,
) {
    let http = match reqwest::Client::builder()
        .user_agent(USER_AGENT)
        .timeout(Duration::from_secs(15))
        .build()
    {
        Ok(c) => c,
        Err(e) => {
            warn!(leg = %name, err = %e, "ktalk hub failed to build HTTP client");
            health.store(HEALTH_DOWN, Ordering::Relaxed);
            return;
        }
    };

    let hi_rx = Arc::new(Mutex::new(hi_rx));
    let lo_rx = Arc::new(Mutex::new(lo_rx));
    let mut backoff = Duration::from_secs(1);

    while !shutdown.load(Ordering::Relaxed) {
        let start = Instant::now();
        let planned_rotate = match run_hub_session(
            &name,
            &http,
            &target,
            &display_name,
            lane_id,
            rotate_phase_sec,
            Arc::clone(&peers),
            &health,
            &shutdown,
            Arc::clone(&hi_rx),
            Arc::clone(&lo_rx),
            inbound_tx.clone(),
        )
        .await
        {
            Ok(()) => {
                if shutdown.load(Ordering::Relaxed) {
                    break;
                }
                debug!(leg = %name, "ktalk hub proactive rotation, rejoining cleanly");
                true
            }
            Err(e) => {
                if shutdown.load(Ordering::Relaxed) {
                    break;
                }
                warn!(leg = %name, err = %e, "ktalk hub session error, rejoining");
                false
            }
        };

        if planned_rotate {
            backoff = Duration::from_secs(1);
            health.store(HEALTH_REJOINING, Ordering::Relaxed);
            tokio::time::sleep(Duration::from_millis(200)).await;
            continue;
        }

        if start.elapsed() > Duration::from_secs(30) {
            backoff = Duration::from_secs(1);
        }
        health.store(HEALTH_REJOINING, Ordering::Relaxed);

        let sleep_until = Instant::now() + backoff;
        while Instant::now() < sleep_until && !shutdown.load(Ordering::Relaxed) {
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
        backoff = (backoff * 2).min(Duration::from_secs(10));
    }

    health.store(HEALTH_DOWN, Ordering::Relaxed);
}

#[allow(clippy::too_many_arguments)]
async fn run_hub_session(
    name: &str,
    http: &reqwest::Client,
    target: &KtalkRoomTarget,
    display_name: &str,
    lane_id: usize,
    rotate_phase_sec: u64,
    peers: Arc<std::sync::RwLock<HashMap<u64, SessionPeerTable>>>,
    health: &Arc<AtomicU8>,
    shutdown: &Arc<AtomicBool>,
    hi_rx: Arc<Mutex<mpsc::Receiver<HubTxPkt>>>,
    lo_rx: Arc<Mutex<mpsc::Receiver<HubTxPkt>>>,
    inbound_tx: mpsc::Sender<InboundHubPkt>,
) -> Result<()> {

    let room_api = format!("{}/api/rooms/{}", target.origin, target.room_slug);
    let room_resp = http
        .get(&room_api)
        .header("Accept", "application/json")
        .header("Origin", &target.origin)
        .header("Referer", &target.referer)
        .send()
        .await
        .with_context(|| format!("GET {room_api}"))?;
    if !room_resp.status().is_success() {
        bail!("GET {} returned HTTP {}", room_api, room_resp.status());
    }
    let room_info: RoomInfoResp = room_resp
        .json()
        .await
        .context("decode /api/rooms JSON")?;
    if !room_info.allow_anonymous {
        bail!(
            "ktalk room '{}' does not allow anonymous participants",
            target.room_slug
        );
    }
    let conf_id = room_info.conference_id;

    let auth_api = format!("{}/api/authorize/session", target.origin);
    let auth_req = AuthorizeSessionReq {
        name: display_name,
        anonymous_secret: Uuid::new_v4().simple().to_string(),
        consent_on_create: false,
        is_guest: false,
    };
    let auth_resp = http
        .post(&auth_api)
        .header("Accept", "application/json")
        .header("Origin", &target.origin)
        .header("Referer", &target.referer)
        .json(&auth_req)
        .send()
        .await
        .with_context(|| format!("POST {auth_api}"))?;
    if !auth_resp.status().is_success() {
        bail!("POST {} returned HTTP {}", auth_api, auth_resp.status());
    }
    let auth: AuthorizeSessionResp = auth_resp
        .json()
        .await
        .context("decode /api/authorize/session JSON")?;

    let ws_scheme = if target.origin.starts_with("http://") {
        "ws"
    } else {
        "wss"
    };
    let xmpp_url = format!(
        "{}://{}/jitsi/xmpp-websocket?room={}&sessionToken={}",
        ws_scheme, target.host, conf_id, auth.token
    );
    let mut ws_req = xmpp_url.into_client_request()?;
    ws_req
        .headers_mut()
        .insert("Sec-WebSocket-Protocol", HeaderValue::from_static("xmpp"));
    ws_req
        .headers_mut()
        .insert("Origin", HeaderValue::from_str(&target.origin)?);
    ws_req
        .headers_mut()
        .insert("User-Agent", HeaderValue::from_static(USER_AGENT));

    let (xmpp_ws, _) = tokio::time::timeout(
        Duration::from_secs(12),
        crate::ios_bypass::connect_ws(ws_req),
    )
    .await
    .context("xmpp websocket connect timeout")?
    .context("xmpp websocket connect")?;

    let (mut xmpp_tx, mut xmpp_rx) = xmpp_ws.split();

    xmpp_send(
        &mut xmpp_tx,
        "<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>",
    )
    .await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;

    xmpp_send(
        &mut xmpp_tx,
        "<auth xmlns='urn:ietf:params:xml:ns:xmpp-sasl' mechanism='ANONYMOUS'/>",
    )
    .await?;
    let sasl_resp = xmpp_recv_text(&mut xmpp_rx).await?;
    if !sasl_resp.contains("<success") {
        bail!("XMPP SASL ANONYMOUS failed: {}", sasl_resp);
    }

    xmpp_send(
        &mut xmpp_tx,
        "<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>",
    )
    .await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;
    let _ = xmpp_recv_text(&mut xmpp_rx).await?;

    xmpp_send(
        &mut xmpp_tx,
        "<iq id='bind1' type='set' xmlns='jabber:client'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/></iq>",
    )
    .await?;
    let bind_resp = xmpp_recv_text(&mut xmpp_rx).await?;
    let jid = extract_tag_text(&bind_resp, "jid")
        .ok_or_else(|| anyhow!("missing <jid> in bind response: {bind_resp}"))?;
    let nick = jid
        .rsplit('/')
        .next()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| anyhow!("invalid bound jid '{jid}'"))?
        .to_string();

    xmpp_send(
        &mut xmpp_tx,
        &format!(
            "<iq id='conf1' to='focus.meet.jitsi' type='set' xmlns='jabber:client'>\
             <conference xmlns='http://jitsi.org/protocol/focus' room='{conf_id}@muc.meet.jitsi'/>\
             </iq>"
        ),
    )
    .await?;

    xmpp_send(
        &mut xmpp_tx,
        &format!(
            "<presence to='{conf_id}@muc.meet.jitsi/{nick}' xmlns='jabber:client'>\
             <x xmlns='http://jabber.org/protocol/muc'/>\
             <c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://jitsi.org/jitsi-meet' ver='rtcmux-{nick}'/>\
             </presence>"
        ),
    )
    .await?;

    debug!(leg = %name, host = %target.host, room = %target.room_slug, nick = %nick, "ktalk hub joined MUC");

    let mut colibri_handle: Option<tokio::task::JoinHandle<()>> = None;
    let (bridge_dead_tx, mut bridge_dead_rx) = mpsc::channel::<String>(4);
    let mut ping_tick = tokio::time::interval(XMPP_PING_INTERVAL);
    ping_tick.tick().await;
    let mut ping_seq: u64 = 0;

    let loop_res: Result<()> = loop {
        if shutdown.load(Ordering::Relaxed) {
            break Ok(());
        }

        tokio::select! {
            _ = ping_tick.tick() => {
                ping_seq += 1;
                let ping_stanza = format!(
                    "<iq id='xp{ping_seq}' to='meet.jitsi' type='get' xmlns='jabber:client'>\
                     <ping xmlns='urn:xmpp:ping'/></iq>"
                );
                if let Err(e) = xmpp_send(&mut xmpp_tx, &ping_stanza).await {
                    break Err(anyhow!("xmpp ping send failed: {e}"));
                }
            }
            Some(reason) = bridge_dead_rx.recv() => {
                health.store(HEALTH_REJOINING, Ordering::Relaxed);
                if reason == "rotate" {
                    break Ok(());
                }
                break Err(anyhow!("colibri-ws closed: {reason}"));
            }
            msg_opt = xmpp_rx.next() => {
                let msg = match msg_opt {
                    Some(Ok(m)) => m,
                    Some(Err(e)) => break Err(anyhow!("xmpp ws read error: {e}")),
                    None => break Err(anyhow!("xmpp ws EOF")),
                };
                match msg {
                    Message::Ping(p) => {
                        let _ = xmpp_tx.send(Message::Pong(p)).await;
                    }
                    Message::Close(_) => break Err(anyhow!("xmpp ws closed by server")),
                    Message::Text(text) => {
                        let s = text.as_str();
                        if s.contains("disco#info") && is_iq_get(s) {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let node_attr = extract_attr(s, "node")
                                    .map(|n| format!(" node='{n}'"))
                                    .unwrap_or_default();
                                let reply = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'>\
                                     <query xmlns='http://jabber.org/protocol/disco#info'{node_attr}>\
                                     <feature var='urn:xmpp:jingle:1'/>\
                                     <feature var='urn:xmpp:jingle:apps:rtp:1'/>\
                                     <feature var='urn:xmpp:jingle:apps:rtp:audio'/>\
                                     <feature var='urn:xmpp:jingle:apps:rtp:video'/>\
                                     <feature var='urn:xmpp:jingle:apps:dtls:0'/>\
                                     <feature var='urn:xmpp:jingle:transports:ice-udp:1'/>\
                                     <feature var='urn:ietf:rfc:5761'/>\
                                     <feature var='urn:ietf:rfc:5888'/>\
                                     <feature var='http://jitsi.org/tcc'/>\
                                     <feature var='https://jitsi.org/meet/jitsi-meet-source-name'/>\
                                     <feature var='http://jitsi.org/protocol/colibri'/>\
                                     </query></iq>"
                                );
                                xmpp_send(&mut xmpp_tx, &reply).await?;
                            }
                        } else if s.contains("urn:xmpp:ping") && is_iq_get(s) {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let pong = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'/>"
                                );
                                xmpp_send(&mut xmpp_tx, &pong).await?;
                            }
                        } else if s.contains("session-initiate") {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let ack = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'/>"
                                );
                                xmpp_send(&mut xmpp_tx, &ack).await?;
                            }
                            if let Some(colibri_url) = extract_colibri_ws_url(s) {
                                debug!(leg = %name, "ktalk hub received session-initiate, opening colibri-ws");
                                if let Some(h) = colibri_handle.take() {
                                    h.abort();
                                }
                                let c_name = name.to_string();
                                let c_origin = target.origin.clone();
                                let c_nick = nick.clone();
                                let c_health = Arc::clone(health);
                                let c_shutdown = Arc::clone(shutdown);
                                let c_hi_rx = Arc::clone(&hi_rx);
                                let c_lo_rx = Arc::clone(&lo_rx);
                                let c_in = inbound_tx.clone();
                                let c_peers = Arc::clone(&peers);
                                let c_dead = bridge_dead_tx.clone();

                                colibri_handle = Some(tokio::spawn(async move {
                                    let res = run_hub_colibri_ws(
                                        &c_name,
                                        &colibri_url,
                                        &c_origin,
                                        &c_nick,
                                        lane_id,
                                        rotate_phase_sec,
                                        c_health,
                                        c_shutdown,
                                        c_hi_rx,
                                        c_lo_rx,
                                        c_in,
                                        c_peers,
                                    )
                                    .await;
                                    match res {
                                        Ok(true) => {
                                            let _ = c_dead.send("rotate".to_string()).await;
                                        }
                                        Ok(false) => {
                                            let _ = c_dead.send("closed".to_string()).await;
                                        }
                                        Err(e) => {
                                            let _ = c_dead.send(e.to_string()).await;
                                        }
                                    }
                                }));
                            }
                        } else if s.contains("session-terminate") {
                            if let (Some(id), Some(from)) = (extract_attr(s, "id"), extract_attr(s, "from")) {
                                let ack = format!(
                                    "<iq id='{id}' to='{from}' type='result' xmlns='jabber:client'/>"
                                );
                                let _ = xmpp_send(&mut xmpp_tx, &ack).await;
                            }
                            info!(leg = %name, "ktalk hub received session-terminate, waiting for peer");
                            if let Some(h) = colibri_handle.take() {
                                h.abort();
                            }
                            health.store(HEALTH_CONNECTING, Ordering::Relaxed);
                        } else if s.contains("<presence") && s.contains("unavailable") {
                            if let Some(from) = extract_attr(s, "from") {
                                if let Some(gone_nick) = from.rsplit('/').next() {
                                    clear_peer_in_map(&peers, gone_nick);
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
    };

    if let Some(h) = colibri_handle.take() {
        h.abort();
    }
    let _ = xmpp_tx.send(Message::Close(None)).await;
    loop_res
}

#[allow(clippy::too_many_arguments)]
async fn run_hub_colibri_ws(
    name: &str,
    colibri_url: &str,
    origin: &str,
    self_nick: &str,
    lane_id: usize,
    rotate_phase_sec: u64,
    health: Arc<AtomicU8>,
    shutdown: Arc<AtomicBool>,
    hi_rx: Arc<Mutex<mpsc::Receiver<HubTxPkt>>>,
    lo_rx: Arc<Mutex<mpsc::Receiver<HubTxPkt>>>,
    inbound_tx: mpsc::Sender<InboundHubPkt>,
    peers: Arc<std::sync::RwLock<HashMap<u64, SessionPeerTable>>>,
) -> Result<bool> {
    let mut req = colibri_url.into_client_request()?;
    req.headers_mut()
        .insert("Origin", HeaderValue::from_str(origin)?);
    req.headers_mut()
        .insert("User-Agent", HeaderValue::from_static(USER_AGENT));

    let (ws, _) = tokio::time::timeout(
        Duration::from_secs(12),
        crate::ios_bypass::connect_ws(req),
    )
    .await
    .context("colibri-ws connect timeout")?
    .context("colibri-ws connect")?;

    let (mut ws_tx, mut ws_rx) = ws.split();
    health.store(HEALTH_UP, Ordering::Relaxed);
    let rotate_delay = next_rotation_delay(rotate_phase_sec);
    let rotate_at = tokio::time::Instant::now() + rotate_delay;
    debug!(leg = %name, nick = %self_nick, rotate_in_s = rotate_delay.as_secs(), "ktalk hub colibri-ws UP");

    let mut ping_tick = tokio::time::interval(COLIBRI_PING_INTERVAL);
    ping_tick.tick().await;

    let mut hi_guard = hi_rx.lock().await;
    let mut lo_guard = lo_rx.lock().await;
    let mut per_target: Vec<(String, Vec<u8>)> = Vec::with_capacity(4);
    let mut b64_buf = String::with_capacity((MAX_BATCH_RAW_BYTES * 4) / 3 + 8);

    let res: Result<bool> = loop {
        if shutdown.load(Ordering::Relaxed) {
            break Ok(false);
        }

        tokio::select! {
            biased;
            maybe_hi = hi_guard.recv() => {
                let first = match maybe_hi {
                    Some(p) => p,
                    None => break Ok(false),
                };
                per_target.clear();
                push_target_pkt(&mut ws_tx, &mut per_target, &mut b64_buf, &peers, lane_id, first).await?;
                while let Ok(next) = hi_guard.try_recv() {
                    push_target_pkt(&mut ws_tx, &mut per_target, &mut b64_buf, &peers, lane_id, next).await?;
                }
                flush_target_pkts(&mut ws_tx, &mut per_target, &mut b64_buf, lane_id).await?;
            }
            ws_item = ws_rx.next() => {
                match ws_item {
                    Some(Ok(Message::Text(txt))) => {
                        if let Ok(parsed) = serde_json::from_str::<ColibriMsgIn>(txt.as_str()) {
                            match parsed.colibri_class.as_deref() {
                                Some("EndpointMessage") => {
                                    let from = parsed.from.as_deref().unwrap_or("");
                                    if from.is_empty() || from == self_nick {
                                        continue;
                                    }
                                    if let Some(mp) = parsed.msg_payload.as_ref() {
                                        if mp.get("role").and_then(|v| v.as_str()) == Some("s") {
                                            continue;
                                        }
                                        let msg_lane = mp.get("lane").and_then(|v| v.as_u64());
                                        if let Some(r_b64) = mp.get("r").and_then(|v| v.as_str()) {
                                            if let Ok(raw) = B64.decode(r_b64) {
                                                for pkt in unpack_batch(&raw) {
                                                    let item = InboundHubPkt {
                                                        lane_id,
                                                        from: from.to_string(),
                                                        msg_lane,
                                                        pkt,
                                                    };
                                                    if inbound_tx.send(item).await.is_err() {
                                                        break;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                Some("EndpointExpired") => {
                                    if let Some(ep) = parsed.endpoint.as_deref() {
                                        clear_peer_in_map(&peers, ep);
                                    }
                                }
                                _ => {}
                            }
                        }
                    }
                    Some(Ok(Message::Ping(p))) => {
                        let _ = ws_tx.send(Message::Pong(p)).await;
                    }
                    Some(Ok(Message::Close(c))) => {
                        break Err(anyhow!("colibri-ws close frame: {:?}", c));
                    }
                    Some(Err(e)) => {
                        break Err(anyhow!("colibri-ws read error: {e}"));
                    }
                    None => {
                        break Err(anyhow!("colibri-ws EOF"));
                    }
                    _ => {}
                }
            }
            maybe_lo = lo_guard.recv() => {
                let first = match maybe_lo {
                    Some(p) => p,
                    None => break Ok(false),
                };
                per_target.clear();
                let mut drained_bytes: usize = 2 + first.pkt.len();
                push_target_pkt(&mut ws_tx, &mut per_target, &mut b64_buf, &peers, lane_id, first).await?;

                while drained_bytes < MAX_BATCH_RAW_BYTES {
                    let Ok(next) = lo_guard.try_recv() else {
                        break;
                    };
                    drained_bytes += 2 + next.pkt.len();
                    push_target_pkt(&mut ws_tx, &mut per_target, &mut b64_buf, &peers, lane_id, next).await?;
                }
                flush_target_pkts(&mut ws_tx, &mut per_target, &mut b64_buf, lane_id).await?;
            }
            _ = ping_tick.tick() => {
                if let Err(e) = ws_tx.send(Message::Ping(Vec::new().into())).await {
                    break Err(anyhow!("colibri ping failed: {e}"));
                }
            }
            _ = tokio::time::sleep_until(rotate_at) => {

                health.store(HEALTH_REJOINING, Ordering::Relaxed);
                let drain_end = tokio::time::Instant::now() + Duration::from_millis(250);
                while let Ok(Some(Ok(Message::Text(txt)))) = tokio::time::timeout_at(drain_end, ws_rx.next()).await {
                    if let Ok(parsed) = serde_json::from_str::<ColibriMsgIn>(txt.as_str()) {
                        if parsed.colibri_class.as_deref() == Some("EndpointMessage") {
                            let from = parsed.from.as_deref().unwrap_or("");
                            if !from.is_empty() && from != self_nick {
                                if let Some(mp) = parsed.msg_payload.as_ref() {
                                    if mp.get("role").and_then(|v| v.as_str()) != Some("s") {
                                        let msg_lane = mp.get("lane").and_then(|v| v.as_u64());
                                        if let Some(r_b64) = mp.get("r").and_then(|v| v.as_str()) {
                                            if let Ok(raw) = B64.decode(r_b64) {
                                                for pkt in unpack_batch(&raw) {
                                                    let _ = inbound_tx.try_send(InboundHubPkt {
                                                        lane_id,
                                                        from: from.to_string(),
                                                        msg_lane,
                                                        pkt,
                                                    });
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                break Ok(true);
            }
        }
    };

    let _ = ws_tx.send(Message::Close(None)).await;
    res
}

async fn push_target_pkt<S>(
    ws_tx: &mut S,
    per_target: &mut Vec<(String, Vec<u8>)>,
    b64_buf: &mut String,
    peers: &std::sync::RwLock<HashMap<u64, SessionPeerTable>>,
    lane_id: usize,
    item: HubTxPkt,
) -> Result<()>
where
    S: SinkExt<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    let Some(to) = resolve_peer_in_map(peers, item.session_id, lane_id) else {
        return Ok(());
    };
    if let Some((_, buf)) = per_target.iter_mut().find(|(k, _)| *k == to) {
        if buf.len() + 2 + item.pkt.len() > MAX_BATCH_RAW_BYTES {
            send_colibri_batch_to(ws_tx, &to, buf, b64_buf, "s", lane_id).await?;
            buf.clear();
        }
        append_batch_pkt(buf, &item.pkt);
    } else {
        let mut buf = Vec::with_capacity(MAX_BATCH_RAW_BYTES.min(item.pkt.len() * 4 + 64));
        append_batch_pkt(&mut buf, &item.pkt);
        per_target.push((to, buf));
    }
    Ok(())
}

async fn flush_target_pkts<S>(
    ws_tx: &mut S,
    per_target: &mut Vec<(String, Vec<u8>)>,
    b64_buf: &mut String,
    lane_id: usize,
) -> Result<()>
where
    S: SinkExt<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    for (to, buf) in per_target.drain(..) {
        if !buf.is_empty() {
            send_colibri_batch_to(ws_tx, &to, &buf, b64_buf, "s", lane_id).await?;
        }
    }
    Ok(())
}

pub fn append_batch_pkt(buf: &mut Vec<u8>, pkt: &[u8]) {
    let len = pkt.len() as u16;
    buf.extend_from_slice(&len.to_be_bytes());
    buf.extend_from_slice(pkt);
}

pub fn unpack_batch(raw: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    let mut off = 0usize;
    while off + 2 <= raw.len() {
        let len = u16::from_be_bytes([raw[off], raw[off + 1]]) as usize;
        off += 2;
        if len == 0 || off + len > raw.len() {
            break;
        }
        out.push(raw[off..off + len].to_vec());
        off += len;
    }
    out
}

async fn xmpp_send<S>(ws_tx: &mut S, text: &str) -> Result<()>
where
    S: SinkExt<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    ws_tx
        .send(Message::Text(text.to_string().into()))
        .await
        .context("xmpp ws send")
}

async fn xmpp_recv_text<S>(ws_rx: &mut S) -> Result<String>
where
    S: StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>> + Unpin,
{
    let deadline = tokio::time::Instant::now() + Duration::from_secs(12);
    loop {
        let item = tokio::time::timeout_at(deadline, ws_rx.next())
            .await
            .context("xmpp handshake recv timeout")?;
        match item {
            Some(Ok(Message::Text(t))) => return Ok(t.to_string()),
            Some(Ok(Message::Ping(_))) | Some(Ok(Message::Pong(_))) => continue,
            Some(Ok(Message::Close(c))) => bail!("xmpp closed during handshake: {:?}", c),
            Some(Err(e)) => bail!("xmpp recv error: {e}"),
            None => bail!("xmpp EOF during handshake"),
            _ => continue,
        }
    }
}

fn is_iq_get(stanza: &str) -> bool {
    extract_attr(stanza, "type").as_deref() == Some("get")
}

pub fn extract_attr(xml: &str, attr: &str) -> Option<String> {
    let bytes = xml.as_bytes();
    let needle = attr.as_bytes();
    let mut pos = 0usize;
    while pos + needle.len() + 2 < bytes.len() {
        let Some(rel) = xml[pos..].find(attr) else {
            return None;
        };
        let idx = pos + rel;
        let boundary_ok = idx == 0 || bytes[idx - 1].is_ascii_whitespace();
        let after = idx + needle.len();
        if boundary_ok && after + 1 < bytes.len() && bytes[after] == b'=' {
            let quote = bytes[after + 1];
            if quote == b'\'' || quote == b'"' {
                let start = after + 2;
                if let Some(end_rel) = xml[start..].find(quote as char) {
                    return Some(xml[start..start + end_rel].to_string());
                }
            }
        }
        pos = idx + 1;
    }
    None
}

pub fn extract_tag_text(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)?;
    Some(xml[start..start + end].to_string())
}

pub fn extract_colibri_ws_url(xml: &str) -> Option<String> {
    let idx = xml.find("<web-socket")?;
    let rest = &xml[idx..];
    let tag_end = rest.find('>')?;
    let elem = &rest[..=tag_end];
    let url = extract_attr(elem, "url")?;
    Some(url.replace("&amp;", "&"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_room_url_handles_tenant_and_trailing_slash() {
        let t = parse_room_url("https://example.ktalk.ru/sample-room/").unwrap();
        assert_eq!(t.host, "example.ktalk.ru");
        assert_eq!(t.room_slug, "sample-room");
        assert_eq!(t.origin, "https://example.ktalk.ru");
        assert_eq!(t.referer, "https://example.ktalk.ru/sample-room");
    }

    #[test]
    fn xml_helpers_extract_id_and_colibri_url() {
        let sample = r#"<iq to="a@b/c" sid="wrong" id="IQ-42" type="set" from="room@muc.meet.jitsi/focus"><web-socket xmlns="http://jitsi.org/protocol/colibri" url="wss://0-rvg-talk-media04.ktalk.host/colibri-ws/abc/def/nick?pwd=123&amp;x=1"/></iq>"#;
        assert_eq!(extract_attr(sample, "id").as_deref(), Some("IQ-42"));
        assert_eq!(extract_attr(sample, "from").as_deref(), Some("room@muc.meet.jitsi/focus"));
        assert_eq!(
            extract_colibri_ws_url(sample).as_deref(),
            Some("wss://0-rvg-talk-media04.ktalk.host/colibri-ws/abc/def/nick?pwd=123&x=1")
        );
    }

    #[test]
    fn batch_roundtrip() {
        let mut buf = Vec::new();
        append_batch_pkt(&mut buf, b"hello");
        append_batch_pkt(&mut buf, b"world-12345");
        let parts = unpack_batch(&buf);
        assert_eq!(parts, vec![b"hello".to_vec(), b"world-12345".to_vec()]);
    }
}
