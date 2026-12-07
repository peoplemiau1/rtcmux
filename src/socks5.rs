use anyhow::{bail, Context, Result};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpSocket, TcpStream, UdpSocket};
use tokio::sync::{mpsc, oneshot, watch, Mutex};
use tracing::{debug, info, warn};

use crate::mux::{IncomingUdp, StreamMux};
use crate::wire::TargetAddr;

#[derive(Debug, Clone, Copy)]
pub struct Socks5Options {
    pub allow_quic: bool,
    pub allow_ipv6: bool,
}

impl Default for Socks5Options {
    fn default() -> Self {
        Self {
            allow_quic: true,
            allow_ipv6: true,
        }
    }
}

pub async fn run_socks5_server(
    listen_addr: &str,
    mux: Arc<StreamMux>,
    udp_rx: mpsc::Receiver<IncomingUdp>,
) -> Result<()> {
    let (_tx, rx) = watch::channel(false);
    run_socks5_server_with_options(listen_addr, mux, udp_rx, Socks5Options::default(), None, rx).await
}

async fn bind_listener_with_fallback(listen_addr: &str) -> Result<TcpListener> {
    let parsed: SocketAddr = listen_addr
        .parse()
        .with_context(|| format!("invalid listen addr {listen_addr}"))?;

    let try_bind = |addr: SocketAddr| -> std::io::Result<TcpListener> {
        let sock = match addr {
            SocketAddr::V4(_) => TcpSocket::new_v4()?,
            SocketAddr::V6(_) => TcpSocket::new_v6()?,
        };
        let _ = sock.set_reuseaddr(true);
        sock.bind(addr)?;
        sock.listen(1024)
    };

    match try_bind(parsed) {
        Ok(l) => return Ok(l),
        Err(e)
            if (e.kind() == std::io::ErrorKind::AddrInUse
                || e.kind() == std::io::ErrorKind::PermissionDenied)
                && parsed.port() > 0 =>
        {
            let base = parsed.port();
            let mut candidates: Vec<u16> = (1u16..=10)
                .filter_map(|o| base.checked_add(o))
                .collect();
            for p in 10808u16..=10818 {
                if p != base && !candidates.contains(&p) {
                    candidates.push(p);
                }
            }
            for p in candidates {
                let alt = SocketAddr::new(parsed.ip(), p);
                if let Ok(l) = try_bind(alt) {
                    warn!(requested = base, bound = p, "requested SOCKS5 port unavailable, using fallback");
                    return Ok(l);
                }
            }
            let ephem = SocketAddr::new(parsed.ip(), 0);
            if let Ok(l) = try_bind(ephem) {
                let bound_p = l.local_addr().map(|a| a.port()).unwrap_or(0);
                warn!(requested = base, bound = bound_p, "requested SOCKS5 port unavailable, using ephemeral");
                return Ok(l);
            }
            return Err(anyhow::Error::new(e)).with_context(|| format!("bind socks5 {listen_addr}"));
        }
        Err(e) => return Err(anyhow::Error::new(e)).with_context(|| format!("bind socks5 {listen_addr}")),
    }
}

pub async fn run_socks5_server_with_options(
    listen_addr: &str,
    mux: Arc<StreamMux>,
    mut udp_rx: mpsc::Receiver<IncomingUdp>,
    options: Socks5Options,
    bound_tx: Option<oneshot::Sender<Result<SocketAddr>>>,
    mut shutdown_rx: watch::Receiver<bool>,
) -> Result<()> {
    let listener = match bind_listener_with_fallback(listen_addr).await {
        Ok(l) => {
            if let Some(tx) = bound_tx {
                let _ = tx.send(l.local_addr().map_err(anyhow::Error::from));
            }
            l
        }
        Err(err) => {
            if let Some(tx) = bound_tx {
                let _ = tx.send(Err(anyhow::anyhow!("{err:#}")));
            }
            return Err(err);
        }
    };
    let bound = listener.local_addr().ok();
    info!(addr = ?bound, quic = options.allow_quic, ipv6 = options.allow_ipv6, "SOCKS5 client proxy listening (TCP + UDP)");

    let udp_flows: Arc<Mutex<HashMap<u32, (Arc<UdpSocket>, SocketAddr)>>> =
        Arc::new(Mutex::new(HashMap::new()));
    let next_flow_id = Arc::new(AtomicU32::new(1));

    let udp_task = {
        let flows = Arc::clone(&udp_flows);
        tokio::spawn(async move {
            while let Some(pkt) = udp_rx.recv().await {
                let entry = flows.lock().await.get(&pkt.flow_id).cloned();
                if let Some((sock, client_addr)) = entry {
                    let wire = encode_socks5_udp(&pkt.target, &pkt.payload);
                    let _ = sock.send_to(&wire, client_addr).await;
                }
            }
        })
    };

    loop {
        tokio::select! {
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            accepted = listener.accept() => {
                let (stream, peer) = accepted?;
                let _ = stream.set_nodelay(true);
                let mux = Arc::clone(&mux);
                let udp_flows = Arc::clone(&udp_flows);
                let next_flow_id = Arc::clone(&next_flow_id);
                tokio::spawn(async move {
                    if let Err(err) = handle_socks5_conn(stream, mux, udp_flows, next_flow_id, options).await {
                        debug!(%peer, error = %err, "socks5 connection ended");
                    }
                });
            }
        }
    }

    udp_task.abort();
    Ok(())
}

