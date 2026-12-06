use anyhow::Result;
use serde::Serialize;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{mpsc, Mutex};
use tracing::{debug, warn};

use crate::carrier::{CarrierLeg, LegHealth};
use crate::config::FecConfig;
use crate::crypto::{OpenOutcome, SessionCrypto};
use crate::fec::{FecDecoder, FecEncoder};
use crate::wire::MuxFrame;

const LEG_PING_INTERVAL: Duration = Duration::from_millis(500);
const LEG_STALE_AFTER: Duration = Duration::from_secs(8);
const FEC_FLUSH_INTERVAL: Duration = Duration::from_millis(15);

#[derive(Debug, Clone, Serialize)]
pub struct LegStats {
    pub id: usize,
    pub name: String,
    pub health: LegHealth,
    pub rtt_ms: f64,
    pub tx_bytes: u64,
    pub rx_bytes: u64,
    pub max_bitrate_bps: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct MultipathStats {
    pub fec_recovered: u64,
    pub legs: Vec<LegStats>,
}

struct TokenBucket {
    rate_bytes_per_sec: f64,
    burst_bytes: f64,
    tokens: f64,
    last_refill: Instant,
}

impl TokenBucket {
    fn new(max_bitrate_bps: u64) -> Self {
        let rate = (max_bitrate_bps as f64 / 8.0).max(64_000.0);

        let burst = (rate * 0.06).max(48.0 * 1024.0);
        Self {
            rate_bytes_per_sec: rate,
            burst_bytes: burst,
            tokens: burst,
            last_refill: Instant::now(),
        }
    }

    fn refill(&mut self, now: Instant) {
        let elapsed = now.duration_since(self.last_refill).as_secs_f64();
        if elapsed > 0.0 {
            self.tokens = (self.tokens + elapsed * self.rate_bytes_per_sec).min(self.burst_bytes);
            self.last_refill = now;
        }
    }

    fn try_consume(&mut self, bytes: usize) -> Option<Duration> {
        let now = Instant::now();
        self.refill(now);
        let need = bytes as f64;
        if self.tokens >= need {
            self.tokens -= need;
            None
        } else {
            let deficit = need - self.tokens;
            let wait_secs = deficit / self.rate_bytes_per_sec;
            Some(Duration::from_secs_f64(wait_secs.min(0.1)))
        }
    }

    fn available_tokens(&mut self) -> f64 {
        self.refill(Instant::now());
        self.tokens
    }
}

struct LegRuntime {
    id: u8,
    carrier: Arc<dyn CarrierLeg>,
    pacer: Mutex<TokenBucket>,
    rtt_us: AtomicU64,
    last_rtt_us: AtomicU64,
    base_rtt_us: AtomicU64,
    last_rx_unix_ms: AtomicU64,
    tx_bytes: AtomicU64,
    rx_bytes: AtomicU64,
}

impl LegRuntime {
    fn is_usable(&self) -> bool {
        matches!(self.carrier.health(), LegHealth::Up | LegHealth::Degraded)
    }

    fn effective_health(&self) -> LegHealth {
        let base = self.carrier.health();
        if base != LegHealth::Up {
            return base;
        }
        let last = self.last_rx_unix_ms.load(Ordering::Relaxed);
        if last == 0 {
            return LegHealth::Up;
        }
        let now = now_unix_ms();
        if now.saturating_sub(last) > LEG_STALE_AFTER.as_millis() as u64 {
            LegHealth::Degraded
        } else {
            LegHealth::Up
        }
    }

