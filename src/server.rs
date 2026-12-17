use async_trait::async_trait;
use serde::Serialize;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, RwLock};
use tracing::{debug, info, warn};

use crate::carrier::ktalk::{HubLaneStatus, InboundHubPkt, KtalkMultiHub, SessionRxItem};
use crate::carrier::CarrierLeg;
use crate::config::{FecConfig, Role};
use crate::crypto::{peek_packet_salt, SessionCrypto, UserKeyEntry};
use crate::egress::run_server_egress;
use crate::multipath::MultipathEngine;
use crate::mux::StreamMux;

const MAX_CONCURRENT_SESSIONS: usize = 64;
const SESSION_CONNECTED_WINDOW_SECS: u64 = 15;
const SESSION_IDLE_REAP_SECS: u64 = 120;
const REAPER_TICK: Duration = Duration::from_secs(10);

#[async_trait]
pub trait PacketHub: Send + Sync + 'static {
    fn num_lanes(&self) -> usize;
    fn lane_statuses(&self) -> Vec<HubLaneStatus>;
    fn register_session(&self, session_id: u64);
    fn unregister_session(&self, session_id: u64);
    fn latch_peer(&self, session_id: u64, lane_id: usize, from_ep: &str, msg_lane: Option<u64>);
    fn create_session_legs(
        self: Arc<Self>,
        session_id: u64,
        last_rx_unix_ms: Arc<AtomicU64>,
    ) -> (Vec<Arc<dyn CarrierLeg>>, Vec<mpsc::Sender<SessionRxItem>>);
    async fn shutdown(&self);
}

#[async_trait]
impl PacketHub for KtalkMultiHub {
    fn num_lanes(&self) -> usize {
        KtalkMultiHub::num_lanes(self)
    }

    fn lane_statuses(&self) -> Vec<HubLaneStatus> {
        KtalkMultiHub::lane_statuses(self)
    }

    fn register_session(&self, session_id: u64) {
        KtalkMultiHub::register_session(self, session_id);
    }

    fn unregister_session(&self, session_id: u64) {
        KtalkMultiHub::unregister_session(self, session_id);
    }

    fn latch_peer(&self, session_id: u64, lane_id: usize, from_ep: &str, msg_lane: Option<u64>) {
        KtalkMultiHub::latch_peer(self, session_id, lane_id, from_ep, msg_lane);
    }

    fn create_session_legs(
        self: Arc<Self>,
        session_id: u64,
        last_rx_unix_ms: Arc<AtomicU64>,
    ) -> (Vec<Arc<dyn CarrierLeg>>, Vec<mpsc::Sender<SessionRxItem>>) {
        KtalkMultiHub::create_session_legs(&self, session_id, last_rx_unix_ms)
    }