async fn handle_socks5_conn(
    mut tcp: TcpStream,
    mux: Arc<StreamMux>,
    udp_flows: Arc<Mutex<HashMap<u32, (Arc<UdpSocket>, SocketAddr)>>>,
    next_flow_id: Arc<AtomicU32>,
    options: Socks5Options,
) -> Result<()> {
    let mut head = [0u8; 2];
    tcp.read_exact(&mut head).await?;
    if head[0] != 5 {
        bail!("unsupported socks version {}", head[0]);
    }
    let mut methods = vec![0u8; head[1] as usize];
    tcp.read_exact(&mut methods).await?;
    if !methods.contains(&0) {
        tcp.write_all(&[5, 0xff]).await?;
        bail!("client does not support no-auth");
    }
    tcp.write_all(&[5, 0]).await?;

    let mut req = [0u8; 4];
    tcp.read_exact(&mut req).await?;
    if req[0] != 5 {
        bail!("bad socks5 request version");
    }
    let cmd = req[1];
    let target = read_socks5_addr(&mut tcp, req[3]).await?;

    match cmd {
        1 => handle_tcp_connect(tcp, target, mux, options).await,
        3 => handle_udp_associate(tcp, mux, udp_flows, next_flow_id, options).await,
        _ => {
            tcp.write_all(&[5, 7, 0, 1, 0, 0, 0, 0, 0, 0]).await?;
            bail!("unsupported socks5 command {cmd}");
        }
    }
}

async fn handle_tcp_connect(
    mut tcp: TcpStream,
    target: TargetAddr,
    mux: Arc<StreamMux>,
    options: Socks5Options,
) -> Result<()> {
    if !options.allow_ipv6 && matches!(target, TargetAddr::Ipv6(_, _)) {
        let _ = tcp.write_all(&[5, 8, 0, 1, 0, 0, 0, 0, 0, 0]).await;
        return Ok(());
    }
    let mut mstream = match mux.open_stream(target).await {
        Ok(s) => s,
        Err(err) => {
            let _ = tcp.write_all(&[5, 4, 0, 1, 0, 0, 0, 0, 0, 0]).await;
            return Err(err);
        }
    };
    tcp.write_all(&[5, 0, 0, 1, 0, 0, 0, 0, 0, 0]).await?;

    let (mut tcp_rd, mut tcp_wr) = tcp.into_split();
    let mstream_id = mstream.id();

    let mux_wr = Arc::clone(&mux);
    let to_mux = async move {
        let mut buf = vec![0u8; 16 * 1024];
        loop {
            match tcp_rd.read(&mut buf).await {
                Ok(0) => break,
                Ok(n) => {
                    if let Err(err) = mux_write_slice(&mux_wr, mstream_id, &buf[..n]).await {
                        debug!(stream_id = mstream_id, error = %err, "mux write ended");
                        break;
                    }
                }
                Err(_) => break,
            }
        }
        mux_wr.finish_stream_id(mstream_id).await;
    };

    let from_mux = async move {
        while let Some(chunk) = mstream.read_chunk().await {
            if tcp_wr.write_all(&chunk).await.is_err() {
                mstream.reset().await;
                break;
            }
        }
        let _ = tcp_wr.shutdown().await;
    };

    tokio::join!(to_mux, from_mux);
    Ok(())
}

