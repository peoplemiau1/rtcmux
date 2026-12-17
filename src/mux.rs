use anyhow::{anyhow, bail, Result};
use serde::Serialize;
use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, oneshot, Mutex, Notify};
use tracing::debug;

use crate::multipath::{MultipathEngine, MultipathStats};
use crate::wire::{MuxFrame, TargetAddr};

pub const MAX_STREAM_CHUNK: usize = 1200;
const STREAM_RWND_BYTES: u32 = 1024 * 1024;
const MAX_STREAM_INFLIGHT: usize = 192;
const MIN_GLOBAL_CWND: usize = 32;
const INIT_GLOBAL_CWND: usize = 64;
const MAX_GLOBAL_CWND: usize = 140;
const STREAM_FAIR_BYPASS: usize = 2;
const MAX_RETX_PER_TICK: usize = 16;
const RETX_TICK: Duration = Duration::from_millis(15);
const ACK_DELAY_MAX_PKTS: usize = 2;

#[derive(Debug, Clone, Serialize)]
pub struct MuxStats {
    pub active_streams: usize,
    pub total_tx_bytes: u64,
    pub total_rx_bytes: u64,
    pub retransmits: u64,
    pub multipath: MultipathStats,
}

pub struct IncomingStream {
    pub stream_id: u32,
    pub target: TargetAddr,
    pub handle: MuxStream,
}

#[derive(Debug, Clone)]
pub struct IncomingUdp {
    pub flow_id: u32,
    pub target: TargetAddr,
    pub payload: Vec<u8>,
}

struct SentPkt {
    frame: MuxFrame,
    sent_at: Instant,
    retries: u32,
    sacked: bool,
}

struct StreamState {
    next_tx_seq: u32,
    tx_unacked: BTreeMap<u32, SentPkt>,
    fin_sent: bool,

    next_rx_seq: u32,
    rx_ooo: BTreeMap<u32, Vec<u8>>,
    rx_fin_seq: Option<u32>,
    rx_unacked_count: usize,

    syn_waiter: Option<oneshot::Sender<bool>>,
    syn_acked: bool,

    app_rx_tx: Option<mpsc::Sender<Vec<u8>>>,
    closed: bool,
}

impl StreamState {
    fn new(app_rx_tx: mpsc::Sender<Vec<u8>>) -> Self {
        Self {
            next_tx_seq: 1,
            tx_unacked: BTreeMap::new(),
            fin_sent: false,
            next_rx_seq: 1,
            rx_ooo: BTreeMap::new(),
            rx_fin_seq: None,
            rx_unacked_count: 0,
            syn_waiter: None,
            syn_acked: false,
            app_rx_tx: Some(app_rx_tx),
            closed: false,
        }
    }

    fn is_fully_done(&self) -> bool {
        self.app_rx_tx.is_none() && self.fin_sent && self.tx_unacked.is_empty()
    }

    fn build_sack_bits(&self) -> u64 {
        let mut bits = 0u64;
        for &seq in self.rx_ooo.keys() {
            if seq > self.next_rx_seq {
                let delta = seq - self.next_rx_seq;
                if (1..=64).contains(&delta) {
                    bits |= 1u64 << (delta - 1);
                }
            }
        }
        bits
    }
}

pub struct StreamMux {
    engine: Arc<MultipathEngine>,
    streams: Mutex<HashMap<u32, StreamState>>,
    next_stream_id: AtomicU32,
    total_tx_bytes: AtomicU64,
    total_rx_bytes: AtomicU64,
    retransmits: AtomicU64,
    acked_pkts: AtomicU64,
    global_cwnd: AtomicUsize,
    cwnd_notify: Notify,
    closed: AtomicBool,
}

pub struct MuxStream {
    stream_id: u32,
    mux: Arc<StreamMux>,
    rx: mpsc::Receiver<Vec<u8>>,
}

impl MuxStream {
    pub fn id(&self) -> u32 {
        self.stream_id
    }

