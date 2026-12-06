use anyhow::{bail, Context, Result};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{lookup_host, TcpListener, TcpStream, UdpSocket};
use tokio::sync::{mpsc, Mutex};
use tracing::{debug, info, warn};

use crate::mux::{IncomingStream, IncomingUdp, StreamMux};
use crate::wire::TargetAddr;

const DNS_CACHE_TTL: Duration = Duration::from_secs(15);
const DIAL_TIMEOUT: Duration = Duration::from_secs(4);
const UDP_IDLE_TIMEOUT: Duration = Duration::from_secs(90);

pub struct CachedResolver {
    cache: Mutex<HashMap<String, (Instant, Vec<IpAddr>)>>,
    allow_private: bool,
}

impl CachedResolver {
    pub fn new(allow_private: bool) -> Self {
        Self {
            cache: Mutex::new(HashMap::new()),
            allow_private,
        }
    }

    pub async fn resolve(&self, target: &TargetAddr) -> Result<Vec<SocketAddr>> {
        let port = target.port();
        if port == 0 {
            bail!("zero destination port");
        }
        match target {
            TargetAddr::Ipv4(ip, _) => {
                let ip = IpAddr::V4(*ip);
                self.check_allowed(ip)?;
                Ok(vec![SocketAddr::new(ip, port)])
            }
            TargetAddr::Ipv6(ip, _) => {
                let ip = IpAddr::V6(*ip);
                self.check_allowed(ip)?;
                Ok(vec![SocketAddr::new(ip, port)])
            }
            TargetAddr::Domain(host, _) => {
                if let Ok(ip) = host.parse::<IpAddr>() {
                    self.check_allowed(ip)?;
                    return Ok(vec![SocketAddr::new(ip, port)]);
                }
                let now = Instant::now();
                {
                    let map = self.cache.lock().await;
                    if let Some((exp, ips)) = map.get(host) {
                        if *exp > now && !ips.is_empty() {
                            return Ok(ips.iter().map(|&ip| SocketAddr::new(ip, port)).collect());
                        }
                    }
                }
                let resolved: Vec<IpAddr> = lookup_host((host.as_str(), port))
                    .await
                    .with_context(|| format!("dns lookup {host}"))?
                    .map(|sa| sa.ip())
                    .collect();

                let mut v4 = Vec::new();
                let mut v6 = Vec::new();
                for ip in resolved {
                    if self.check_allowed(ip).is_err() {
                        continue;
                    }
                    match ip {
                        IpAddr::V4(_) => {
                            if !v4.contains(&ip) {
                                v4.push(ip);
                            }
                        }
                        IpAddr::V6(_) => {
                            if !v6.contains(&ip) {
                                v6.push(ip);
                            }
                        }
                    }
                }
                v4.extend(v6);
                if v4.is_empty() {
                    bail!("no allowed ip for {host}");
                }
                {
                    let mut map = self.cache.lock().await;
                    if map.len() > 2048 {
                        map.retain(|_, (exp, _)| *exp > now);
                    }
                    map.insert(host.clone(), (now + DNS_CACHE_TTL, v4.clone()));
                }
                Ok(v4.into_iter().map(|ip| SocketAddr::new(ip, port)).collect())
            }
        }
    }

    fn check_allowed(&self, ip: IpAddr) -> Result<()> {
        if self.allow_private {
            return Ok(());
        }
        let blocked = match ip {
            IpAddr::V4(v4) => {
                v4.is_loopback()
                    || v4.is_private()
                    || v4.is_link_local()
                    || v4.is_unspecified()
                    || v4.is_broadcast()
                    || v4.is_multicast()
            }
            IpAddr::V6(v6) => {
                v6.is_loopback()
                    || v6.is_unspecified()
                    || v6.is_multicast()
                    || v6.is_unique_local()
                    || v6.is_unicast_link_local()
            }
        };
        if blocked {
            bail!("blocked private/loopback target {ip}");
        }
        Ok(())
    }
}