    fn rtt_us(&self) -> u64 {
        let v = self.rtt_us.load(Ordering::Relaxed);
        if v == 0 { 50_000 } else { v }
    }
}

pub struct MultipathEngine {
    crypto: Arc<SessionCrypto>,
    legs: Vec<Arc<LegRuntime>>,
    fec_tx: Mutex<FecEncoder>,
    fec_rx: Mutex<FecDecoder>,
    rr_cursor: AtomicU64,
    closed: AtomicBool,
}

impl MultipathEngine {
    pub fn start(
        crypto: Arc<SessionCrypto>,
        carriers: Vec<Arc<dyn CarrierLeg>>,
        fec_cfg: FecConfig,
    ) -> (Arc<Self>, mpsc::Receiver<MuxFrame>) {
        let mut legs = Vec::with_capacity(carriers.len());
        for (i, carrier) in carriers.into_iter().enumerate() {
            legs.push(Arc::new(LegRuntime {
                id: i as u8,
                pacer: Mutex::new(TokenBucket::new(carrier.max_bitrate_bps())),
                carrier,
                rtt_us: AtomicU64::new(0),
                last_rtt_us: AtomicU64::new(0),
                base_rtt_us: AtomicU64::new(0),
                last_rx_unix_ms: AtomicU64::new(0),
                tx_bytes: AtomicU64::new(0),
                rx_bytes: AtomicU64::new(0),
            }));
        }

        let engine = Arc::new(Self {
            crypto,
            legs,
            fec_tx: Mutex::new(FecEncoder::new(fec_cfg)),
            fec_rx: Mutex::new(FecDecoder::new()),
            rr_cursor: AtomicU64::new(0),
            closed: AtomicBool::new(false),
        });

        let (rx_tx, rx_rx) = mpsc::channel(2048);

        for leg in &engine.legs {
            let eng = Arc::clone(&engine);
            let leg = Arc::clone(leg);
            let out_tx = rx_tx.clone();
            tokio::spawn(async move {
                eng.leg_recv_loop(leg, out_tx).await;
            });
        }

        {
            let eng = Arc::clone(&engine);
            tokio::spawn(async move {
                eng.maintenance_loop().await;
            });
        }

        (engine, rx_rx)
    }

    pub fn stats(&self) -> MultipathStats {
        let fec_recovered = self
            .fec_rx
            .try_lock()
            .map(|d| d.recovered_count())
            .unwrap_or(0);
        let legs = self
            .legs
            .iter()
            .map(|l| LegStats {
                id: l.id as usize,
                name: l.carrier.name().to_string(),
                health: l.effective_health(),
                rtt_ms: (l.rtt_us.load(Ordering::Relaxed) as f64) / 1000.0,
                tx_bytes: l.tx_bytes.load(Ordering::Relaxed),
                rx_bytes: l.rx_bytes.load(Ordering::Relaxed),
                max_bitrate_bps: l.carrier.max_bitrate_bps(),
            })
            .collect();
        MultipathStats {
            fec_recovered,
            legs,
        }
    }

    pub fn min_rtt(&self) -> Duration {
        let min_us = self
            .legs
            .iter()
            .filter(|l| l.is_usable())
            .map(|l| l.rtt_us())
            .min()
            .unwrap_or(80_000);
        Duration::from_micros(min_us)
    }

    pub fn all_legs_reliable(&self) -> bool {
        !self.legs.is_empty() && self.legs.iter().all(|l| l.carrier.is_reliable())
    }

    pub fn any_leg_usable(&self) -> bool {
        self.legs.iter().any(|l| l.is_usable())
    }

    pub fn base_rtt_secs(&self) -> f64 {
        let mut best_us = u64::MAX;
        for l in &self.legs {
            if l.is_usable() {
                let b = l.base_rtt_us.load(Ordering::Relaxed);
                let v = if b > 0 { b } else { l.rtt_us() };
                if v < best_us {
                    best_us = v;
                }
            }
        }
        if best_us == u64::MAX { 0.12 } else { (best_us as f64) / 1_000_000.0 }
    }

    pub fn queue_delay_ms(&self) -> u64 {
        let mut max_q_us: u64 = 0;
        for l in &self.legs {
            if !l.is_usable() {
                continue;
            }
            let base = l.base_rtt_us.load(Ordering::Relaxed);
            let last = l.last_rtt_us.load(Ordering::Relaxed);
            if base > 0 && last > base {
                max_q_us = max_q_us.max(last - base);
            }
        }
        max_q_us / 1000
    }

    pub fn active_peer_leg_count(&self) -> usize {
        let now = now_unix_ms();
        let paired = self
            .legs
            .iter()
            .filter(|l| {
                if l.effective_health() != LegHealth::Up {
                    return false;
                }
                let rtt = l.rtt_us.load(Ordering::Relaxed);
                let last = l.last_rx_unix_ms.load(Ordering::Relaxed);
                rtt > 0 && last > 0 && now.saturating_sub(last) <= LEG_STALE_AFTER.as_millis() as u64
            })
            .count();
        if paired > 0 {
            paired
        } else {
            self.legs.iter().filter(|l| l.is_usable()).count().max(1)
        }
    }

    pub async fn send_frame(&self, frame: &MuxFrame) -> Result<()> {
        self.send_frame_with_offset(frame, 0).await
    }