    pub async fn write_all(&self, mut data: &[u8]) -> Result<()> {
        while !data.is_empty() {
            let n = data.len().min(MAX_STREAM_CHUNK);
            let chunk = data[..n].to_vec();
            data = &data[n..];
            self.mux.send_stream_chunk(self.stream_id, chunk).await?;
        }
        Ok(())
    }

    pub async fn read_chunk(&mut self) -> Option<Vec<u8>> {
        self.rx.recv().await
    }

    pub async fn finish(&self) {
        self.mux.send_stream_fin(self.stream_id).await;
    }

    pub async fn reset(&self) {
        self.mux.send_stream_rst(self.stream_id).await;
    }
}

impl StreamMux {
    pub fn start(
        engine: Arc<MultipathEngine>,
        mut frame_rx: mpsc::Receiver<MuxFrame>,
        start_id: u32,
    ) -> (
        Arc<Self>,
        mpsc::Receiver<IncomingStream>,
        mpsc::Receiver<IncomingUdp>,
    ) {
        let mux = Arc::new(Self {
            engine,
            streams: Mutex::new(HashMap::new()),
            next_stream_id: AtomicU32::new(start_id.max(1)),
            total_tx_bytes: AtomicU64::new(0),
            total_rx_bytes: AtomicU64::new(0),
            retransmits: AtomicU64::new(0),
            acked_pkts: AtomicU64::new(0),
            global_cwnd: AtomicUsize::new(INIT_GLOBAL_CWND),
            cwnd_notify: Notify::new(),
            closed: AtomicBool::new(false),
        });

        let (inc_stream_tx, inc_stream_rx) = mpsc::channel(256);
        let (inc_udp_tx, inc_udp_rx) = mpsc::channel(2048);

        {
            let m = Arc::clone(&mux);
            tokio::spawn(async move {
                while let Some(frame) = frame_rx.recv().await {
                    m.handle_frame(frame, &inc_stream_tx, &inc_udp_tx).await;
                }
            });
        }

        {
            let m = Arc::clone(&mux);
            tokio::spawn(async move {
                m.retransmit_loop().await;
            });
        }

        (mux, inc_stream_rx, inc_udp_rx)
    }

    pub async fn close(&self) {
        if self.closed.swap(true, Ordering::Relaxed) {
            return;
        }
        self.streams.lock().await.clear();
        self.cwnd_notify.notify_waiters();
        self.engine.close().await;
    }

    pub async fn stats(&self) -> MuxStats {
        let active_streams = self.streams.lock().await.len();
        MuxStats {
            active_streams,
            total_tx_bytes: self.total_tx_bytes.load(Ordering::Relaxed),
            total_rx_bytes: self.total_rx_bytes.load(Ordering::Relaxed),
            retransmits: self.retransmits.load(Ordering::Relaxed),
            multipath: self.engine.stats(),
        }
    }

    pub async fn open_stream(self: &Arc<Self>, target: TargetAddr) -> Result<MuxStream> {
        let stream_id = self.next_stream_id.fetch_add(2, Ordering::Relaxed);
        let (app_tx, app_rx) = mpsc::channel(256);
        let (syn_tx, syn_rx) = oneshot::channel();
        {
            let mut map = self.streams.lock().await;
            let mut st = StreamState::new(app_tx);
            st.syn_waiter = Some(syn_tx);
            map.insert(stream_id, st);
        }

        let syn = MuxFrame::StreamSyn {
            stream_id,
            target,
        };

        self.engine.send_frame(&syn).await?;
        let mut syn_rx = syn_rx;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
        let mut next_retry = tokio::time::Instant::now() + Duration::from_millis(800);
        let ok = loop {
            tokio::select! {
                res = &mut syn_rx => {
                    break res.unwrap_or(false);
                }
                _ = tokio::time::sleep_until(next_retry) => {
                    if tokio::time::Instant::now() >= deadline {
                        let mut map = self.streams.lock().await;
                        map.remove(&stream_id);
                        bail!("stream {stream_id} SYN timed out");
                    }
                    let _ = self.engine.send_frame(&syn).await;
                    next_retry = tokio::time::Instant::now() + Duration::from_millis(1200);
                }
            }
        };
        if !ok {
            let mut map = self.streams.lock().await;
            map.remove(&stream_id);
            bail!("remote refused stream {stream_id}");
        }

        Ok(MuxStream {
            stream_id,
            mux: Arc::clone(self),
            rx: app_rx,
        })
    }

