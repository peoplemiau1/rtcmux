#[cfg(target_os = "ios")]
use anyhow::anyhow;
use anyhow::{bail, Context, Result};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
#[cfg(target_os = "ios")]
use std::sync::Arc;
use std::sync::{OnceLock, RwLock};
use std::time::{Duration, Instant};
use tokio::net::TcpStream;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::Request;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};
use tracing::debug;
#[cfg(target_os = "ios")]
use tracing::warn;

const DNS_CACHE_TTL: Duration = Duration::from_secs(180);
const DNS_QUERY_TIMEOUT: Duration = Duration::from_millis(2500);

const DNS_SERVERS_V4: &[&str] = &[
    "77.88.8.8:53", // Yandex DNS (accessible inside RU networks)
    "1.1.1.1:53",   // Cloudflare
    "8.8.8.8:53",   // Google
    "77.88.8.1:53", // Yandex secondary
];

const DNS_SERVERS_V6: &[&str] = &[
    "[2a02:6b8::feed:0ff]:53", // Yandex IPv6
    "[2606:4700:4700::1111]:53",
    "[2606:4700:4700::64]:53", // Cloudflare DNS64 for IPv6-only NAT64 LTE
    "[2001:4860:4860::8888]:53",
];

#[derive(Debug, Clone)]
pub struct PhysicalInterface {
    pub name: String,
    pub index: u32,
    pub has_v4: bool,
    pub has_v6: bool,
}

#[derive(Debug, Clone, Default)]
struct HintInterface {
    name: String,
    index: u32,
}

struct CachedDns {
    ips: Vec<IpAddr>,
    fetched_at: Instant,
    force_refresh: bool,
}

static HINT_IF: OnceLock<RwLock<HintInterface>> = OnceLock::new();
static DNS_CACHE: OnceLock<RwLock<HashMap<String, CachedDns>>> = OnceLock::new();

fn hint_lock() -> &'static RwLock<HintInterface> {
    HINT_IF.get_or_init(|| RwLock::new(HintInterface::default()))
}

fn dns_cache_lock() -> &'static RwLock<HashMap<String, CachedDns>> {
    DNS_CACHE.get_or_init(|| RwLock::new(HashMap::new()))
}

/// Called from Swift's NWPathMonitor(prohibitedInterfaceTypes: [.other, .loopback])
/// whenever the active physical interface (en0 / pdp_ip0 / etc.) changes.
pub fn set_hint_interface(name: &str, index: u32) {
    let trimmed = name.trim();
    if !trimmed.is_empty() && !is_physical_ifname(trimmed) {
        return;
    }
    let changed = if let Ok(mut guard) = hint_lock().write() {
        let diff = guard.name != trimmed || guard.index != index;
        guard.name = trimmed.to_string();
        guard.index = index;
        diff
    } else {
        false
    };

    if changed {
        // Keep cached IPs as stale fallback, but mark entries for refresh on next lookup.
        if let Ok(mut cache) = dns_cache_lock().write() {
            for entry in cache.values_mut() {
                entry.force_refresh = true;
            }
        }
    }
}

/// Returns true only for physical iOS interfaces (Wi-Fi/Ethernet `en*`, Cellular `pdp_ip*`)
/// and explicitly rejects VPN tunnels (`utun*`, `ipsec*`, `ppp*`) and virtual interfaces.
pub fn is_physical_ifname(name: &str) -> bool {
    if name.starts_with("utun")
        || name.starts_with("ipsec")
        || name.starts_with("ppp")
        || name.starts_with("lo")
        || name.starts_with("awdl")
        || name.starts_with("llw")
        || name.starts_with("anpi")
        || name.starts_with("ap")
        || name.starts_with("bridge")
        || name.starts_with("gif")
        || name.starts_with("stf")
    {
        return false;
    }
    name.starts_with("en") || name.starts_with("pdp_ip")
}

/// Reject loopback, unspecified, and common VPN fake-IP ranges (e.g. 198.18.0.0/15
/// used by Proxy Quick / Shadowrocket / V2Box / Clash / Sing-box).
pub fn is_vpn_fake_or_local_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            v4.is_loopback()
                || v4.is_unspecified()
                || v4.is_link_local()
                || (o[0] == 198 && (o[1] == 18 || o[1] == 19)) // 198.18.0.0/15 Fake-IP
        }
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return is_vpn_fake_or_local_ip(IpAddr::V4(mapped));
            }
            let seg0 = v6.segments()[0];
            v6.is_loopback()
                || v6.is_unspecified()
                || (seg0 & 0xffc0) == 0xfe80 // link-local fe80::/10
                || (seg0 & 0xfe00) == 0xfc00 // ULA fc00::/7 (often VPN fake IPv6)
        }
    }
}