async fn mux_write_slice(mux: &Arc<StreamMux>, stream_id: u32, mut data: &[u8]) -> Result<()> {
    while !data.is_empty() {
        let n = data.len().min(crate::mux::MAX_STREAM_CHUNK);
        mux.write_stream_id(stream_id, data[..n].to_vec()).await?;
        data = &data[n..];
    }
    Ok(())
}

async fn handle_udp_associate(
    mut tcp: TcpStream,
    mux: Arc<StreamMux>,
    udp_flows: Arc<Mutex<HashMap<u32, (Arc<UdpSocket>, SocketAddr)>>>,
    next_flow_id: Arc<AtomicU32>,
    options: Socks5Options,
) -> Result<()> {
    let bind_ip = tcp
        .local_addr()
        .map(|a| a.ip())
        .unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST));
    let udp = Arc::new(UdpSocket::bind(SocketAddr::new(bind_ip, 0)).await?);
    let local = udp.local_addr()?;

    let mut reply = vec![5, 0, 0];
    match local.ip() {
        IpAddr::V4(v4) => {
            reply.push(1);
            reply.extend_from_slice(&v4.octets());
        }
        IpAddr::V6(v6) => {
            reply.push(4);
            reply.extend_from_slice(&v6.octets());
        }
    }
    reply.extend_from_slice(&local.port().to_be_bytes());
    tcp.write_all(&reply).await?;

    let flow_id = next_flow_id.fetch_add(1, Ordering::Relaxed);
    let udp_read = Arc::clone(&udp);
    let flows_clone = Arc::clone(&udp_flows);
    let mux_clone = Arc::clone(&mux);

    let mut pump = tokio::spawn(async move {
        let mut buf = vec![0u8; 4096];
        while let Ok((n, src)) = udp_read.recv_from(&mut buf).await {
            if let Ok((target, payload)) = decode_socks5_udp(&buf[..n]) {
                if !options.allow_quic && target.port() == 443 {
                    continue;
                }
                if !options.allow_ipv6 && matches!(target, TargetAddr::Ipv6(_, _)) {
                    continue;
                }
                flows_clone
                    .lock()
                    .await
                    .insert(flow_id, (Arc::clone(&udp_read), src));
                let _ = mux_clone.send_udp(flow_id, target, payload.to_vec()).await;
            }
        }
    });

    let mut drain = [0u8; 16];
    loop {
        tokio::select! {
            r = tcp.read(&mut drain) => {
                if matches!(r, Ok(0) | Err(_)) {
                    break;
                }
            }
            _ = &mut pump => break,
        }
    }
    pump.abort();
    udp_flows.lock().await.remove(&flow_id);
    let _ = mux.send_udp_close(flow_id).await;
    Ok(())
}

async fn read_socks5_addr(tcp: &mut TcpStream, atyp: u8) -> Result<TargetAddr> {
    match atyp {
        1 => {
            let mut b = [0u8; 6];
            tcp.read_exact(&mut b).await?;
            let ip = Ipv4Addr::new(b[0], b[1], b[2], b[3]);
            let port = u16::from_be_bytes([b[4], b[5]]);
            Ok(TargetAddr::Ipv4(ip, port))
        }
        4 => {
            let mut b = [0u8; 18];
            tcp.read_exact(&mut b).await?;
            let ip = Ipv6Addr::from(<[u8; 16]>::try_from(&b[..16]).unwrap());
            let port = u16::from_be_bytes([b[16], b[17]]);
            Ok(TargetAddr::Ipv6(ip, port))
        }
        3 => {
            let mut len = [0u8; 1];
            tcp.read_exact(&mut len).await?;
            let mut host = vec![0u8; len[0] as usize];
            tcp.read_exact(&mut host).await?;
            let mut port_b = [0u8; 2];
            tcp.read_exact(&mut port_b).await?;
            let port = u16::from_be_bytes(port_b);
            Ok(TargetAddr::Domain(String::from_utf8(host)?, port))
        }
        _ => bail!("unsupported socks5 atyp {atyp}"),
    }
}

fn decode_socks5_udp(raw: &[u8]) -> Result<(TargetAddr, &[u8])> {
    if raw.len() < 4 || raw[2] != 0 {
        bail!("invalid or fragmented socks5 udp packet");
    }
    let (target, consumed) = TargetAddr::decode(&raw[3..])?;
    Ok((target, &raw[3 + consumed..]))
}

fn encode_socks5_udp(target: &TargetAddr, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(16 + payload.len());
    out.extend_from_slice(&[0, 0, 0]);
    target.encode_into(&mut out);
    out.extend_from_slice(payload);
    out
}
