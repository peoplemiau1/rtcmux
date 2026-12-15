use std::collections::VecDeque;
use std::ffi::CStr;
use std::os::raw::c_char;
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Arc, Mutex, Once, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::{oneshot, watch};
use tokio::task::JoinHandle;
use tracing::field::{Field, Visit};
use tracing::{Event, Level, Subscriber};
use tracing_subscriber::layer::{Context, SubscriberExt};
use tracing_subscriber::util::SubscriberInitExt;
use tracing_subscriber::Layer;
use url::Url;

use crate::carrier::ktalk::{KtalkCarrier, RoomPeerFallback};
use crate::carrier::{CarrierLeg, LegHealth};
use crate::config::{Config, LegConfig, Role};
use crate::crypto::SessionCrypto;
use crate::multipath::MultipathEngine;
use crate::mux::StreamMux;
use crate::socks5::{run_socks5_server_with_options, Socks5Options};

const MAX_LOG_LINES: usize = 250;

#[repr(C)]
pub struct RtcmuxStats {
    pub state: i32,
    pub up_legs: i32,
    pub total_legs: i32,
    pub bound_port: u16,
    pub min_rtt_ms: f64,
    pub rx_bytes: u64,
    pub tx_bytes: u64,
    pub started_at_ms: i64,
}

struct ActiveClient {
    engine: Arc<MultipathEngine>,
    mux: Arc<StreamMux>,
    shutdown_tx: watch::Sender<bool>,
    server_handle: JoinHandle<()>,
    monitor_handle: JoinHandle<()>,
    state: Arc<AtomicI32>,
    bound_port: u16,
    total_legs: i32,
    started_at_ms: i64,
}

struct LogStore {
    pending: VecDeque<String>,
    last_error: String,
}

impl LogStore {
    fn new() -> Self {
        Self {
            pending: VecDeque::with_capacity(MAX_LOG_LINES),
            last_error: String::new(),
        }
    }

    fn push(&mut self, level: &str, msg: &str) {
        if self.pending.len() >= MAX_LOG_LINES {
            self.pending.pop_front();
        }
        self.pending.push_back(format!("[{level}] {msg}"));
    }
}

struct MsgVisitor {
    message: String,
    extra: Vec<String>,
}

impl MsgVisitor {
    fn new() -> Self {
        Self {
            message: String::new(),
            extra: Vec::new(),
        }
    }
}

impl Visit for MsgVisitor {
    fn record_debug(&mut self, field: &Field, value: &dyn std::fmt::Debug) {
        if field.name() == "message" {
            self.message = format!("{value:?}");
        } else {
            self.extra.push(format!("{}={:?}", field.name(), value));
        }
    }

    fn record_str(&mut self, field: &Field, value: &str) {
        if field.name() == "message" {
            self.message = value.to_string();
        } else {
            self.extra.push(format!("{}={}", field.name(), value));
        }
    }
}

struct FfiTracingLayer;

impl<S: Subscriber> Layer<S> for FfiTracingLayer {
    fn on_event(&self, event: &Event<'_>, _ctx: Context<'_, S>) {
        let level = *event.metadata().level();
        if level > Level::WARN {
            return;
        }
        let tag = match level {
            Level::ERROR => "ERR",
            Level::WARN => "WRN",
            _ => "INF",
        };
        let mut visitor = MsgVisitor::new();
        event.record(&mut visitor);
        let text = if visitor.extra.is_empty() {
            visitor.message
        } else if visitor.message.is_empty() {
            visitor.extra.join(" ")
        } else {
            format!("{} ({})", visitor.message, visitor.extra.join(" "))
        };
        if !text.is_empty() {
            push_log(tag, &text);
        }
    }
}

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static CLIENT: OnceLock<Mutex<Option<ActiveClient>>> = OnceLock::new();
static LOGS: OnceLock<Mutex<LogStore>> = OnceLock::new();
static TRACING_INIT: Once = Once::new();

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("rtcmux tokio runtime")
    })
}

fn client_lock() -> &'static Mutex<Option<ActiveClient>> {
    CLIENT.get_or_init(|| Mutex::new(None))
}

fn logs_lock() -> &'static Mutex<LogStore> {
    LOGS.get_or_init(|| Mutex::new(LogStore::new()))
}