#[cfg(target_os = "ios")]
pub fn resolve_physical_interface() -> Option<PhysicalInterface> {
    let hint = hint_lock().read().ok().map(|g| g.clone()).unwrap_or_default();
    let scanned = scan_ios_physical_interfaces();

    if !hint.name.is_empty() {
        if let Some(found) = scanned.iter().find(|i| i.name == hint.name) {
            return Some(found.clone());
        }
        let idx = if hint.index > 0 {
            hint.index
        } else {
            if_nametoindex_ios(&hint.name)
        };
        if idx > 0 {
            return Some(PhysicalInterface {
                name: hint.name,
                index: idx,
                has_v4: true,
                has_v6: true,
            });
        }
    }

    if hint.index > 0 {
        if let Some(found) = scanned.iter().find(|i| i.index == hint.index) {
            return Some(found.clone());
        }
    }

    // Prefer Wi-Fi/Ethernet (`en*`) with IPv4, then `en*`, then Cellular (`pdp_ip*`).
    scanned
        .iter()
        .find(|i| i.name.starts_with("en") && i.has_v4)
        .or_else(|| scanned.iter().find(|i| i.name.starts_with("en")))
        .or_else(|| scanned.iter().find(|i| i.name.starts_with("pdp_ip") && i.has_v4))
        .or_else(|| scanned.first())
        .cloned()
}

#[cfg(not(target_os = "ios"))]
pub fn resolve_physical_interface() -> Option<PhysicalInterface> {
    None
}

#[cfg(target_os = "ios")]
fn if_nametoindex_ios(name: &str) -> u32 {
    let Ok(cstr) = std::ffi::CString::new(name) else {
        return 0;
    };
    unsafe { libc::if_nametoindex(cstr.as_ptr()) }
}

#[cfg(target_os = "ios")]
fn scan_ios_physical_interfaces() -> Vec<PhysicalInterface> {
    use std::ffi::CStr;

    let mut list_ptr: *mut libc::ifaddrs = std::ptr::null_mut();
    if unsafe { libc::getifaddrs(&mut list_ptr) } != 0 || list_ptr.is_null() {
        return Vec::new();
    }

    let mut by_name: HashMap<String, (bool, bool)> = HashMap::new();
    let mut cur = list_ptr;
    while !cur.is_null() {
        let ifa = unsafe { &*cur };
        cur = ifa.ifa_next;

        if ifa.ifa_name.is_null() || ifa.ifa_addr.is_null() {
            continue;
        }
        let flags = ifa.ifa_flags as libc::c_int;
        if (flags & libc::IFF_UP) == 0 || (flags & libc::IFF_RUNNING) == 0 {
            continue;
        }
        let Ok(name) = unsafe { CStr::from_ptr(ifa.ifa_name) }.to_str() else {
            continue;
        };
        if !is_physical_ifname(name) {
            continue;
        }

        let family = unsafe { (*ifa.ifa_addr).sa_family } as libc::c_int;
        if family == libc::AF_INET {
            let sin = unsafe { &*(ifa.ifa_addr as *const libc::sockaddr_in) };
            let ip = Ipv4Addr::from(sin.sin_addr.s_addr.to_ne_bytes());
            if !ip.is_loopback() && !ip.is_unspecified() && !ip.is_link_local() {
                let entry = by_name.entry(name.to_string()).or_insert((false, false));
                entry.0 = true;
            }
        } else if family == libc::AF_INET6 {
            let sin6 = unsafe { &*(ifa.ifa_addr as *const libc::sockaddr_in6) };
            let ip = Ipv6Addr::from(sin6.sin6_addr.s6_addr);
            let seg0 = ip.segments()[0];
            let is_link_local = (seg0 & 0xffc0) == 0xfe80;
            if !ip.is_loopback() && !ip.is_unspecified() && !is_link_local {
                let entry = by_name.entry(name.to_string()).or_insert((false, false));
                entry.1 = true;
            }
        }
    }
    unsafe { libc::freeifaddrs(list_ptr) };

    let mut out = Vec::with_capacity(by_name.len());
    for (name, (has_v4, has_v6)) in by_name {
        if !has_v4 && !has_v6 {
            continue;
        }
        let idx = if_nametoindex_ios(&name);
        if idx > 0 {
            out.push(PhysicalInterface {
                name,
                index: idx,
                has_v4,
                has_v6,
            });
        }
    }
    out.sort_by(|a, b| a.name.cmp(&b.name));
    out
}