    async fn shutdown(&self) {
        KtalkMultiHub::shutdown(self).await;
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct ClientSessionStats {
    pub session_id: u64,
    pub user: String,
    pub salt: String,
    pub connected: bool,
    pub idle_secs: u64,
    pub uptime_secs: u64,
    pub active_lanes: usize,
    pub rtt_ms: f64,
    pub active_streams: usize,
    pub tx_bytes: u64,
    pub rx_bytes: u64,
    pub retransmits: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct MultiUserStats {
    pub mode: &'static str,
    pub rooms: Vec<String>,
    pub connected_clients: usize,
    pub total_sessions: usize,
    pub active_streams: usize,
    pub total_tx_bytes: u64,
    pub total_rx_bytes: u64,
    pub retransmits: u64,
    pub room_lanes: Vec<HubLaneStatus>,
    pub clients: Vec<ClientSessionStats>,
}

struct ClientSession {
    session_id: u64,
    user_name: String,
    salt: [u8; 4],
    created_unix_ms: u64,
    last_rx_unix_ms: Arc<AtomicU64>,
    engine: Arc<MultipathEngine>,
    mux: Arc<StreamMux>,
    lane_tx: Vec<mpsc::Sender<SessionRxItem>>,
}

pub struct MultiUserServer {
    hub: Arc<dyn PacketHub>,
    user_keys: Vec<UserKeyEntry>,
    fec: FecConfig,
    allow_private_egress: bool,
    rooms: Vec<String>,
    sessions: RwLock<HashMap<[u8; 4], Arc<ClientSession>>>,
    next_session_id: AtomicU64,
    shutdown: AtomicBool,
    idle_reap_ms: u64,
}

impl MultiUserServer {
    pub fn start(
        hub: Arc<dyn PacketHub>,
        inbound_rx: mpsc::Receiver<InboundHubPkt>,
        user_keys: Vec<(String, [u8; 32])>,
        fec: FecConfig,
        allow_private_egress: bool,
        rooms: Vec<String>,
    ) -> Arc<Self> {
        Self::start_with_idle_timeout(
            hub,
            inbound_rx,
            user_keys,
            fec,
            allow_private_egress,
            rooms,
            Duration::from_secs(SESSION_IDLE_REAP_SECS),
        )
    }

    pub fn start_with_idle_timeout(
        hub: Arc<dyn PacketHub>,
        inbound_rx: mpsc::Receiver<InboundHubPkt>,
        user_keys: Vec<(String, [u8; 32])>,
        fec: FecConfig,
        allow_private_egress: bool,
        rooms: Vec<String>,
        idle_reap: Duration,
    ) -> Arc<Self> {
        let entries = user_keys
            .into_iter()
            .map(|(name, psk)| UserKeyEntry::new(name, psk))
            .collect();
        let srv = Arc::new(Self {
            hub,
            user_keys: entries,
            fec,
            allow_private_egress,
            rooms,
            sessions: RwLock::new(HashMap::new()),
            next_session_id: AtomicU64::new(1),
            shutdown: AtomicBool::new(false),
            idle_reap_ms: idle_reap.as_millis().max(1000) as u64,
        });

        {
            let s = Arc::clone(&srv);
            tokio::spawn(async move {
                s.route_loop(inbound_rx).await;
            });
        }
        {
            let s = Arc::clone(&srv);
            tokio::spawn(async move {
                s.reaper_loop().await;
            });
        }

        srv
    }

    async fn route_loop(self: Arc<Self>, mut inbound_rx: mpsc::Receiver<InboundHubPkt>) {
        while let Some(item) = inbound_rx.recv().await {
            if self.shutdown.load(Ordering::Relaxed) {
                break;
            }
            let Some(salt) = peek_packet_salt(&item.pkt) else {
                continue;
            };

            let existing = {
                let g = self.sessions.read().await;
                g.get(&salt).cloned()
            };
            if let Some(sess) = existing {
                if let Some(tx) = sess.lane_tx.get(item.lane_id) {
                    let _ = tx.try_send(SessionRxItem {
                        from: item.from,
                        msg_lane: item.msg_lane,
                        pkt: item.pkt,
                    });
                }
                continue;
            }

            let matched = self
                .user_keys
                .iter()
                .find(|entry| entry.verify_client_packet(&item.pkt));
            let Some(entry) = matched else {
                debug!(lane = item.lane_id, "drop unauthenticated packet from unknown salt");
                continue;
            };

            let sess = self
                .create_session(
                    salt,
                    entry.name.clone(),
                    entry.psk,
                    item.lane_id,
                    &item.from,
                    item.msg_lane,
                )
                .await;
            if let Some(sess) = sess {
                if let Some(tx) = sess.lane_tx.get(item.lane_id) {
                    let _ = tx.try_send(SessionRxItem {
                        from: item.from,
                        msg_lane: item.msg_lane,
                        pkt: item.pkt,
                    });
                }
            }
        }
    }

    async fn create_session(
        &self,
        salt: [u8; 4],
        user_name: String,
        psk: [u8; 32],
        first_lane_id: usize,
        first_from: &str,
        first_msg_lane: Option<u64>,
    ) -> Option<Arc<ClientSession>> {
        let now_ms = now_unix_ms();

        let evicted = {
            let mut g = self.sessions.write().await;
            if let Some(existing) = g.get(&salt) {
                return Some(Arc::clone(existing));
            }
            if g.len() >= MAX_CONCURRENT_SESSIONS {
                let oldest = g
                    .iter()
                    .map(|(k, s)| (*k, s.last_rx_unix_ms.load(Ordering::Relaxed)))
                    .min_by_key(|(_, ts)| *ts);
                if let Some((old_salt, old_ts)) = oldest {
                    if now_ms.saturating_sub(old_ts) >= SESSION_CONNECTED_WINDOW_SECS * 1000 {
                        g.remove(&old_salt)
                    } else {
                        warn!("max concurrent sessions ({MAX_CONCURRENT_SESSIONS}) reached, rejecting new client");
                        return None;
                    }
                } else {
                    None
                }
            } else {
                None
            }
        };
        if let Some(old_sess) = evicted {
            self.teardown_session(old_sess).await;
        }

        let session_id = self.next_session_id.fetch_add(1, Ordering::Relaxed);
        let last_rx_unix_ms = Arc::new(AtomicU64::new(now_ms));

        self.hub.register_session(session_id);

        self.hub
            .latch_peer(session_id, first_lane_id, first_from, first_msg_lane);

        let (legs, lane_tx) = Arc::clone(&self.hub)
            .create_session_legs(session_id, Arc::clone(&last_rx_unix_ms));
        let crypto = Arc::new(SessionCrypto::new(&psk, Role::Server));
        let (engine, frame_rx) = MultipathEngine::start(crypto, legs, self.fec);
        let (mux, stream_rx, udp_rx) = StreamMux::start(Arc::clone(&engine), frame_rx, 2);

        {
            let mux_egress = Arc::clone(&mux);
            let allow_priv = self.allow_private_egress;
            tokio::spawn(async move {
                run_server_egress(mux_egress, stream_rx, udp_rx, allow_priv).await;
            });
        }

        let sess = Arc::new(ClientSession {
            session_id,
            user_name: user_name.clone(),
            salt,
            created_unix_ms: now_ms,
            last_rx_unix_ms,
            engine,
            mux,
            lane_tx,
        });

        let active_count = {
            let mut g = self.sessions.write().await;
            g.insert(salt, Arc::clone(&sess));
            g.len()
        };

        info!(
            session_id,
            user = %user_name,
            salt = %hex::encode(salt),
            total_sessions = active_count,
            "client session connected"
        );
        Some(sess)
    }

    async fn reaper_loop(self: Arc<Self>) {
        let tick_dur = REAPER_TICK.min(Duration::from_millis((self.idle_reap_ms / 2).max(200)));
        let mut tick = tokio::time::interval(tick_dur);
        tick.tick().await;
        loop {
            tick.tick().await;
            if self.shutdown.load(Ordering::Relaxed) {
                break;
            }
            let now_ms = now_unix_ms();
            let expired: Vec<Arc<ClientSession>> = {
                let mut g = self.sessions.write().await;
                let dead_keys: Vec<[u8; 4]> = g
                    .iter()
                    .filter(|(_, s)| {
                        now_ms.saturating_sub(s.last_rx_unix_ms.load(Ordering::Relaxed))
                            >= self.idle_reap_ms
                    })
                    .map(|(k, _)| *k)
                    .collect();
                dead_keys
                    .into_iter()
                    .filter_map(|k| g.remove(&k))
                    .collect()
            };
            for sess in expired {
                info!(
                    session_id = sess.session_id,
                    user = %sess.user_name,
                    salt = %hex::encode(sess.salt),
                    "reaped idle client session"
                );
                self.teardown_session(sess).await;
            }
        }
    }

    async fn teardown_session(&self, sess: Arc<ClientSession>) {
        self.hub.unregister_session(sess.session_id);
        sess.mux.close().await;
    }

    pub async fn stats(&self) -> MultiUserStats {
        let now_ms = now_unix_ms();
        let snapshot: Vec<Arc<ClientSession>> = {
            let g = self.sessions.read().await;
            g.values().cloned().collect()
        };

        let mut clients = Vec::with_capacity(snapshot.len());
        let mut connected_clients = 0usize;
        let mut active_streams = 0usize;
        let mut total_tx_bytes = 0u64;
        let mut total_rx_bytes = 0u64;
        let mut retransmits = 0u64;

        for sess in snapshot {
            let ms = sess.mux.stats().await;
            let last_ms = sess.last_rx_unix_ms.load(Ordering::Relaxed);
            let idle_secs = now_ms.saturating_sub(last_ms) / 1000;
            let uptime_secs = now_ms.saturating_sub(sess.created_unix_ms) / 1000;
            let connected = idle_secs <= SESSION_CONNECTED_WINDOW_SECS;
            if connected {
                connected_clients += 1;
            }
            let active_lanes = sess.engine.active_peer_leg_count();
            let rtt_ms = sess
                .engine
                .min_measured_rtt()
                .map(|d| (d.as_micros() as f64) / 1000.0)
                .unwrap_or(0.0);

            active_streams += ms.active_streams;
            total_tx_bytes += ms.total_tx_bytes;
            total_rx_bytes += ms.total_rx_bytes;
            retransmits += ms.retransmits;

            clients.push(ClientSessionStats {
                session_id: sess.session_id,
                user: sess.user_name.clone(),
                salt: hex::encode(sess.salt),
                connected,
                idle_secs,
                uptime_secs,
                active_lanes,
                rtt_ms: (rtt_ms * 100.0).round() / 100.0,
                active_streams: ms.active_streams,
                tx_bytes: ms.total_tx_bytes,
                rx_bytes: ms.total_rx_bytes,
                retransmits: ms.retransmits,
            });
        }
        clients.sort_by_key(|c| c.session_id);

        MultiUserStats {
            mode: "multi-user",
            rooms: self.rooms.clone(),
            connected_clients,
            total_sessions: clients.len(),
            active_streams,
            total_tx_bytes,
            total_rx_bytes,
            retransmits,
            room_lanes: self.hub.lane_statuses(),
            clients,
        }
    }

    pub async fn close(&self) {
        if self.shutdown.swap(true, Ordering::Relaxed) {
            return;
        }
        let all: Vec<Arc<ClientSession>> = {
            let mut g = self.sessions.write().await;
            g.drain().map(|(_, s)| s).collect()
        };
        for sess in all {
            self.teardown_session(sess).await;
        }
        self.hub.shutdown().await;
    }
}

pub async fn run_multi_stats_http(listen: String, server: Arc<MultiUserServer>) {
    let listener = match TcpListener::bind(&listen).await {
        Ok(l) => l,
        Err(err) => {
            warn!(%listen, error = %err, "failed to bind stats http");
            return;
        }
    };
    info!(%listen, "multi-user stats HTTP listening on /stats");
    loop {
        let Ok((mut sock, _)) = listener.accept().await else {
            continue;
        };
        let srv = Arc::clone(&server);
        tokio::spawn(async move {
            let mut req = [0u8; 512];
            let _ = tokio::time::timeout(Duration::from_secs(2), sock.read(&mut req)).await;
            let body =
                serde_json::to_string_pretty(&srv.stats().await).unwrap_or_else(|_| "{}".into());
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = sock.write_all(resp.as_bytes()).await;
        });
    }
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