fn ensure_tracing() {
    TRACING_INIT.call_once(|| {
        let _ = tracing_subscriber::registry().with(FfiTracingLayer).try_init();
    });
}

fn push_log(level: &str, msg: &str) {
    if let Ok(mut guard) = logs_lock().lock() {
        guard.push(level, msg);
    }
}

fn set_last_error(msg: &str) {
    if let Ok(mut guard) = logs_lock().lock() {
        guard.last_error = msg.to_string();
        guard.push("ERR", msg);
    }
}

fn now_unix_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

fn read_cstr(ptr: *const c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .ok()
        .map(|s| s.to_string())
}

fn write_cstr(src: &str, dst: *mut c_char, cap: usize) -> usize {
    if dst.is_null() || cap == 0 {
        return 0;
    }
    let bytes = src.as_bytes();
    let max_copy = cap - 1;
    let n = bytes.len().min(max_copy);
    unsafe {
        std::ptr::copy_nonoverlapping(bytes.as_ptr(), dst as *mut u8, n);
        *dst.add(n) = 0;
    }
    n
}

fn parse_link_meta(raw: &str) -> Result<(String, String, String), String> {
    let cleaned: String = raw.chars().filter(|c| !c.is_whitespace()).collect();
    if cleaned.is_empty() {
        return Err("Empty link".to_string());
    }
    let cfg = Config::from_share_link(&cleaned, "127.0.0.1:0".to_string())
        .map_err(|e| e.to_string())?;

    let u = Url::parse(&cleaned).map_err(|e| e.to_string())?;
    let label = u
        .fragment()
        .filter(|s| !s.is_empty())
        .map(|s| percent_decode(s))
        .unwrap_or_else(|| "rtcmux".to_string());

    let rooms: Vec<String> = cfg
        .legs
        .iter()
        .filter_map(|l| match l {
            LegConfig::Ktalk { room_url, .. } => Some(room_url.clone()),
            _ => None,
        })
        .collect();

    let summary = if let Some(first) = rooms.first() {
        let base = Url::parse(first)
            .ok()
            .map(|ru| format!("{}{}", ru.host_str().unwrap_or(""), ru.path()))
            .unwrap_or_else(|| first.clone());
        if rooms.len() > 1 {
            format!("{base} (+{})", rooms.len() - 1)
        } else {
            base
        }
    } else {
        String::new()
    };

    Ok((cleaned, label, summary))
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex_str) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(b) = u8::from_str_radix(hex_str, 16) {
                    out.push(b);
                    i += 3;
                    continue;
                }
            }
        } else if bytes[i] == b'+' {
            out.push(b' ');
            i += 1;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8(out).unwrap_or_else(|_| s.to_string())
}

fn stop_inner() {
    let old = {
        match client_lock().lock() {
            Ok(mut guard) => guard.take(),
            Err(_) => None,
        }
    };
    if let Some(active) = old {
        active.state.store(0, Ordering::Relaxed);
        let _ = active.shutdown_tx.send(true);
        active.monitor_handle.abort();
        let rt = runtime();
        rt.block_on(async move {
            let _ = tokio::time::timeout(Duration::from_millis(600), active.server_handle).await;
            active.mux.close().await;
            active.engine.close().await;
        });
        push_log("INF", "Stopped");
    }
}