#[cfg(target_os = "ios")]
fn bind_fd_to_interface(fd: std::os::unix::io::RawFd, is_v6: bool, ifindex: u32) -> std::io::Result<()> {
    if ifindex == 0 {
        return Ok(());
    }
    let idx: libc::c_uint = ifindex;
    let (level, opt) = if is_v6 {
        (libc::IPPROTO_IPV6, libc::IPV6_BOUND_IF)
    } else {
        (libc::IPPROTO_IP, libc::IP_BOUND_IF)
    };
    let rc = unsafe {
        libc::setsockopt(
            fd,
            level,
            opt,
            (&idx as *const libc::c_uint).cast::<libc::c_void>(),
            std::mem::size_of::<libc::c_uint>() as libc::socklen_t,
        )
    };
    if rc != 0 {
        Err(std::io::Error::last_os_error())
    } else {
        Ok(())
    }
}

/// Builds a reqwest::Client that bypasses iOS VPN (`utun*`) via `IP_BOUND_IF`,
/// disables system HTTP proxy auto-detection, and resolves DNS over the bound physical interface.
#[allow(unused_mut)]
pub fn build_http_client(user_agent: &str) -> Result<reqwest::Client> {
    let mut builder = reqwest::Client::builder()
        .user_agent(user_agent)
        .timeout(Duration::from_secs(15))
        .tcp_nodelay(true);

    #[cfg(target_os = "ios")]
    {
        builder = builder
            .no_proxy()
            .dns_resolver(Arc::new(IosBypassDnsResolver));
        if let Some(phys) = resolve_physical_interface() {
            builder = builder.interface(&phys.name);
        }
    }

    builder.build().context("build HTTP client")
}

/// Connects a WebSocket bypassing iOS VPN (`utun*`) by binding the underlying TCP socket
/// to the active physical interface (`en*` / `pdp_ip*`) with `IP_BOUND_IF` / `IPV6_BOUND_IF`,
/// resolving DNS over the bound physical interface, and setting `TCP_NODELAY`.
pub async fn connect_ws<R>(
    request: R,
) -> Result<(
    WebSocketStream<MaybeTlsStream<TcpStream>>,
    tokio_tungstenite::tungstenite::handshake::client::Response,
)>
where
    R: IntoClientRequest + Unpin,
{
    let req: Request<()> = request.into_client_request()?;

    #[cfg(target_os = "ios")]
    {
        let uri = req.uri();
        let host = uri
            .host()
            .ok_or_else(|| anyhow!("websocket URI missing host"))?
            .trim_matches(|c| c == '[' || c == ']')
            .to_string();
        let default_port = if uri.scheme_str() == Some("ws") {
            80
        } else {
            443
        };
        let port = uri.port_u16().unwrap_or(default_port);

        let tcp = connect_tcp_bypass(&host, port).await?;
        let (ws, resp) = tokio_tungstenite::client_async_tls(req, tcp)
            .await
            .context("websocket tls handshake")?;
        return Ok((ws, resp));
    }

    #[cfg(not(target_os = "ios"))]
    {
        let (ws, resp) = tokio_tungstenite::connect_async_with_config(req, None, true)
            .await
            .context("websocket connect")?;
        Ok((ws, resp))
    }
}

/// Pre-resolves and caches a hostname on startup (useful before VPN activates).
#[cfg(target_os = "ios")]
pub async fn prewarm_host(host: &str) {
    let _ = resolve_host_bypass(host).await;
}