    pub async fn send_frame_with_offset(&self, frame: &MuxFrame, lane_offset: u32) -> Result<()> {
        let raw = frame.encode();
        let priority = frame.is_priority();
        let affinity_key = frame_affinity_key(frame).map(|k| k.wrapping_add(lane_offset));

        if priority {
            let shard = crate::fec::FecShard {
                block_id: 0,
                shard_idx: 0,
                data_n: 1,
                parity_n: 0,
                orig_len: raw.len() as u16,
                payload: raw,
            }
            .encode();
            let dup = matches!(
                frame,
                MuxFrame::StreamSyn { .. }
                    | MuxFrame::StreamSynAck { .. }
                    | MuxFrame::StreamFin { .. }
                    | MuxFrame::StreamRst { .. }
            ) || (!self.all_legs_reliable() && matches!(frame, MuxFrame::UdpData { .. }));
            return self.dispatch_priority_shard(&shard, dup, affinity_key).await;
        }

        let shards = {
            let mut enc = self.fec_tx.lock().await;
            enc.push_data(raw)?
        };
        for shard in shards {
            self.dispatch_bulk_shard(&shard, affinity_key).await?;
        }
        Ok(())
    }

    async fn send_on_leg(&self, leg: &Arc<LegRuntime>, frame: &MuxFrame) -> Result<()> {
        if !leg.is_usable() {
            return Ok(());
        }
        let raw = frame.encode();
        let shard = crate::fec::FecShard {
            block_id: 0,
            shard_idx: 0,
            data_n: 1,
            parity_n: 0,
            orig_len: raw.len() as u16,
            payload: raw,
        }
        .encode();
        let mut sealed = Vec::with_capacity(shard.len() + crate::crypto::OVERHEAD);
        self.crypto.seal_into(&shard, &mut sealed)?;
        leg.tx_bytes.fetch_add(sealed.len() as u64, Ordering::Relaxed);
        let _ = leg.carrier.send_priority(sealed).await;
        Ok(())
    }

    fn pick_reliable_lane(&self, affinity_key: Option<u32>, skip_id: Option<u8>) -> Arc<LegRuntime> {
        let now = now_unix_ms();
        let is_paired_up = |l: &Arc<LegRuntime>| -> bool {
            if l.effective_health() != LegHealth::Up {
                return false;
            }
            let rtt = l.rtt_us.load(Ordering::Relaxed);
            let last = l.last_rx_unix_ms.load(Ordering::Relaxed);
            rtt > 0 && last > 0 && now.saturating_sub(last) <= LEG_STALE_AFTER.as_millis() as u64
        };

        let mut span = 0usize;
        for (i, l) in self.legs.iter().enumerate() {
            let rtt = l.rtt_us.load(Ordering::Relaxed);
            let last = l.last_rx_unix_ms.load(Ordering::Relaxed);
            if rtt > 0 && last > 0 && now.saturating_sub(last) <= 60_000 {
                span = i + 1;
            }
        }
        if span == 0 {
            span = self.legs.len();
        }

        let home = match affinity_key {
            Some(k) => (k as usize) % span,
            None => (self.rr_cursor.fetch_add(1, Ordering::Relaxed) as usize) % span,
        };

        for off in 0..span {
            let l = &self.legs[(home + off) % span];
            if skip_id == Some(l.id) {
                continue;
            }
            if is_paired_up(l) {
                return Arc::clone(l);
            }
        }

        for off in 0..span {
            let l = &self.legs[(home + off) % span];
            if skip_id == Some(l.id) {
                continue;
            }
            if l.effective_health() == LegHealth::Up {
                return Arc::clone(l);
            }
        }

        for l in &self.legs {
            if skip_id != Some(l.id) && l.is_usable() {
                return Arc::clone(l);
            }
        }
        Arc::clone(&self.legs[home % self.legs.len()])
    }

    async fn dispatch_priority_shard(
        &self,
        shard: &[u8],
        duplicate: bool,
        affinity_key: Option<u32>,
    ) -> Result<()> {
        let mut sealed = Vec::with_capacity(shard.len() + crate::crypto::OVERHEAD);
        self.crypto.seal_into(shard, &mut sealed)?;

        if self.all_legs_reliable() {
            let primary = self.pick_reliable_lane(affinity_key, None);
            primary.tx_bytes.fetch_add(sealed.len() as u64, Ordering::Relaxed);
            let _ = primary.carrier.send_priority(sealed.clone()).await;
            if duplicate && self.legs.len() >= 2 {
                let backup = self.pick_reliable_lane(affinity_key, Some(primary.id));
                if backup.id != primary.id {
                    backup.tx_bytes.fetch_add(sealed.len() as u64, Ordering::Relaxed);
                    let _ = backup.carrier.send_priority(sealed).await;
                }
            }
            return Ok(());
        }

        let mut candidates: Vec<&Arc<LegRuntime>> = self
            .legs
            .iter()
            .filter(|l| l.is_usable())
            .collect();
        if candidates.is_empty() {
            candidates = self.legs.iter().collect();
        }
        candidates.sort_by_key(|l| {
            let penalty = if l.effective_health() == LegHealth::Up { 0 } else { 500_000 };
            l.rtt_us() + penalty
        });

        let send_count = if duplicate && candidates.len() >= 2 { 2 } else { 1 };
        for leg in candidates.into_iter().take(send_count) {
            leg.tx_bytes.fetch_add(sealed.len() as u64, Ordering::Relaxed);
            let _ = leg.carrier.send_priority(sealed.clone()).await;
        }
        Ok(())
    }