    pub async fn reply_syn_ack(&self, stream_id: u32, ok: bool) -> Result<()> {
        {
            let mut map = self.streams.lock().await;
            if ok {
                if let Some(st) = map.get_mut(&stream_id) {
                    st.syn_acked = true;
                }
            } else {
                map.remove(&stream_id);
            }
        }
        self.engine
            .send_frame(&MuxFrame::StreamSynAck { stream_id, ok })
            .await
    }

    pub async fn send_udp(&self, flow_id: u32, target: TargetAddr, payload: Vec<u8>) -> Result<()> {
        self.total_tx_bytes
            .fetch_add(payload.len() as u64, Ordering::Relaxed);
        self.engine
            .send_frame(&MuxFrame::UdpData {
                flow_id,
                target,
                payload,
            })
            .await
    }

    pub async fn send_udp_close(&self, flow_id: u32) -> Result<()> {
        self.engine
            .send_frame(&MuxFrame::UdpClose { flow_id })
            .await
    }

    pub async fn write_stream_id(&self, stream_id: u32, payload: Vec<u8>) -> Result<()> {
        self.send_stream_chunk(stream_id, payload).await
    }

    pub async fn finish_stream_id(&self, stream_id: u32) {
        self.send_stream_fin(stream_id).await
    }

    pub async fn reset_stream_id(&self, stream_id: u32) {
        self.send_stream_rst(stream_id).await
    }

    pub async fn is_stream_active(&self, stream_id: u32) -> bool {
        self.streams.lock().await.contains_key(&stream_id)
    }

    async fn send_stream_chunk(&self, stream_id: u32, payload: Vec<u8>) -> Result<()> {

        let frame = loop {
            let notified = self.cwnd_notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            let maybe_frame = {
                let mut map = self.streams.lock().await;
                let cwnd = self.global_cwnd.load(Ordering::Relaxed);
                let total_inflight: usize = map.values().map(|s| s.tx_unacked.len()).sum();
                let st = map
                    .get_mut(&stream_id)
                    .ok_or_else(|| anyhow!("stream {stream_id} closed"))?;
                if st.closed {
                    bail!("stream {stream_id} reset");
                }

                let fair_bypass = st.tx_unacked.len() < STREAM_FAIR_BYPASS;
                if (fair_bypass || total_inflight < cwnd) && st.tx_unacked.len() < MAX_STREAM_INFLIGHT {
                    let seq = st.next_tx_seq;
                    st.next_tx_seq = st.next_tx_seq.wrapping_add(1).max(1);
                    let f = MuxFrame::StreamData {
                        stream_id,
                        seq,
                        payload: payload.clone(),
                    };
                    st.tx_unacked.insert(
                        seq,
                        SentPkt {
                            frame: f.clone(),
                            sent_at: Instant::now(),
                            retries: 0,
                            sacked: false,
                        },
                    );
                    Some(f)
                } else {
                    None
                }
            };
            if let Some(f) = maybe_frame {
                break f;
            }
            tokio::select! {
                _ = notified => {}
                _ = tokio::time::sleep(Duration::from_millis(5)) => {}
            }
        };

        self.total_tx_bytes
            .fetch_add(payload.len() as u64, Ordering::Relaxed);
        self.engine.send_frame(&frame).await
    }