#[cfg(target_os = "ios")]
async fn connect_tcp_bypass(host: &str, port: u16) -> Result<TcpStream> {
    use std::os::unix::io::AsRawFd;

    let phys = resolve_physical_interface();
    let ips = resolve_host_bypass(host).await?;
    let ordered = order_ips_for_interface(&ips, phys.as_ref());
    let ifindex = phys.as_ref().map(|p| p.index).unwrap_or(0);

    let mut last_err: Option<anyhow::Error> = None;
    for ip in ordered {
        let addr = SocketAddr::new(ip, port);
        let sock = match ip {
            IpAddr::V4(_) => tokio::net::TcpSocket::new_v4(),
            IpAddr::V6(_) => tokio::net::TcpSocket::new_v6(),
        };
        let sock = match sock {
            Ok(s) => s,
            Err(e) => {
                last_err = Some(e.into());
                continue;
            }
        };
        let _ = sock.set_nodelay(true);
        if ifindex > 0 {
            if let Err(e) = bind_fd_to_interface(sock.as_raw_fd(), ip.is_ipv6(), ifindex) {
                warn!(host, ifindex, err = %e, "IP_BOUND_IF failed on tcp socket");
            }
        }
        match tokio::time::timeout(Duration::from_secs(6), sock.connect(addr)).await {
            Ok(Ok(stream)) => {
                let _ = stream.set_nodelay(true);
                return Ok(stream);
            }
            Ok(Err(e)) => {
                last_err = Some(anyhow!("connect {addr}: {e}"));
            }
            Err(_) => {
                last_err = Some(anyhow!("connect {addr} timeout"));
            }
        }
    }

    Err(last_err.unwrap_or_else(|| anyhow!("no reachable addresses for {host}:{port}")))
}

#[cfg(target_os = "ios")]
struct IosBypassDnsResolver;

#[cfg(target_os = "ios")]
impl reqwest::dns::Resolve for IosBypassDnsResolver {
    fn resolve(&self, name: reqwest::dns::Name) -> reqwest::dns::Resolving {
        let host = name.as_str().to_string();
        Box::pin(async move {
            let ips = resolve_host_bypass(&host)
                .await
                .map_err(|e| -> Box<dyn std::error::Error + Send + Sync> { e.into() })?;
            let phys = resolve_physical_interface();
            let ordered = order_ips_for_interface(&ips, phys.as_ref());
            let addrs: Vec<SocketAddr> = ordered
                .into_iter()
                .map(|ip| SocketAddr::new(ip, 0))
                .collect();
            let iter: reqwest::dns::Addrs = Box::new(addrs.into_iter());
            Ok(iter)
        })
    }
}

#[cfg(target_os = "ios")]
fn order_ips_for_interface(ips: &[IpAddr], phys: Option<&PhysicalInterface>) -> Vec<IpAddr> {
    let Some(p) = phys else {
        return ips.to_vec();
    };
    let v4: Vec<IpAddr> = ips.iter().copied().filter(|ip| ip.is_ipv4()).collect();
    let v6: Vec<IpAddr> = ips.iter().copied().filter(|ip| ip.is_ipv6()).collect();
    if p.has_v4 && !p.has_v6 {
        if !v4.is_empty() {
            return v4;
        }
    } else if p.has_v6 && !p.has_v4 {
        if !v6.is_empty() {
            return v6;
        }
    } else {
        let mut out = Vec::with_capacity(ips.len());
        out.extend(v4);
        out.extend(v6);
        return out;
    }
    ips.to_vec()
}

pub async fn resolve_host_bypass(host: &str) -> Result<Vec<IpAddr>> {
    let clean = host.trim().trim_matches(|c| c == '[' || c == ']');
    if let Ok(ip) = clean.parse::<IpAddr>() {
        return Ok(vec![ip]);
    }
    let key = clean.to_ascii_lowercase();

    // 1. Fresh cache hit.
    let stale_backup = if let Ok(cache) = dns_cache_lock().read() {
        if let Some(entry) = cache.get(&key) {
            if !entry.force_refresh && entry.fetched_at.elapsed() <= DNS_CACHE_TTL {
                return Ok(entry.ips.clone());
            }
            Some(entry.ips.clone())
        } else {
            None
        }
    } else {
        None
    };

    // 2. Bound direct UDP DNS query over physical interface (bypasses VPN fake-IP DNS).
    let phys = resolve_physical_interface();
    if let Ok(ips) = query_bound_dns(&key, phys.as_ref()).await {
        if !ips.is_empty() {
            store_dns_cache(&key, &ips);
            return Ok(ips);
        }
    }

    // 3. Stale cache fallback (critical if mobile carrier blocks external UDP/53 after VPN starts).
    if let Some(cached) = stale_backup {
        if !cached.is_empty() {
            debug!(host = %key, "using cached DNS entries after bound DNS failure");
            return Ok(cached);
        }
    }

    // 4. Last-resort system lookup, strictly filtering out VPN fake-IP ranges (198.18.0.0/15 etc.).
    let sys_addrs = tokio::time::timeout(
        Duration::from_secs(4),
        tokio::net::lookup_host((clean, 443)),
    )
    .await
    .context("system DNS timeout")?
    .context("system DNS lookup")?;

    let mut filtered = Vec::new();
    for sa in sys_addrs {
        let ip = sa.ip();
        if !is_vpn_fake_or_local_ip(ip) && !filtered.contains(&ip) {
            filtered.push(ip);
        }
    }
    if filtered.is_empty() {
        bail!("DNS resolution for '{clean}' returned only VPN fake/local IPs or empty");
    }
    store_dns_cache(&key, &filtered);
    Ok(filtered)
}

