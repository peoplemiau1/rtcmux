use anyhow::{bail, Result};
use async_trait::async_trait;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex as StdMutex, RwLock as StdRwLock};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, UdpSocket};
use tokio::sync::{mpsc, Mutex, Notify};

use rtcmux::carrier::ktalk::{HubLaneStatus, InboundHubPkt, SessionRxItem};
use rtcmux::carrier::{CarrierLeg, LegHealth};
use rtcmux::config::{FecConfig, Role};
use rtcmux::crypto::SessionCrypto;
use rtcmux::multipath::MultipathEngine;
use rtcmux::mux::StreamMux;
use rtcmux::server::{MultiUserServer, PacketHub};
use rtcmux::wire::TargetAddr;

struct MockRoomHub {
    num_lanes: usize,
    inbound_tx: mpsc::Sender<InboundHubPkt>,

    client_endpoints: Arc<StdRwLock<HashMap<String, mpsc::Sender<Vec<u8>>>>>,

    session_targets: Arc<StdRwLock<HashMap<u64, Vec<Option<String>>>>>,

    server_broadcasts: Arc<AtomicU64>,
}

impl MockRoomHub {
    fn new(num_lanes: usize) -> (Arc<Self>, mpsc::Receiver<InboundHubPkt>) {
        let (inbound_tx, inbound_rx) = mpsc::channel(4096);
        let hub = Arc::new(Self {
            num_lanes,
            inbound_tx,
            client_endpoints: Arc::new(StdRwLock::new(HashMap::new())),
            session_targets: Arc::new(StdRwLock::new(HashMap::new())),
            server_broadcasts: Arc::new(AtomicU64::new(0)),
        });
        (hub, inbound_rx)
    }

    fn create_client_legs(self: &Arc<Self>, client_tag: &str, client_lanes: usize) -> Vec<Arc<dyn CarrierLeg>> {
        let mut legs: Vec<Arc<dyn CarrierLeg>> = Vec::with_capacity(client_lanes);
        for lane in 0..client_lanes {
            let nick = format!("{client_tag}-lane{lane}");
            let (tx, rx) = mpsc::channel::<Vec<u8>>(1024);
            self.client_endpoints.write().unwrap().insert(nick.clone(), tx);
            legs.push(Arc::new(MockClientLeg {
                name: nick.clone(),
                nick,
                lane_id: lane,
                hub: Arc::clone(self),
                rx: Mutex::new(rx),
                closed: AtomicBool::new(false),
                close_notify: Notify::new(),
            }));
        }
        legs
    }
}

struct MockClientLeg {
    name: String,
    nick: String,
    lane_id: usize,
    hub: Arc<MockRoomHub>,
    rx: Mutex<mpsc::Receiver<Vec<u8>>>,
    closed: AtomicBool,
    close_notify: Notify,
}

#[async_trait]
impl CarrierLeg for MockClientLeg {
    fn name(&self) -> &str {
        &self.name
    }
    fn max_bitrate_bps(&self) -> u64 {
        80_000_000
    }
    fn health(&self) -> LegHealth {
        if self.closed.load(Ordering::Relaxed) {
            LegHealth::Down
        } else {
            LegHealth::Up
        }
    }
    fn is_reliable(&self) -> bool {
        true
    }
    async fn send_packet(&self, pkt: Vec<u8>) -> Result<()> {
        if self.closed.load(Ordering::Relaxed) {
            return Ok(());
        }

        let target_lane = self.lane_id % self.hub.num_lanes;
        let _ = self
            .hub
            .inbound_tx
            .send(InboundHubPkt {
                lane_id: target_lane,
                from: self.nick.clone(),
                msg_lane: Some(self.lane_id as u64),
                pkt,
            })
            .await;
        Ok(())
    }
    async fn send_priority(&self, pkt: Vec<u8>) -> Result<()> {
        if self.closed.load(Ordering::Relaxed) {
            return Ok(());
        }

        for srv_lane in 0..self.hub.num_lanes {
            let _ = self
                .hub
                .inbound_tx
                .send(InboundHubPkt {
                    lane_id: srv_lane,
                    from: self.nick.clone(),
                    msg_lane: Some(self.lane_id as u64),
                    pkt: pkt.clone(),
                })
                .await;
        }
        Ok(())
    }
    async fn recv_packet(&self) -> Result<Vec<u8>> {
        if self.closed.load(Ordering::Relaxed) {
            bail!("mock client leg closed");
        }
        let mut rx = self.rx.lock().await;
        tokio::select! {
            _ = self.close_notify.notified() => bail!("mock client leg closed"),
            item = rx.recv() => item.ok_or_else(|| anyhow::anyhow!("mock client rx closed")),
        }
    }
    async fn close(&self) {
        if !self.closed.swap(true, Ordering::Relaxed) {
            self.hub.client_endpoints.write().unwrap().remove(&self.nick);
            self.close_notify.notify_waiters();
        }
    }
}