#[no_mangle]
pub extern "C" fn rtcmux_validate_link(
    link_cstr: *const c_char,
    label_buf: *mut c_char,
    label_cap: usize,
    summary_buf: *mut c_char,
    summary_cap: usize,
) -> i32 {
    let raw = match read_cstr(link_cstr) {
        Some(s) => s,
        None => return 0,
    };
    match parse_link_meta(&raw) {
        Ok((_cleaned, label, summary)) => {
            write_cstr(&label, label_buf, label_cap);
            write_cstr(&summary, summary_buf, summary_cap);
            1
        }
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "C" fn rtcmux_start(
    link_cstr: *const c_char,
    bind_cstr: *const c_char,
    port: u16,
    lanes: u32,
    allow_quic: u8,
    allow_ipv6: u8,
) -> i32 {
    ensure_tracing();
    stop_inner();

    let raw_link = match read_cstr(link_cstr) {
        Some(s) => s,
        None => {
            set_last_error("Start failed: missing link");
            return -1;
        }
    };
    let bind_host = read_cstr(bind_cstr)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "127.0.0.1".to_string());

    let (cleaned_link, _label, summary) = match parse_link_meta(&raw_link) {
        Ok(v) => v,
        Err(e) => {
            set_last_error(&format!("Start failed: {e}"));
            return -1;
        }
    };

    let safe_lanes = (lanes as usize).clamp(2, 8);
    let listen_addr = format!("{bind_host}:{port}");
    let cfg = match Config::from_share_link(&cleaned_link, listen_addr.clone()) {
        Ok(c) => c,
        Err(e) => {
            set_last_error(&format!("Start failed: {e}"));
            return -1;
        }
    };

    let psk = match cfg.psk_bytes() {
        Ok(p) => p,
        Err(e) => {
            set_last_error(&format!("Start failed: {e}"));
            return -1;
        }
    };

    let options = Socks5Options {
        allow_quic: allow_quic != 0,
        allow_ipv6: allow_ipv6 != 0,
    };

    push_log(
        "INF",
        &format!(
            "Starting RTCMUX (SOCKS5, {}L, IPv6={}, QUIC={}) -> {}",
            safe_lanes,
            if options.allow_ipv6 { "ON" } else { "OFF" },
            if options.allow_quic { "ON" } else { "OFF" },
            summary
        ),
    );

    let rt = runtime();
    let started = rt.block_on(async move {
        #[cfg(target_os = "ios")]
        {
            if let Some(phys) = crate::ios_bypass::resolve_physical_interface() {
                push_log(
                    "INF",
                    &format!("Direct bypass via {} (if={})", phys.name, phys.index),
                );
            }
            for leg in &cfg.legs {
                if let LegConfig::Ktalk { room_url, .. } = leg {
                    if let Ok(parsed) = crate::carrier::ktalk::parse_room_url(room_url) {
                        crate::ios_bypass::prewarm_host(&parsed.host).await;
                    }
                }
            }
        }

        let crypto = Arc::new(SessionCrypto::new(&psk, Role::Client));
        let single_ktalk =
            cfg.legs.len() == 1 && matches!(cfg.legs[0], LegConfig::Ktalk { .. });

        let mut carriers: Vec<Arc<dyn CarrierLeg>> = Vec::with_capacity(if single_ktalk {
            safe_lanes
        } else {
            cfg.legs.len()
        });

        let base_phase = 15u64;
        for (idx, leg) in cfg.legs.iter().enumerate() {
            if let LegConfig::Ktalk {
                name,
                room_url,
                display_name,
                max_bitrate_bps,
            } = leg
            {
                if single_ktalk {
                    let room_fb = RoomPeerFallback::new();
                    for lane in 0..safe_lanes {
                        let leg_name = if lane == 0 {
                            name.clone()
                        } else {
                            format!("{name}-lane{}", lane + 1)
                        };
                        let phase =
                            (base_phase + (lane as u64) * (120 / safe_lanes as u64)) % 120;
                        let delay = Duration::from_millis((lane as u64) * 500);
                        let c = KtalkCarrier::start(
                            leg_name,
                            room_url,
                            display_name.clone(),
                            *max_bitrate_bps,
                            "c",
                            lane,
                            delay,
                            phase,
                            Arc::clone(&room_fb),
                        )?;
                        carriers.push(Arc::new(c));
                    }
                } else {
                    let phase0 = (base_phase + (idx as u64) * 25) % 120;
                    let c = KtalkCarrier::start(
                        name.clone(),
                        room_url,
                        display_name.clone(),
                        *max_bitrate_bps,
                        "c",
                        idx,
                        Duration::ZERO,
                        phase0,
                        RoomPeerFallback::new(),
                    )?;
                    carriers.push(Arc::new(c));
                }
            }
        }

        let total_legs = carriers.len() as i32;
        let (engine, frame_rx) = MultipathEngine::start(crypto, carriers, cfg.fec);
        let (mux, _stream_rx, udp_rx) = StreamMux::start(Arc::clone(&engine), frame_rx, 1);

        let (bound_tx, bound_rx) = oneshot::channel();
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let mux_srv = Arc::clone(&mux);
        let listen_clone = listen_addr.clone();
        let server_handle = tokio::spawn(async move {
            let _ = run_socks5_server_with_options(
                &listen_clone,
                mux_srv,
                udp_rx,
                options,
                Some(bound_tx),
                shutdown_rx,
            )
            .await;
        });

        let bound_addr = match tokio::time::timeout(Duration::from_secs(3), bound_rx).await {
            Ok(Ok(Ok(addr))) => addr,
            Ok(Ok(Err(e))) => {
                let _ = shutdown_tx.send(true);
                server_handle.abort();
                mux.close().await;
                engine.close().await;
                return Err(e);
            }
            _ => {
                let _ = shutdown_tx.send(true);
                server_handle.abort();
                mux.close().await;
                engine.close().await;
                return Err(anyhow::anyhow!("SOCKS5 bind timeout"));
            }
        };

        let state = Arc::new(AtomicI32::new(1));
        let eng_mon = Arc::clone(&engine);
        let state_mon = Arc::clone(&state);
        let monitor_handle = tokio::spawn(async move {
            let mut prev_state = 1i32;
            loop {
                tokio::time::sleep(Duration::from_millis(500)).await;
                let st = eng_mon.stats();
                let up = st
                    .legs
                    .iter()
                    .filter(|l| l.health == LegHealth::Up)
                    .count();
                let next = if up > 0 { 2 } else { 1 };
                state_mon.store(next, Ordering::Relaxed);
                if next != prev_state {
                    if next == 2 {
                        push_log(
                            "INF",
                            &format!("Connected ({}/{} legs)", up, st.legs.len()),
                        );
                    } else {
                        push_log("WRN", "Reconnecting legs...");
                    }
                    prev_state = next;
                }
            }
        });

        push_log("INF", &format!("SOCKS5 active on {}", bound_addr));

        Ok(ActiveClient {
            engine,
            mux,
            shutdown_tx,
            server_handle,
            monitor_handle,
            state,
            bound_port: bound_addr.port(),
            total_legs,
            started_at_ms: now_unix_ms(),
        })
    });

    match started {
        Ok(active) => {
            let bp = active.bound_port as i32;
            if let Ok(mut guard) = client_lock().lock() {
                *guard = Some(active);
            }
            bp
        }
        Err(e) => {
            set_last_error(&format!("Start failed: {e:#}"));
            -1
        }
    }
}

#[no_mangle]
pub extern "C" fn rtcmux_stop() {
    stop_inner();
}

#[no_mangle]
pub extern "C" fn rtcmux_get_stats(out: *mut RtcmuxStats) {
    if out.is_null() {
        return;
    }
    let mut snap = RtcmuxStats {
        state: 0,
        up_legs: 0,
        total_legs: 0,
        bound_port: 0,
        min_rtt_ms: 0.0,
        rx_bytes: 0,
        tx_bytes: 0,
        started_at_ms: 0,
    };

    if let Ok(guard) = client_lock().lock() {
        if let Some(active) = guard.as_ref() {
            let mp = active.engine.stats();
            let mut up = 0i32;
            let mut min_rtt = f64::MAX;
            let mut rx = 0u64;
            let mut tx = 0u64;
            for leg in &mp.legs {
                rx = rx.saturating_add(leg.rx_bytes);
                tx = tx.saturating_add(leg.tx_bytes);
                if leg.health == LegHealth::Up {
                    up += 1;
                    if leg.rtt_ms > 0.0 && leg.rtt_ms < min_rtt {
                        min_rtt = leg.rtt_ms;
                    }
                }
            }
            let st = if up > 0 {
                2
            } else {
                active.state.load(Ordering::Relaxed).max(1)
            };
            snap.state = st;
            snap.up_legs = up;
            snap.total_legs = active.total_legs;
            snap.bound_port = active.bound_port;
            snap.min_rtt_ms = if min_rtt < f64::MAX { min_rtt } else { 0.0 };
            snap.rx_bytes = rx;
            snap.tx_bytes = tx;
            snap.started_at_ms = active.started_at_ms;
        }
    }

    unsafe {
        *out = snap;
    }
}

#[no_mangle]
pub extern "C" fn rtcmux_poll_logs(out_buf: *mut c_char, cap: usize) -> usize {
    if out_buf.is_null() || cap == 0 {
        return 0;
    }
    let joined = match logs_lock().lock() {
        Ok(mut guard) => {
            if guard.pending.is_empty() {
                String::new()
            } else {
                let mut acc = String::new();
                while let Some(line) = guard.pending.pop_front() {
                    let sep = usize::from(!acc.is_empty());
                    if !acc.is_empty() && acc.len() + sep + line.len() + 1 >= cap {
                        guard.pending.push_front(line);
                        break;
                    }
                    if sep > 0 {
                        acc.push('\n');
                    }
                    acc.push_str(&line);
                }
                acc
            }
        }
        Err(_) => String::new(),
    };
    write_cstr(&joined, out_buf, cap)
}

#[no_mangle]
pub extern "C" fn rtcmux_clear_logs() {
    if let Ok(mut guard) = logs_lock().lock() {
        guard.pending.clear();
    }
}

#[no_mangle]
pub extern "C" fn rtcmux_set_outbound_interface(ifname_cstr: *const c_char, ifindex: u32) {
    let name = read_cstr(ifname_cstr).unwrap_or_default();
    crate::ios_bypass::set_hint_interface(&name, ifindex);
}

#[no_mangle]
pub extern "C" fn rtcmux_last_error(out_buf: *mut c_char, cap: usize) -> usize {
    let err = match logs_lock().lock() {
        Ok(guard) => guard.last_error.clone(),
        Err(_) => String::new(),
    };
    write_cstr(&err, out_buf, cap)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    #[test]
    fn validate_link_extracts_label_and_summary() {
        let link = CString::new(
            "  rtcmux://0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef@ktalk?room=https%3A%2F%2Fexample.ktalk.ru%2Froom1&fec=0#my%20node  ",
        )
        .unwrap();
        let mut label = [0 as c_char; 64];
        let mut summary = [0 as c_char; 128];
        let ok = rtcmux_validate_link(
            link.as_ptr(),
            label.as_mut_ptr(),
            label.len(),
            summary.as_mut_ptr(),
            summary.len(),
        );
        assert_eq!(ok, 1);
        let label_str = unsafe { CStr::from_ptr(label.as_ptr()) }.to_str().unwrap();
        let sum_str = unsafe { CStr::from_ptr(summary.as_ptr()) }.to_str().unwrap();
        assert_eq!(label_str, "my node");
        assert_eq!(sum_str, "example.ktalk.ru/room1");
    }

    #[test]
    fn validate_link_rejects_bad_uri() {
        let bad = CString::new("https://example.com").unwrap();
        let mut label = [0 as c_char; 32];
        let mut summary = [0 as c_char; 32];
        assert_eq!(
            rtcmux_validate_link(
                bad.as_ptr(),
                label.as_mut_ptr(),
                label.len(),
                summary.as_mut_ptr(),
                summary.len(),
            ),
            0
        );
    }

    #[test]
    fn offline_stats_and_error_logs() {
        rtcmux_stop();
        rtcmux_clear_logs();
        let mut st = RtcmuxStats {
            state: 9,
            up_legs: 9,
            total_legs: 9,
            bound_port: 9,
            min_rtt_ms: 9.0,
            rx_bytes: 9,
            tx_bytes: 9,
            started_at_ms: 9,
        };
        rtcmux_get_stats(&mut st);
        assert_eq!(st.state, 0);
        assert_eq!(st.bound_port, 0);

        let bad = CString::new("invalid").unwrap();
        let bind = CString::new("127.0.0.1").unwrap();
        let res = rtcmux_start(bad.as_ptr(), bind.as_ptr(), 0, 6, 0, 1);
        assert_eq!(res, -1);

        let mut err = [0 as c_char; 256];
        let n = rtcmux_last_error(err.as_mut_ptr(), err.len());
        assert!(n > 0);
        let mut log_buf = [0 as c_char; 1024];
        let ln = rtcmux_poll_logs(log_buf.as_mut_ptr(), log_buf.len());
        assert!(ln > 0);
    }
}