fn store_dns_cache(host_key: &str, ips: &[IpAddr]) {
    if let Ok(mut cache) = dns_cache_lock().write() {
        cache.insert(
            host_key.to_string(),
            CachedDns {
                ips: ips.to_vec(),
                fetched_at: Instant::now(),
                force_refresh: false,
            },
        );
    }
}

async fn query_bound_dns(host: &str, phys: Option<&PhysicalInterface>) -> Result<Vec<IpAddr>> {
    let ifindex = phys.map(|p| p.index).unwrap_or(0);
    let want_v4 = phys.map(|p| p.has_v4).unwrap_or(true);
    let want_v6 = phys.map(|p| p.has_v6).unwrap_or(false);

    let mut tasks: Vec<tokio::task::JoinHandle<Option<Vec<IpAddr>>>> = Vec::new();

    if want_v4 {
        for &srv_str in DNS_SERVERS_V4 {
            if let Ok(srv) = srv_str.parse::<SocketAddr>() {
                let h = host.to_string();
                tasks.push(tokio::spawn(async move {
                    udp_dns_query(srv, &h, 1, ifindex).await.ok()
                }));
            }
        }
    }
    if want_v6 {
        for &srv_str in DNS_SERVERS_V6 {
            if let Ok(srv) = srv_str.parse::<SocketAddr>() {
                let h = host.to_string();
                tasks.push(tokio::spawn(async move {
                    udp_dns_query(srv, &h, 28, ifindex).await.ok()
                }));
            }
        }
    }

    if tasks.is_empty() {
        bail!("no DNS servers available for interface");
    }

    let (tx, mut rx) = tokio::sync::mpsc::channel::<Vec<IpAddr>>(tasks.len());
    for handle in tasks {
        let tx = tx.clone();
        tokio::spawn(async move {
            if let Ok(Some(ips)) = handle.await {
                if !ips.is_empty() {
                    let _ = tx.send(ips).await;
                }
            }
        });
    }
    drop(tx);

    let mut out = Vec::new();
    match tokio::time::timeout(DNS_QUERY_TIMEOUT, rx.recv()).await {
        Ok(Some(first)) => {
            for ip in first {
                if !out.contains(&ip) {
                    out.push(ip);
                }
            }
            // Brief 60ms grace to collect a second address family if racing dual-stack.
            if want_v4 && want_v6 {
                if let Ok(Some(second)) =
                    tokio::time::timeout(Duration::from_millis(60), rx.recv()).await
                {
                    for ip in second {
                        if !out.contains(&ip) {
                            out.push(ip);
                        }
                    }
                }
            }
        }
        _ => {}
    }

    if out.is_empty() {
        bail!("bound UDP DNS queries failed for {host}");
    }
    Ok(out)
}