    async fn dispatch_bulk_shard(&self, shard: &[u8], affinity_key: Option<u32>) -> Result<()> {
        let leg = self
            .select_bulk_leg(shard.len() + crate::crypto::OVERHEAD, affinity_key)
            .await;

        loop {
            let wait = {
                let mut pacer = leg.pacer.lock().await;
                pacer.try_consume(shard.len() + crate::crypto::OVERHEAD)
            };
            match wait {
                None => break,
                Some(d) => tokio::time::sleep(d).await,
            }
        }
        let mut sealed = Vec::with_capacity(shard.len() + crate::crypto::OVERHEAD);
        self.crypto.seal_into(shard, &mut sealed)?;
        leg.tx_bytes.fetch_add(sealed.len() as u64, Ordering::Relaxed);
        let _ = leg.carrier.send_packet(sealed).await;
        Ok(())
    }

    async fn select_bulk_leg(&self, need_bytes: usize, affinity_key: Option<u32>) -> Arc<LegRuntime> {
        if self.all_legs_reliable() {
            return self.pick_reliable_lane(affinity_key, None);
        }

        let usable: Vec<Arc<LegRuntime>> = self
            .legs
            .iter()
            .filter(|l| l.is_usable())
            .cloned()
            .collect();
        if usable.is_empty() {
            return Arc::clone(&self.legs[0]);
        }
        if usable.len() == 1 {
            return usable[0].clone();
        }

        let start = self.rr_cursor.fetch_add(1, Ordering::Relaxed) as usize;
        let mut best: Option<(i64, Arc<LegRuntime>)> = None;
        for offset in 0..usable.len() {
            let leg = &usable[(start + offset) % usable.len()];
            let avail = {
                let mut pacer = leg.pacer.lock().await;
                pacer.available_tokens()
            };
            let health_bonus: i64 = if leg.effective_health() == LegHealth::Up { 100_000 } else { 0 };
            let token_bonus: i64 = if avail >= need_bytes as f64 { 50_000 } else { 0 };
            let rtt_penalty: i64 = (leg.rtt_us() / 1000) as i64;

            let rr_bonus: i64 = (usable.len() - offset) as i64 * 10;
            let score = health_bonus + token_bonus + rr_bonus - rtt_penalty;
            if best.as_ref().map_or(true, |(s, _)| score > *s) {
                best = Some((score, Arc::clone(leg)));
            }
        }
        best.map(|(_, l)| l).unwrap_or_else(|| usable[0].clone())
    }