pub async fn run_server_egress(
    mux: Arc<StreamMux>,
    mut stream_rx: mpsc::Receiver<IncomingStream>,
    mut udp_rx: mpsc::Receiver<IncomingUdp>,
    allow_private: bool,
) {
    let resolver = Arc::new(CachedResolver::new(allow_private));

    {
        let mux_udp = Arc::clone(&mux);
        let res_udp = Arc::clone(&resolver);
        tokio::spawn(async move {
            let flows_v4: Arc<Mutex<HashMap<u32, Arc<UdpSocket>>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let flows_v6: Arc<Mutex<HashMap<u32, Arc<UdpSocket>>>> =
                Arc::new(Mutex::new(HashMap::new()));

            while let Some(pkt) = udp_rx.recv().await {
                let addrs = match res_udp.resolve(&pkt.target).await {
                    Ok(a) => a,
                    Err(err) => {
                        debug!(error = %err, "udp egress resolve failed");
                        continue;
                    }
                };
                let dest = addrs[0];
                let (map, bind_addr) = match dest {
                    SocketAddr::V4(_) => (
                        &flows_v4,
                        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0),
                    ),
                    SocketAddr::V6(_) => (
                        &flows_v6,
                        SocketAddr::new(IpAddr::V6(std::net::Ipv6Addr::UNSPECIFIED), 0),
                    ),
                };

                let sock = { map.lock().await.get(&pkt.flow_id).cloned() };
                let sock = match sock {
                    Some(s) => s,
                    None => {
                        let Ok(s) = UdpSocket::bind(bind_addr).await else {
                            continue;
                        };
                        let s = Arc::new(s);
                        map.lock().await.insert(pkt.flow_id, Arc::clone(&s));

                        let s_read = Arc::clone(&s);
                        let mux_reply = Arc::clone(&mux_udp);
                        let map_rm = Arc::clone(map);
                        let flow_id = pkt.flow_id;
                        tokio::spawn(async move {
                            let mut buf = vec![0u8; 4096];
                            loop {
                                match tokio::time::timeout(UDP_IDLE_TIMEOUT, s_read.recv_from(&mut buf)).await {
                                    Ok(Ok((n, src))) if n > 0 => {
                                        let src_target = match src {
                                            SocketAddr::V4(v4) => TargetAddr::Ipv4(*v4.ip(), v4.port()),
                                            SocketAddr::V6(v6) => TargetAddr::Ipv6(*v6.ip(), v6.port()),
                                        };
                                        let _ = mux_reply
                                            .send_udp(flow_id, src_target, buf[..n].to_vec())
                                            .await;
                                    }
                                    _ => break,
                                }
                            }
                            map_rm.lock().await.remove(&flow_id);
                        });
                        s
                    }
                };
                let _ = sock.send_to(&pkt.payload, dest).await;
            }
        });
    }

    while let Some(inc) = stream_rx.recv().await {
        let mux = Arc::clone(&mux);
        let resolver = Arc::clone(&resolver);
        tokio::spawn(async move {
            handle_egress_stream(inc, mux, resolver).await;
        });
    }
}