async fn udp_dns_query(
    server: SocketAddr,
    host: &str,
    qtype: u16,
    ifindex: u32,
) -> Result<Vec<IpAddr>> {
    let txid: u16 = rand::random();
    let packet = encode_dns_query(txid, host, qtype)?;

    let std_sock = if server.is_ipv6() {
        std::net::UdpSocket::bind((Ipv6Addr::UNSPECIFIED, 0))?
    } else {
        std::net::UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))?
    };
    std_sock.set_nonblocking(true)?;

    #[cfg(target_os = "ios")]
    {
        use std::os::unix::io::AsRawFd;
        if ifindex > 0 {
            bind_fd_to_interface(std_sock.as_raw_fd(), server.is_ipv6(), ifindex)?;
        }
    }
    #[cfg(not(target_os = "ios"))]
    let _ = ifindex;

    let sock = tokio::net::UdpSocket::from_std(std_sock)?;
    sock.send_to(&packet, server).await?;

    let mut buf = [0u8; 1500];
    let (n, _) = tokio::time::timeout(DNS_QUERY_TIMEOUT, sock.recv_from(&mut buf))
        .await
        .context("udp dns recv timeout")??;

    let ips = decode_dns_response(txid, &buf[..n])?;
    let clean: Vec<IpAddr> = ips
        .into_iter()
        .filter(|ip| !is_vpn_fake_or_local_ip(*ip))
        .collect();
    if clean.is_empty() {
        bail!("empty DNS answer");
    }
    Ok(clean)
}

/// Encodes a standard RFC 1035 DNS query (RD=1, IN class, QTYPE=A(1) or AAAA(28)).
pub fn encode_dns_query(txid: u16, host: &str, qtype: u16) -> Result<Vec<u8>> {
    let trimmed = host.trim().trim_end_matches('.');
    if trimmed.is_empty() || trimmed.len() > 253 {
        bail!("invalid DNS hostname");
    }
    let mut out = Vec::with_capacity(64);
    out.extend_from_slice(&txid.to_be_bytes());
    out.extend_from_slice(&0x0100u16.to_be_bytes()); // standard query, RD=1
    out.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT=1
    out.extend_from_slice(&0u16.to_be_bytes()); // ANCOUNT=0
    out.extend_from_slice(&0u16.to_be_bytes()); // NSCOUNT=0
    out.extend_from_slice(&0u16.to_be_bytes()); // ARCOUNT=0

    for label in trimmed.split('.') {
        let bytes = label.as_bytes();
        if bytes.is_empty() || bytes.len() > 63 {
            bail!("invalid DNS label in '{host}'");
        }
        out.push(bytes.len() as u8);
        out.extend_from_slice(bytes);
    }
    out.push(0); // root label
    out.extend_from_slice(&qtype.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes()); // QCLASS=IN
    Ok(out)
}

/// Decodes A (type 1) and AAAA (type 28) answers from an RFC 1035 DNS response,
/// skipping CNAMEs and handling compressed name pointers safely.
pub fn decode_dns_response(expected_txid: u16, msg: &[u8]) -> Result<Vec<IpAddr>> {
    if msg.len() < 12 {
        bail!("DNS response too short");
    }
    let txid = u16::from_be_bytes([msg[0], msg[1]]);
    if txid != expected_txid {
        bail!("DNS txid mismatch");
    }
    let flags = u16::from_be_bytes([msg[2], msg[3]]);
    let rcode = flags & 0x000f;
    if rcode != 0 {
        bail!("DNS error rcode={rcode}");
    }
    let qdcount = u16::from_be_bytes([msg[4], msg[5]]) as usize;
    let ancount = u16::from_be_bytes([msg[6], msg[7]]) as usize;

    let mut pos = 12usize;
    for _ in 0..qdcount {
        pos = skip_dns_name(msg, pos)?;
        if pos + 4 > msg.len() {
            bail!("truncated DNS question");
        }
        pos += 4; // QTYPE + QCLASS
    }

    let mut ips = Vec::new();
    for _ in 0..ancount {
        if pos >= msg.len() {
            break;
        }
        pos = skip_dns_name(msg, pos)?;
        if pos + 10 > msg.len() {
            bail!("truncated DNS answer header");
        }
        let rtype = u16::from_be_bytes([msg[pos], msg[pos + 1]]);
        let rclass = u16::from_be_bytes([msg[pos + 2], msg[pos + 3]]);
        let rdlen = u16::from_be_bytes([msg[pos + 8], msg[pos + 9]]) as usize;
        pos += 10;
        if pos + rdlen > msg.len() {
            bail!("truncated DNS rdata");
        }
        if rclass == 1 {
            if rtype == 1 && rdlen == 4 {
                let ip = IpAddr::V4(Ipv4Addr::new(
                    msg[pos],
                    msg[pos + 1],
                    msg[pos + 2],
                    msg[pos + 3],
                ));
                if !ips.contains(&ip) {
                    ips.push(ip);
                }
            } else if rtype == 28 && rdlen == 16 {
                let octets: [u8; 16] = msg[pos..pos + 16].try_into().unwrap();
                let ip = IpAddr::V6(Ipv6Addr::from(octets));
                if !ips.contains(&ip) {
                    ips.push(ip);
                }
            }
        }
        pos += rdlen;
    }

    Ok(ips)
}