    async fn send_stream_fin(&self, stream_id: u32) {
        let frame = {
            let mut map = self.streams.lock().await;
            let Some(st) = map.get_mut(&stream_id) else {
                return;
            };
            if st.fin_sent || st.closed {
                return;
            }
            st.fin_sent = true;
            let seq = st.next_tx_seq;
            st.next_tx_seq = st.next_tx_seq.wrapping_add(1).max(1);
            let f = MuxFrame::StreamFin { stream_id, seq };
            st.tx_unacked.insert(
                seq,
                SentPkt {
                    frame: f.clone(),
                    sent_at: Instant::now(),
                    retries: 0,
                    sacked: false,
                },
            );
            f
        };
        let _ = self.engine.send_frame(&frame).await;
    }

    async fn send_stream_rst(&self, stream_id: u32) {
        {
            let mut map = self.streams.lock().await;
            if let Some(st) = map.get_mut(&stream_id) {
                st.closed = true;
            }
            map.remove(&stream_id);
        }
        self.cwnd_notify.notify_waiters();
        let _ = self
            .engine
            .send_frame(&MuxFrame::StreamRst { stream_id })
            .await;
    }

    async fn handle_frame(
        self: &Arc<Self>,
        frame: MuxFrame,
        inc_stream_tx: &mpsc::Sender<IncomingStream>,
        inc_udp_tx: &mpsc::Sender<IncomingUdp>,
    ) {
        match frame {
            MuxFrame::StreamSyn { stream_id, target } => {
                let mut map = self.streams.lock().await;
                if let Some(existing) = map.get(&stream_id) {

                    let already_acked = existing.syn_acked;
                    drop(map);
                    if already_acked {
                        let _ = self.reply_syn_ack(stream_id, true).await;
                    }
                    return;
                }
                let (app_tx, app_rx) = mpsc::channel(256);
                map.insert(stream_id, StreamState::new(app_tx));
                drop(map);
                let handle = MuxStream {
                    stream_id,
                    mux: Arc::clone(self),
                    rx: app_rx,
                };
                if inc_stream_tx
                    .send(IncomingStream {
                        stream_id,
                        target,
                        handle,
                    })
                    .await
                    .is_err()
                {
                    let _ = self.reply_syn_ack(stream_id, false).await;
                }
            }
            MuxFrame::StreamSynAck { stream_id, ok } => {
                let mut map = self.streams.lock().await;
                if let Some(st) = map.get_mut(&stream_id) {
                    if let Some(waiter) = st.syn_waiter.take() {
                        let _ = waiter.send(ok);
                    }
                }
            }
            MuxFrame::StreamData {
                stream_id,
                seq,
                payload,
            } => {
                let (deliver, ack_frame, reached_fin) = {
                    let mut map = self.streams.lock().await;
                    let Some(st) = map.get_mut(&stream_id) else {
                        return;
                    };
                    if seq >= st.next_rx_seq {
                        st.rx_ooo.entry(seq).or_insert(payload);
                    }
                    let mut deliver = Vec::new();
                    while let Some(chunk) = st.rx_ooo.remove(&st.next_rx_seq) {
                        self.total_rx_bytes
                            .fetch_add(chunk.len() as u64, Ordering::Relaxed);
                        deliver.push(chunk);
                        st.next_rx_seq = st.next_rx_seq.wrapping_add(1).max(1);
                    }
                    let reached_fin = st.rx_fin_seq == Some(st.next_rx_seq);
                    if reached_fin {
                        st.next_rx_seq = st.next_rx_seq.wrapping_add(1).max(1);
                    }
                    st.rx_unacked_count += 1;
                    let should_ack =
                        st.rx_unacked_count >= ACK_DELAY_MAX_PKTS || !st.rx_ooo.is_empty() || reached_fin;
                    let ack_frame = if should_ack {
                        st.rx_unacked_count = 0;
                        Some(MuxFrame::StreamAck {
                            stream_id,
                            ack_seq: st.next_rx_seq,
                            sack_bits: st.build_sack_bits(),
                            rwnd: STREAM_RWND_BYTES,
                        })
                    } else {
                        None
                    };
                    let app_tx = st.app_rx_tx.clone();
                    ((app_tx, deliver), ack_frame, reached_fin)
                };

                if let Some(tx) = deliver.0 {
                    for chunk in deliver.1 {
                        if tx.send(chunk).await.is_err() {
                            self.send_stream_rst(stream_id).await;
                            return;
                        }
                    }
                }
                if let Some(ack) = ack_frame {
                    let _ = self.engine.send_frame(&ack).await;
                }
                if reached_fin {

                    let mut map = self.streams.lock().await;
                    if let Some(st) = map.get_mut(&stream_id) {
                        st.app_rx_tx = None;
                        if st.is_fully_done() {
                            map.remove(&stream_id);
                        }
                    }
                }
            }
            MuxFrame::StreamFin { stream_id, seq } => {
                let (ack, done) = {
                    let mut map = self.streams.lock().await;
                    let Some(st) = map.get_mut(&stream_id) else {
                        return;
                    };
                    st.rx_fin_seq = Some(seq);
                    let done = st.next_rx_seq == seq;
                    if done {
                        st.next_rx_seq = st.next_rx_seq.wrapping_add(1).max(1);
                        st.app_rx_tx = None;
                    }
                    let ack = MuxFrame::StreamAck {
                        stream_id,
                        ack_seq: st.next_rx_seq,
                        sack_bits: st.build_sack_bits(),
                        rwnd: STREAM_RWND_BYTES,
                    };
                    if st.is_fully_done() {
                        map.remove(&stream_id);
                    }
                    (ack, done)
                };
                let _ = self.engine.send_frame(&ack).await;
                debug!(stream_id, done, "handled StreamFin");
            }
            MuxFrame::StreamAck {
                stream_id,
                ack_seq,
                sack_bits,
                ..
            } => {
                let reliable = self.engine.all_legs_reliable();
                let mut fast_retx = Vec::new();
                {
                    let mut map = self.streams.lock().await;
                    if let Some(st) = map.get_mut(&stream_id) {
                        let before = st.tx_unacked.len();
                        st.tx_unacked.retain(|&seq, _| seq >= ack_seq);
                        let acked = before.saturating_sub(st.tx_unacked.len());
                        if acked > 0 {
                            self.acked_pkts.fetch_add(acked as u64, Ordering::Relaxed);
                            self.cwnd_notify.notify_waiters();
                        }
                        let mut highest_sacked = ack_seq;
                        for (&seq, pkt) in st.tx_unacked.iter_mut() {
                            if seq > ack_seq {
                                let delta = seq - ack_seq;
                                if (1..=64).contains(&delta) && (sack_bits & (1u64 << (delta - 1))) != 0 {
                                    pkt.sacked = true;
                                    highest_sacked = highest_sacked.max(seq);
                                }
                            }
                        }

                        let hole_thresh = if reliable { 4 } else { 3 };
                        let min_age = if reliable {
                            (self.engine.min_rtt() * 2).clamp(Duration::from_millis(450), Duration::from_millis(1200))
                        } else {
                            Duration::from_millis(40)
                        };
                        if highest_sacked >= ack_seq + hole_thresh {
                            let now = Instant::now();
                            for (&seq, pkt) in st.tx_unacked.iter_mut() {
                                if seq + 2 < highest_sacked
                                    && !pkt.sacked
                                    && now.duration_since(pkt.sent_at) >= min_age
                                    && fast_retx.len() < MAX_RETX_PER_TICK
                                {
                                    pkt.sent_at = now;
                                    pkt.retries += 1;
                                    fast_retx.push((pkt.frame.clone(), pkt.retries));
                                }
                            }
                        }
                        if st.is_fully_done() {
                            map.remove(&stream_id);
                        }
                    }
                }
                for (f, retry_num) in fast_retx {
                    self.retransmits.fetch_add(1, Ordering::Relaxed);
                    let _ = self.engine.send_frame_with_offset(&f, retry_num).await;
                }
            }
            MuxFrame::StreamRst { stream_id } => {
                self.streams.lock().await.remove(&stream_id);
                self.cwnd_notify.notify_waiters();
            }
            MuxFrame::UdpData {
                flow_id,
                target,
                payload,
            } => {
                self.total_rx_bytes
                    .fetch_add(payload.len() as u64, Ordering::Relaxed);
                let _ = inc_udp_tx.try_send(IncomingUdp {
                    flow_id,
                    target,
                    payload,
                });
            }
            MuxFrame::UdpClose { .. } | MuxFrame::LegPing { .. } | MuxFrame::LegPong { .. } => {}
        }
    }