struct MockServerSessionLeg {
    name: String,
    session_id: u64,
    lane_id: usize,
    hub: Arc<MockRoomHub>,
    rx: Mutex<mpsc::Receiver<SessionRxItem>>,
    pending_peer: StdMutex<Option<(String, Option<u64>)>>,
    last_rx_unix_ms: Arc<AtomicU64>,
    closed: AtomicBool,
    close_notify: Notify,
}

#[async_trait]
impl CarrierLeg for MockServerSessionLeg {
    fn name(&self) -> &str {
        &self.name
    }
    fn max_bitrate_bps(&self) -> u64 {
        80_000_000
    }
    fn health(&self) -> LegHealth {
        if self.closed.load(Ordering::Relaxed) {
            LegHealth::Down
        } else {
            LegHealth::Up
        }
    }
    fn is_reliable(&self) -> bool {
        true
    }
    async fn send_packet(&self, pkt: Vec<u8>) -> Result<()> {
        if self.closed.load(Ordering::Relaxed) {
            return Ok(());
        }
        let target_nick = {
            let g = self.hub.session_targets.read().unwrap();
            g.get(&self.session_id).and_then(|lanes| {
                lanes
                    .get(self.lane_id)
                    .and_then(|o| o.clone())
                    .or_else(|| lanes.iter().flatten().next().cloned())
            })
        };
        let Some(nick) = target_nick else {
            return Ok(());
        };
        if nick.is_empty() {
            self.hub.server_broadcasts.fetch_add(1, Ordering::Relaxed);
            return Ok(());
        }
        let tx = {
            let eps = self.hub.client_endpoints.read().unwrap();
            eps.get(&nick).cloned()
        };
        if let Some(tx) = tx {
            let _ = tx.try_send(pkt);
        }
        Ok(())
    }
    async fn recv_packet(&self) -> Result<Vec<u8>> {
        if self.closed.load(Ordering::Relaxed) {
            bail!("mock server session leg closed");
        }
        let mut rx = self.rx.lock().await;
        tokio::select! {
            _ = self.close_notify.notified() => bail!("mock server session leg closed"),
            item = rx.recv() => match item {
                Some(it) => {
                    *self.pending_peer.lock().unwrap() = Some((it.from, it.msg_lane));
                    Ok(it.pkt)
                }
                None => bail!("mock server session rx closed"),
            }
        }
    }
    fn on_rx_authenticated(&self) {
        if let Some((from, msg_lane)) = self.pending_peer.lock().unwrap().take() {
            self.hub.latch_peer(self.session_id, self.lane_id, &from, msg_lane);
            let now_ms = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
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

#[async_trait]
impl PacketHub for MockRoomHub {
    fn num_lanes(&self) -> usize {
        self.num_lanes
    }
    fn lane_statuses(&self) -> Vec<HubLaneStatus> {
        (0..self.num_lanes)
            .map(|id| HubLaneStatus {
                id,
                name: format!("mock-lane-{}", id + 1),
                health: LegHealth::Up,
            })
            .collect()
    }
    fn register_session(&self, session_id: u64) {
        self.session_targets
            .write()
            .unwrap()
            .insert(session_id, vec![None; self.num_lanes]);
    }
    fn unregister_session(&self, session_id: u64) {
        self.session_targets.write().unwrap().remove(&session_id);
    }
    fn latch_peer(&self, session_id: u64, lane_id: usize, from_ep: &str, msg_lane: Option<u64>) {
        let mut g = self.session_targets.write().unwrap();
        if let Some(lanes) = g.get_mut(&session_id) {
            let slot = msg_lane
                .map(|m| m as usize)
                .filter(|&m| m < lanes.len())
                .unwrap_or(lane_id);
            lanes[slot] = Some(from_ep.to_string());
        }
    }
    fn create_session_legs(
        self: Arc<Self>,
        session_id: u64,
        last_rx_unix_ms: Arc<AtomicU64>,
    ) -> (Vec<Arc<dyn CarrierLeg>>, Vec<mpsc::Sender<SessionRxItem>>) {
        let mut legs: Vec<Arc<dyn CarrierLeg>> = Vec::with_capacity(self.num_lanes);
        let mut senders = Vec::with_capacity(self.num_lanes);
        for lane_id in 0..self.num_lanes {
            let (tx, rx) = mpsc::channel(1024);
            legs.push(Arc::new(MockServerSessionLeg {
                name: format!("mock-lane-{}", lane_id + 1),
                session_id,
                lane_id,
                hub: Arc::clone(&self),
                rx: Mutex::new(rx),
                pending_peer: StdMutex::new(None),
                last_rx_unix_ms: Arc::clone(&last_rx_unix_ms),
                closed: AtomicBool::new(false),
                close_notify: Notify::new(),
            }));
            senders.push(tx);
        }
        (legs, senders)
    }
    async fn shutdown(&self) {}
}

fn spawn_client(
    hub: &Arc<MockRoomHub>,
    tag: &str,
    psk: [u8; 32],
    lanes: usize,
) -> (Arc<StreamMux>, mpsc::Receiver<rtcmux::mux::IncomingUdp>) {
    let legs = hub.create_client_legs(tag, lanes);
    let crypto = Arc::new(SessionCrypto::new(&psk, Role::Client));
    let fec = FecConfig {
        enabled: false,
        ..Default::default()
    };
    let (engine, frame_rx) = MultipathEngine::start(crypto, legs, fec);
    let (mux, _inc_stream, inc_udp) = StreamMux::start(engine, frame_rx, 1);
    (mux, inc_udp)
}

#[tokio::test]
async fn two_concurrent_devices_same_psk_and_idle_reap() -> Result<()> {

    let tcp_listener = TcpListener::bind("127.0.0.1:0").await?;
    let tcp_addr = tcp_listener.local_addr()?;
    tokio::spawn(async move {
        while let Ok((mut s, _)) = tcp_listener.accept().await {
            tokio::spawn(async move {
                let mut buf = vec![0u8; 16 * 1024];
                loop {
                    match s.read(&mut buf).await {
                        Ok(0) | Err(_) => break,
                        Ok(n) => {
                            if s.write_all(&buf[..n]).await.is_err() {
                                break;
                            }
                        }
                    }
                }
            });
        }
    });

    let udp_sock = Arc::new(UdpSocket::bind("127.0.0.1:0").await?);
    let udp_addr = udp_sock.local_addr()?;
    {
        let u = Arc::clone(&udp_sock);
        tokio::spawn(async move {
            let mut buf = vec![0u8; 2048];
            while let Ok((n, src)) = u.recv_from(&mut buf).await {
                let _ = u.send_to(&buf[..n], src).await;
            }
        });
    }

    let psk = [0x5Au8; 32];
    let (hub, inbound_rx) = MockRoomHub::new(4);
    let fec = FecConfig {
        enabled: false,
        ..Default::default()
    };
    let server = MultiUserServer::start_with_idle_timeout(
        Arc::clone(&hub) as Arc<dyn PacketHub>,
        inbound_rx,
        vec![("default".to_string(), psk)],
        fec,
        true,
        vec!["https://example.ktalk.ru/testroom".to_string()],
        Duration::from_secs(2),
    );

    {
        let bad_crypto = SessionCrypto::new(&[0x99u8; 32], Role::Client);
        let mut bad_pkt = Vec::new();
        bad_crypto.seal_into(b"evil", &mut bad_pkt)?;
        hub.inbound_tx
            .send(InboundHubPkt {
                lane_id: 0,
                from: "attacker".to_string(),
                msg_lane: Some(0),
                pkt: bad_pkt,
            })
            .await?;
    }

    let (cli_a, mut udp_rx_a) = spawn_client(&hub, "devA", psk, 4);
    let (cli_b, mut udp_rx_b) = spawn_client(&hub, "devB", psk, 2);

    let target_tcp = TargetAddr::Ipv4(std::net::Ipv4Addr::LOCALHOST, tcp_addr.port());
    let target_udp = TargetAddr::Ipv4(std::net::Ipv4Addr::LOCALHOST, udp_addr.port());

    let payload_a: Vec<u8> = (0..64_000usize).map(|i| ((i * 7 + 1) & 0xFF) as u8).collect();
    let payload_b: Vec<u8> = (0..64_000usize).map(|i| ((i * 13 + 3) & 0xFF) as u8).collect();

    let pa = payload_a.clone();
    let pb = payload_b.clone();
    let ta = target_tcp.clone();
    let tb = target_tcp.clone();
    let ca = Arc::clone(&cli_a);
    let cb = Arc::clone(&cli_b);

    let task_a = tokio::spawn(async move {
        let mut st = ca.open_stream(ta).await?;
        st.write_all(&pa).await?;
        st.finish().await;
        let mut got = Vec::with_capacity(pa.len());
        while let Some(c) = st.read_chunk().await {
            got.extend_from_slice(&c);
        }
        assert_eq!(got, pa, "Device A TCP data corrupted or cross-talked!");
        Ok::<(), anyhow::Error>(())
    });

    let task_b = tokio::spawn(async move {
        let mut st = cb.open_stream(tb).await?;
        st.write_all(&pb).await?;
        st.finish().await;
        let mut got = Vec::with_capacity(pb.len());
        while let Some(c) = st.read_chunk().await {
            got.extend_from_slice(&c);
        }
        assert_eq!(got, pb, "Device B TCP data corrupted or cross-talked!");
        Ok::<(), anyhow::Error>(())
    });

    cli_a.send_udp(1, target_udp.clone(), b"hello-from-device-A".to_vec()).await?;
    cli_b.send_udp(1, target_udp.clone(), b"hello-from-device-B".to_vec()).await?;

    let ua = tokio::time::timeout(Duration::from_secs(5), udp_rx_a.recv())
        .await?
        .expect("Device A UDP reply");
    let ub = tokio::time::timeout(Duration::from_secs(5), udp_rx_b.recv())
        .await?
        .expect("Device B UDP reply");
    assert_eq!(ua.payload, b"hello-from-device-A");
    assert_eq!(ub.payload, b"hello-from-device-B");

    tokio::time::timeout(Duration::from_secs(10), task_a).await???;
    tokio::time::timeout(Duration::from_secs(10), task_b).await???;

    let st = server.stats().await;
    assert_eq!(st.connected_clients, 2, "expected 2 connected devices, got {:?}", st);
    assert_eq!(st.total_sessions, 2);
    assert_eq!(hub.server_broadcasts.load(Ordering::Relaxed), 0);

    cli_b.close().await;
    tokio::time::sleep(Duration::from_secs(3)).await;

    let st_after = server.stats().await;
    assert_eq!(st_after.total_sessions, 1, "idle Device B should have been reaped");
    assert_eq!(st_after.connected_clients, 1);

    let mut st_a2 = cli_a.open_stream(target_tcp).await?;
    st_a2.write_all(b"still-alive-A").await?;
    st_a2.finish().await;
    let mut got2 = Vec::new();
    while let Some(c) = st_a2.read_chunk().await {
        got2.extend_from_slice(&c);
    }
    assert_eq!(got2, b"still-alive-A");

    cli_a.close().await;
    server.close().await;
    Ok(())
}

#[tokio::test]
async fn separate_named_user_psks_on_same_room() -> Result<()> {
    let psk_alice = [0x11u8; 32];
    let psk_bob = [0x22u8; 32];
    let (hub, inbound_rx) = MockRoomHub::new(4);
    let fec = FecConfig {
        enabled: false,
        ..Default::default()
    };
    let server = MultiUserServer::start(
        Arc::clone(&hub) as Arc<dyn PacketHub>,
        inbound_rx,
        vec![
            ("alice".to_string(), psk_alice),
            ("bob".to_string(), psk_bob),
        ],
        fec,
        true,
        vec!["https://example.ktalk.ru/testroom".to_string()],
    );

    let (cli_alice, _) = spawn_client(&hub, "alice", psk_alice, 2);
    let (cli_bob, _) = spawn_client(&hub, "bob", psk_bob, 2);

    tokio::time::sleep(Duration::from_millis(800)).await;
    let st = server.stats().await;
    assert_eq!(st.connected_clients, 2);
    let names: Vec<String> = st.clients.iter().map(|c| c.user.clone()).collect();
    assert!(names.contains(&"alice".to_string()));
    assert!(names.contains(&"bob".to_string()));

    cli_alice.close().await;
    cli_bob.close().await;
    server.close().await;
    Ok(())
}

#[tokio::test]
async fn client_with_fewer_lanes_reports_real_rtt_not_50ms() -> Result<()> {
        struct UnicastMockLeg {
            lane_id: usize,
            hub: Arc<MockRoomHub>,
            nick: String,
            rx: Mutex<mpsc::Receiver<Vec<u8>>>,
            closed: AtomicBool,
            close_notify: Notify,
        }
        #[async_trait]
        impl CarrierLeg for UnicastMockLeg {
            fn name(&self) -> &str {
                &self.nick
            }
            fn max_bitrate_bps(&self) -> u64 {
                80_000_000
            }
            fn health(&self) -> LegHealth {
                if self.closed.load(Ordering::Relaxed) {
                    LegHealth::Down
                } else {
                    LegHealth::Up
                }
            }
            fn is_reliable(&self) -> bool {
                true
            }
            async fn send_packet(&self, pkt: Vec<u8>) -> Result<()> {
                let tx = self.hub.inbound_tx.clone();
                let lane_id = self.lane_id;
                let nick = self.nick.clone();
                tokio::spawn(async move {
                    tokio::time::sleep(Duration::from_millis(120)).await;
                    let _ = tx
                        .send(InboundHubPkt {
                            lane_id,
                            from: nick,
                            msg_lane: Some(lane_id as u64),
                            pkt,
                        })
                        .await;
                });
                Ok(())
            }
            async fn recv_packet(&self) -> Result<Vec<u8>> {
                let mut rx = self.rx.lock().await;
                tokio::select! {
                    _ = self.close_notify.notified() => bail!("closed"),
                    item = rx.recv() => item.ok_or_else(|| anyhow::anyhow!("closed")),
                }
            }
            async fn close(&self) {
                if !self.closed.swap(true, Ordering::Relaxed) {
                    self.hub.client_endpoints.write().unwrap().remove(&self.nick);
                    self.close_notify.notify_waiters();
                }
            }
        }

        let psk = [0x33u8; 32];
        let (hub, inbound_rx) = MockRoomHub::new(8);
        let server = MultiUserServer::start(
            Arc::clone(&hub) as Arc<dyn PacketHub>,
            inbound_rx,
            vec![("default".to_string(), psk)],
            FecConfig {
                enabled: false,
                ..Default::default()
            },
            true,
            vec!["https://example.ktalk.ru/testroom".to_string()],
        );

        let mut legs: Vec<Arc<dyn CarrierLeg>> = Vec::new();
        for lane in 0..2 {
            let nick = format!("narrow-lane{lane}");
            let (tx, rx) = mpsc::channel(256);
            hub.client_endpoints.write().unwrap().insert(nick.clone(), tx);
            legs.push(Arc::new(UnicastMockLeg {
                lane_id: lane,
                hub: Arc::clone(&hub),
                nick,
                rx: Mutex::new(rx),
                closed: AtomicBool::new(false),
                close_notify: Notify::new(),
            }));
        }
        let crypto = Arc::new(SessionCrypto::new(&psk, Role::Client));
        let (engine, frame_rx) = MultipathEngine::start(
            crypto,
            legs,
            FecConfig {
                enabled: false,
                ..Default::default()
            },
        );
        let (mux, _inc_s, _inc_u) = StreamMux::start(engine, frame_rx, 1);

        tokio::time::sleep(Duration::from_millis(1100)).await;
        let st = server.stats().await;
        assert_eq!(st.clients.len(), 1);
        let c = &st.clients[0];
        assert_eq!(c.active_lanes, 2, "expected 2 active lanes, got {:?}", c);
        assert!(
            c.rtt_ms >= 100.0 && c.rtt_ms < 500.0,
            "expected real ~120ms RTT (not 50ms fallback from 6 idle lanes), got {:?}",
            c
        );

        mux.close().await;
        server.close().await;
        Ok(())
    }