fn skip_dns_name(msg: &[u8], mut pos: usize) -> Result<usize> {
    let mut steps = 0usize;
    loop {
        if pos >= msg.len() || steps > 128 {
            bail!("malformed DNS name");
        }
        steps += 1;
        let len = msg[pos];
        if len == 0 {
            return Ok(pos + 1);
        }
        if (len & 0xc0) == 0xc0 {
            if pos + 2 > msg.len() {
                bail!("truncated DNS compression pointer");
            }
            return Ok(pos + 2);
        }
        if (len & 0xc0) != 0 {
            bail!("unsupported DNS label flags");
        }
        pos += 1 + (len as usize);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn physical_interface_filter_blocks_vpn_and_virtual() {
        assert!(is_physical_ifname("en0"));
        assert!(is_physical_ifname("en1"));
        assert!(is_physical_ifname("pdp_ip0"));
        assert!(is_physical_ifname("pdp_ip1"));

        assert!(!is_physical_ifname("utun0"));
        assert!(!is_physical_ifname("utun4"));
        assert!(!is_physical_ifname("ipsec0"));
        assert!(!is_physical_ifname("lo0"));
        assert!(!is_physical_ifname("awdl0"));
        assert!(!is_physical_ifname("llw0"));
    }

    #[test]
    fn fake_ip_filter_rejects_vpn_benchmark_range() {
        assert!(is_vpn_fake_or_local_ip("198.18.0.1".parse().unwrap()));
        assert!(is_vpn_fake_or_local_ip("198.19.255.254".parse().unwrap()));
        assert!(is_vpn_fake_or_local_ip("127.0.0.1".parse().unwrap()));
        assert!(is_vpn_fake_or_local_ip("fc00::1".parse().unwrap()));

        assert!(!is_vpn_fake_or_local_ip("46.17.204.10".parse().unwrap()));
        assert!(!is_vpn_fake_or_local_ip("77.88.8.8".parse().unwrap()));
        assert!(!is_vpn_fake_or_local_ip("2a02:6b8::feed:0ff".parse().unwrap()));
    }

    #[test]
    fn dns_query_encode_and_response_decode_with_cname() {
        let q = encode_dns_query(0x1234, "demo.ktalk.ru", 1).unwrap();
        assert_eq!(&q[0..2], &[0x12, 0x34]);

        // Synthetic response with 1 question + 1 CNAME + 1 A record + 1 AAAA record
        let mut resp = Vec::new();
        resp.extend_from_slice(&0x1234u16.to_be_bytes());
        resp.extend_from_slice(&0x8180u16.to_be_bytes()); // response, no error
        resp.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT=1
        resp.extend_from_slice(&3u16.to_be_bytes()); // ANCOUNT=3
        resp.extend_from_slice(&0u16.to_be_bytes());
        resp.extend_from_slice(&0u16.to_be_bytes());
        // Question: demo.ktalk.ru A IN
        resp.extend_from_slice(&q[12..]);

        // Answer 1: pointer to 12, CNAME (5), IN (1), TTL 60, RDLEN 2 (ptr)
        resp.extend_from_slice(&[0xc0, 0x0c, 0, 5, 0, 1, 0, 0, 0, 60, 0, 2, 0xc0, 0x0c]);
        // Answer 2: pointer to 12, A (1), IN (1), TTL 60, RDLEN 4, 46.17.204.55
        resp.extend_from_slice(&[0xc0, 0x0c, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 46, 17, 204, 55]);
        // Answer 3: pointer to 12, AAAA (28), IN (1), TTL 60, RDLEN 16
        resp.extend_from_slice(&[0xc0, 0x0c, 0, 28, 0, 1, 0, 0, 0, 60, 0, 16]);
        resp.extend_from_slice(&"2a02:6b8::1".parse::<Ipv6Addr>().unwrap().octets());

        let ips = decode_dns_response(0x1234, &resp).unwrap();
        assert_eq!(
            ips,
            vec![
                IpAddr::V4(Ipv4Addr::new(46, 17, 204, 55)),
                IpAddr::V6("2a02:6b8::1".parse().unwrap()),
            ]
        );
    }
}