    async fn retransmit_loop(&self) {
        let mut tick = tokio::time::interval(RETX_TICK);
        let mut last_cwnd_at = Instant::now();
        let mut last_backoff_at = Instant::now()
            .checked_sub(Duration::from_secs(10))
            .unwrap_or_else(Instant::now);
        let mut last_acked: u64 = 0;
        let mut ewma_delivery_pps: f64 = 0.0;

        loop {
            tick.tick().await;
            if self.closed.load(Ordering::Relaxed) {
                break;
            }
            let reliable = self.engine.all_legs_reliable();

            let base_rto = if reliable {
                (self.engine.min_rtt() * 6).clamp(Duration::from_millis(1600), Duration::from_secs(4))
            } else {
                (self.engine.min_rtt() * 3).clamp(Duration::from_millis(180), Duration::from_secs(2))
            };
            let max_retries: u32 = if reliable { 10 } else { 20 };

            let now = Instant::now();
            let mut due_retx = Vec::new();
            let mut due_acks = Vec::new();
            let mut dead_streams = Vec::new();
            let mut total_inflight: usize = 0;

            {
                let mut map = self.streams.lock().await;
                for (&stream_id, st) in map.iter_mut() {
                    total_inflight += st.tx_unacked.len();
                    if st.rx_unacked_count > 0 {
                        st.rx_unacked_count = 0;
                        due_acks.push(MuxFrame::StreamAck {
                            stream_id,
                            ack_seq: st.next_rx_seq,
                            sack_bits: st.build_sack_bits(),
                            rwnd: STREAM_RWND_BYTES,
                        });
                    }
                    for pkt in st.tx_unacked.values_mut() {
                        let age = now.duration_since(pkt.sent_at);
                        if !self.engine.any_leg_usable() {

                            if age >= Duration::from_secs(25) {
                                dead_streams.push(stream_id);
                                break;
                            }
                            continue;
                        }
                        let pkt_rto = if reliable {
                            base_rto
                        } else {
                            base_rto * (1 + pkt.retries.min(4))
                        };
                        if !pkt.sacked && age >= pkt_rto {
                            if pkt.retries >= max_retries {
                                dead_streams.push(stream_id);
                                break;
                            }
                            if due_retx.len() < MAX_RETX_PER_TICK {
                                pkt.sent_at = now;
                                pkt.retries += 1;
                                due_retx.push((pkt.frame.clone(), pkt.retries));
                            }
                        }
                    }
                }
                for id in &dead_streams {
                    map.remove(id);
                }
                if !dead_streams.is_empty() {
                    self.cwnd_notify.notify_waiters();
                }
            }

            for ack in due_acks {
                let _ = self.engine.send_frame(&ack).await;
            }
            if self.engine.any_leg_usable() {
                for (f, retry_num) in due_retx {
                    self.retransmits.fetch_add(1, Ordering::Relaxed);
                    let _ = self.engine.send_frame_with_offset(&f, retry_num).await;
                }
            }
            for id in dead_streams {
                let _ = self.engine.send_frame(&MuxFrame::StreamRst { stream_id: id }).await;
            }

            let elapsed = now.duration_since(last_cwnd_at).as_secs_f64();
            if elapsed >= 0.25 {
                last_cwnd_at = now;
                let cur_acked = self.acked_pkts.load(Ordering::Relaxed);
                let delta_acked = cur_acked.saturating_sub(last_acked);
                last_acked = cur_acked;

                let sample_pps = (delta_acked as f64) / elapsed;
                if delta_acked > 0 {
                    ewma_delivery_pps = if ewma_delivery_pps <= 1.0 {
                        sample_pps
                    } else {
                        ewma_delivery_pps * 0.5 + sample_pps * 0.5
                    };
                }

                let q_ms = self.engine.queue_delay_ms();
                let active_lanes = self.engine.active_peer_leg_count();
                let cur = self.global_cwnd.load(Ordering::Relaxed);
                let backoff_cooldown = self
                    .engine
                    .min_rtt()
                    .clamp(Duration::from_millis(500), Duration::from_secs(2));
                let can_backoff = now.duration_since(last_backoff_at) >= backoff_cooldown;
                let (next, backed_off, decay_pps) = compute_next_cwnd(
                    cur,
                    q_ms,
                    delta_acked,
                    total_inflight,
                    ewma_delivery_pps,
                    self.engine.base_rtt_secs(),
                    active_lanes,
                    can_backoff,
                );
                if decay_pps {
                    ewma_delivery_pps *= 0.5;
                }
                if backed_off {
                    last_backoff_at = now;
                }
                if next != cur {
                    self.global_cwnd.store(next, Ordering::Relaxed);
                    if next > cur {
                        self.cwnd_notify.notify_waiters();
                    }
                }
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn compute_next_cwnd(
    cur: usize,
    q_ms: u64,
    delta_acked: u64,
    total_inflight: usize,
    ewma_delivery_pps: f64,
    base_rtt_secs: f64,
    active_lanes: usize,
    can_backoff: bool,
) -> (usize, bool, bool) {
    let dyn_max_cwnd = (60 + active_lanes * 40).clamp(MAX_GLOBAL_CWND, 380);
    if q_ms > 450 {
        if can_backoff {
            (((cur * 55) / 100).max(MIN_GLOBAL_CWND), true, false)
        } else {
            (cur, false, false)
        }
    } else if q_ms > 200 {
        if can_backoff {
            (((cur * 75) / 100).max(MIN_GLOBAL_CWND), true, false)
        } else {
            (cur, false, false)
        }
    } else if delta_acked > 0 && q_ms < 150 {
        let bdp = (ewma_delivery_pps * base_rtt_secs * 1.35).ceil() as usize;
        let target = (bdp + 16 * active_lanes.min(4)).clamp(MIN_GLOBAL_CWND, dyn_max_cwnd);
        let next = if target > cur {
            (cur + 24).min(target)
        } else {
            target
        };
        (next, false, false)
    } else if total_inflight == 0 {
        (INIT_GLOBAL_CWND, false, true)
    } else {
        (cur, false, false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cwnd_backoff_respects_cooldown_and_grows_on_low_delay() {
        let (next, backed_off, decay) = compute_next_cwnd(200, 500, 10, 100, 400.0, 0.25, 6, true);
        assert_eq!(next, 110);
        assert!(backed_off);
        assert!(!decay);

        // Inside cooldown window: do not repeatedly halve cwnd.
        let (held, backed_off, _) = compute_next_cwnd(next, 500, 0, 100, 400.0, 0.25, 6, false);
        assert_eq!(held, 110);
        assert!(!backed_off);

        let (mild, backed_off, _) = compute_next_cwnd(200, 250, 10, 100, 400.0, 0.25, 6, true);
        assert_eq!(mild, 150);
        assert!(backed_off);

        // Low queue delay with accurate 250ms base RTT grows by +24 toward BDP target.
        let (grown, backed_off, _) = compute_next_cwnd(110, 40, 50, 80, 1000.0, 0.25, 6, true);
        assert_eq!(grown, 134);
        assert!(!backed_off);

        // Idle resets to INIT_GLOBAL_CWND.
        let (idle, _, decay) = compute_next_cwnd(200, 170, 0, 0, 400.0, 0.25, 6, true);
        assert_eq!(idle, INIT_GLOBAL_CWND);
        assert!(decay);
    }
}