async fn handle_egress_stream(
    mut inc: IncomingStream,
    mux: Arc<StreamMux>,
    resolver: Arc<CachedResolver>,
) {
    let addrs = match resolver.resolve(&inc.target).await {
        Ok(a) => a,
        Err(err) => {
            warn!(stream_id = inc.stream_id, target = ?inc.target, error = %err, "egress resolve failed");
            let _ = mux.reply_syn_ack(inc.stream_id, false).await;
            return;
        }
    };

    let mut tcp = None;
    for addr in addrs.iter().take(4) {
        if let Ok(Ok(conn)) = tokio::time::timeout(DIAL_TIMEOUT, TcpStream::connect(addr)).await {
            let _ = conn.set_nodelay(true);
            tcp = Some(conn);
            break;
        }
    }
    let Some(tcp) = tcp else {
        warn!(stream_id = inc.stream_id, target = ?inc.target, "egress dial failed");
        let _ = mux.reply_syn_ack(inc.stream_id, false).await;
        return;
    };

    if matches!(inc.target, TargetAddr::Ipv4(_, _) | TargetAddr::Ipv6(_, _)) {
        debug!(stream_id = inc.stream_id, target = ?inc.target, "egress direct-IP connected");
    }
    if mux.reply_syn_ack(inc.stream_id, true).await.is_err() {
        return;
    }

    let (mut tcp_rd, mut tcp_wr) = tcp.into_split();
    let sid = inc.stream_id;

    let (state_tx, mut state_rx) = tokio::sync::watch::channel(0u8);

    let mux_rd = Arc::clone(&mux);
    let from_mux = async move {
        while let Some(chunk) = inc.handle.read_chunk().await {
            if tcp_wr.write_all(&chunk).await.is_err() {
                inc.handle.reset().await;
                let _ = state_tx.send(2);
                return;
            }
        }
        let _ = tcp_wr.shutdown().await;
        if mux_rd.is_stream_active(sid).await {
            let _ = state_tx.send(1);
        } else {
            let _ = state_tx.send(2);
        }
    };

    let mux_wr = Arc::clone(&mux);
    let to_mux = async move {
        let mut buf = vec![0u8; 16 * 1024];
        let mut aborted = false;
        loop {
            let half_closed = *state_rx.borrow() == 1;
            if *state_rx.borrow() == 2 {
                aborted = true;
                break;
            }
            let read_res = if half_closed {
                tokio::select! {
                    r = tokio::time::timeout(Duration::from_secs(10), tcp_rd.read(&mut buf)) => {
                        match r {
                            Ok(inner) => Some(inner),
                            Err(_) => { aborted = true; None }
                        }
                    }
                    Ok(_) = state_rx.wait_for(|v| *v == 2) => {
                        aborted = true;
                        None
                    }
                }
            } else {
                tokio::select! {
                    r = tcp_rd.read(&mut buf) => Some(r),
                    res = state_rx.changed() => {
                        if *state_rx.borrow() == 2 {
                            aborted = true;
                            None
                        } else if res.is_err() {

                            continue;
                        } else {
                            continue;
                        }
                    }
                }
            };
            match read_res {
                Some(Ok(0)) => break,
                Some(Ok(n)) => {
                    let mut slice = &buf[..n];
                    while !slice.is_empty() {
                        let c = slice.len().min(crate::mux::MAX_STREAM_CHUNK);
                        if mux_wr.write_stream_id(sid, slice[..c].to_vec()).await.is_err() {
                            return;
                        }
                        slice = &slice[c..];
                    }
                }
                Some(Err(_)) | None => break,
            }
        }
        if !aborted {
            mux_wr.finish_stream_id(sid).await;
        } else {
            mux_wr.reset_stream_id(sid).await;
        }
    };

    tokio::join!(from_mux, to_mux);
}

pub async fn run_stats_http(listen: String, mux: Arc<StreamMux>) {
    let listener = match TcpListener::bind(&listen).await {
        Ok(l) => l,
        Err(err) => {
            warn!(%listen, error = %err, "failed to bind stats http");
            return;
        }
    };
    info!(%listen, "stats HTTP listening on /stats");
    loop {
        let Ok((mut sock, _)) = listener.accept().await else {
            continue;
        };
        let mux = Arc::clone(&mux);
        tokio::spawn(async move {
            let mut req = [0u8; 512];
            let _ = tokio::time::timeout(Duration::from_secs(2), sock.read(&mut req)).await;
            let body = serde_json::to_string_pretty(&mux.stats().await).unwrap_or_else(|_| "{}".into());
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = sock.write_all(resp.as_bytes()).await;
        });
    }
}