    async fn leg_recv_loop(&self, leg: Arc<LegRuntime>, out_tx: mpsc::Sender<MuxFrame>) {
        let mut plain = Vec::with_capacity(2048);
        loop {
            if self.closed.load(Ordering::Relaxed) {
                break;
            }
            let raw = match leg.carrier.recv_packet().await {
                Ok(p) => p,
                Err(err) => {
                    if self.closed.load(Ordering::Relaxed) {
                        break;
                    }
                    warn!(leg = leg.carrier.name(), error = %err, "carrier recv ended");
                    tokio::time::sleep(Duration::from_millis(200)).await;
                    continue;
                }
            };
            leg.rx_bytes.fetch_add(raw.len() as u64, Ordering::Relaxed);
            match self.crypto.open_into_detailed(&raw, &mut plain) {
                Ok(OpenOutcome::Accepted) => {
                    leg.carrier.on_rx_authenticated();
                }
                Ok(OpenOutcome::DuplicateRecent) => {

                    leg.carrier.on_rx_authenticated();
                    continue;
                }
                Err(err) => {
                    debug!(leg = leg.carrier.name(), error = %err, "drop unauthenticated/stale packet");
                    continue;
                }
            }
            leg.last_rx_unix_ms.store(now_unix_ms(), Ordering::Relaxed);

            let payloads = {
                let mut dec = self.fec_rx.lock().await;
                match dec.push_shard(&plain) {
                    Ok(v) => v,
                    Err(err) => {
                        debug!(leg = leg.carrier.name(), error = %err, "drop bad fec shard");
                        continue;
                    }
                }
            };

            for payload in payloads {
                match MuxFrame::decode(&payload) {
                    Ok(MuxFrame::LegPing { leg_id, ts_micros }) => {
                        let pong = MuxFrame::LegPong {
                            leg_id,
                            ts_micros,
                            rx_loss_ppm: 0,
                        };

                        let reply_leg = self
                            .legs
                            .get(leg_id as usize)
                            .filter(|l| l.is_usable())
                            .unwrap_or(&leg);
                        let _ = self.send_on_leg(reply_leg, &pong).await;
                    }
                    Ok(MuxFrame::LegPong {
                        leg_id,
                        ts_micros,
                        rx_loss_ppm,
                    }) => {
                        if leg_id != leg.id {
                            continue;
                        }
                        let now_us = now_unix_us();
                        if now_us >= ts_micros {
                            let sample = now_us - ts_micros;
                            if sample < 10_000_000 {
                                leg.last_rtt_us.store(sample, Ordering::Relaxed);
                                let prev = leg.rtt_us.load(Ordering::Relaxed);
                                let ewma = if prev == 0 {
                                    sample
                                } else {
                                    (prev * 3 + sample) / 4
                                };
                                leg.rtt_us.store(ewma, Ordering::Relaxed);
                                let base = leg.base_rtt_us.load(Ordering::Relaxed);
                                if base == 0 || sample < base {
                                    leg.base_rtt_us.store(sample, Ordering::Relaxed);
                                }
                            }
                        }
                        if rx_loss_ppm > 0 {
                            let mut enc = self.fec_tx.lock().await;
                            enc.adapt_to_loss(rx_loss_ppm as f64 / 1_000_000.0);
                        }
                    }
                    Ok(frame) => {
                        if out_tx.send(frame).await.is_err() {
                            return;
                        }
                    }
                    Err(err) => {
                        debug!(leg = leg.carrier.name(), error = %err, "drop malformed mux frame");
                    }
                }
            }
        }
    }

    async fn maintenance_loop(&self) {
        let mut ping_tick = tokio::time::interval(LEG_PING_INTERVAL);
        let mut fec_tick = tokio::time::interval(FEC_FLUSH_INTERVAL);
        let mut base_decay_tick = tokio::time::interval(Duration::from_secs(30));
        base_decay_tick.tick().await;
        loop {
            if self.closed.load(Ordering::Relaxed) {
                break;
            }
            tokio::select! {
                _ = ping_tick.tick() => {
                    let ts = now_unix_us();
                    for leg in &self.legs {
                        let ping = MuxFrame::LegPing { leg_id: leg.id, ts_micros: ts };
                        let _ = self.send_on_leg(leg, &ping).await;
                    }
                }
                _ = base_decay_tick.tick() => {

                    for leg in &self.legs {
                        let base = leg.base_rtt_us.load(Ordering::Relaxed);
                        let last = leg.last_rtt_us.load(Ordering::Relaxed);
                        if base > 0 && last > base && last < base.saturating_mul(2) {
                            let nudged = (base + base / 50).min(last);
                            leg.base_rtt_us.store(nudged, Ordering::Relaxed);
                        }
                    }
                }
                _ = fec_tick.tick() => {
                    let shards = {
                        let mut enc = self.fec_tx.lock().await;
                        enc.flush_partial().unwrap_or_default()
                    };
                    for shard in shards {
                        let _ = self.dispatch_bulk_shard(&shard, None).await;
                    }
                }
            }
        }
    }

    pub async fn close(&self) {
        if self.closed.swap(true, Ordering::Relaxed) {
            return;
        }
        debug!("shutting down multipath engine ({} legs)", self.legs.len());
        for leg in &self.legs {
            leg.carrier.close().await;
        }
    }
}

fn frame_affinity_key(frame: &MuxFrame) -> Option<u32> {
    match frame {

        MuxFrame::StreamSyn { stream_id, .. }
        | MuxFrame::StreamSynAck { stream_id, .. }
        | MuxFrame::StreamData { stream_id, .. }
        | MuxFrame::StreamAck { stream_id, .. }
        | MuxFrame::StreamFin { stream_id, .. }
        | MuxFrame::StreamRst { stream_id } => Some(*stream_id >> 1),
        MuxFrame::UdpData { flow_id, .. } | MuxFrame::UdpClose { flow_id } => Some(*flow_id),
        MuxFrame::LegPing { .. } | MuxFrame::LegPong { .. } => None,
    }
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn now_unix_us() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_micros() as u64
}
