use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};

use rtcmux::carrier::udp::UdpCarrier;
use rtcmux::carrier::CarrierLeg;
use rtcmux::config::{FecConfig, Role};
use rtcmux::crypto::SessionCrypto;
use rtcmux::egress::run_server_egress;
use rtcmux::multipath::MultipathEngine;
use rtcmux::mux::StreamMux;
use rtcmux::socks5::run_socks5_server;
use rtcmux::wire::TargetAddr;

async fn reserve_udp_pair() -> (String, String) {
    let a = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let b = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    (
        a.local_addr().unwrap().to_string(),
        b.local_addr().unwrap().to_string(),
    )
}

#[tokio::test]
async fn multipath_fec_survives_loss_and_midstream_leg_kill() {
    let psk = [0x99u8; 32];
    let fec = FecConfig {
        enabled: true,
        data_shards: 10,
        parity_shards: 2,
        max_parity_shards: 4,
    };

    let (c1_addr, s1_addr) = reserve_udp_pair().await;
    let (c2_addr, s2_addr) = reserve_udp_pair().await;

    let cli_leg1 = Arc::new(UdpCarrier::bind("leg1".into(), &c1_addr, &s1_addr, 20_000_000).await.unwrap());
    let srv_leg1 = Arc::new(UdpCarrier::bind("leg1".into(), &s1_addr, &c1_addr, 20_000_000).await.unwrap());
    let cli_leg2 = Arc::new(UdpCarrier::bind("leg2".into(), &c2_addr, &s2_addr, 20_000_000).await.unwrap());
    let srv_leg2 = Arc::new(UdpCarrier::bind("leg2".into(), &s2_addr, &c2_addr, 20_000_000).await.unwrap());

    cli_leg1.set_drop_ppm(50_000);
    srv_leg1.set_drop_ppm(50_000);
    cli_leg2.set_drop_ppm(50_000);
    srv_leg2.set_drop_ppm(50_000);

    let (srv_eng, srv_frames) = MultipathEngine::start(
        Arc::new(SessionCrypto::new(&psk, Role::Server)),
        vec![srv_leg1.clone() as Arc<dyn CarrierLeg>, srv_leg2.clone() as Arc<dyn CarrierLeg>],
        fec,
    );
    let (cli_eng, cli_frames) = MultipathEngine::start(
        Arc::new(SessionCrypto::new(&psk, Role::Client)),
        vec![cli_leg1.clone() as Arc<dyn CarrierLeg>, cli_leg2.clone() as Arc<dyn CarrierLeg>],
        fec,
    );

    let (srv_mux, srv_streams, srv_udp) = StreamMux::start(Arc::clone(&srv_eng), srv_frames, 2);
    let (cli_mux, _cli_streams, cli_udp) = StreamMux::start(Arc::clone(&cli_eng), cli_frames, 1);

    tokio::spawn(run_server_egress(Arc::clone(&srv_mux), srv_streams, srv_udp, true));

    let echo_ln = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let echo_addr = echo_ln.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut s, _)) = echo_ln.accept().await {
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

    let probe_ln = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let socks_addr = probe_ln.local_addr().unwrap().to_string();
    drop(probe_ln);
    let socks_addr_clone = socks_addr.clone();
    tokio::spawn(async move {
        let _ = run_socks5_server(&socks_addr_clone, Arc::clone(&cli_mux), cli_udp).await;
    });
    tokio::time::sleep(Duration::from_millis(80)).await;

    let mut sock = TcpStream::connect(&socks_addr).await.unwrap();
    sock.write_all(&[5, 1, 0]).await.unwrap();
    let mut greet = [0u8; 2];
    sock.read_exact(&mut greet).await.unwrap();
    assert_eq!(greet, [5, 0]);

    let mut req = vec![5, 1, 0, 1, 127, 0, 0, 1];
    req.extend_from_slice(&echo_addr.port().to_be_bytes());
    sock.write_all(&req).await.unwrap();
    let mut rep = [0u8; 10];
    sock.read_exact(&mut rep).await.unwrap();
    assert_eq!(rep[1], 0, "SOCKS5 CONNECT failed");

    let total_len = 256 * 1024usize;
    let payload: Vec<u8> = (0..total_len).map(|i| ((i * 31 + 7) & 0xff) as u8).collect();
    let half = total_len / 2;

    let (mut rd, mut wr) = sock.into_split();
    let payload_send = payload.clone();
    let cli_leg1_kill = Arc::clone(&cli_leg1);
    let srv_leg1_kill = Arc::clone(&srv_leg1);
    let writer = tokio::spawn(async move {
        wr.write_all(&payload_send[..half]).await.unwrap();

        cli_leg1_kill.set_killed(true);
        srv_leg1_kill.set_killed(true);
        wr.write_all(&payload_send[half..]).await.unwrap();
        wr.shutdown().await.unwrap();
    });

    let mut received = vec![0u8; total_len];
    tokio::time::timeout(Duration::from_secs(15), rd.read_exact(&mut received))
        .await
        .expect("multipath transfer timed out")
        .unwrap();
    writer.await.unwrap();

    assert_eq!(received, payload, "payload corrupted across multipath+FEC failover");

    let cli_stats = cli_eng.stats();
    let srv_stats = srv_eng.stats();
    assert!(
        cli_stats.legs[0].tx_bytes > 0 && cli_stats.legs[1].tx_bytes > 0,
        "expected traffic striped across both legs: {:?}",
        cli_stats.legs
    );
    assert!(
        cli_stats.fec_recovered + srv_stats.fec_recovered > 0,
        "expected FEC to recover dropped shards under 5% loss"
    );

    let udp_echo = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let udp_echo_port = udp_echo.local_addr().unwrap().port();
    tokio::spawn(async move {
        let mut b = [0u8; 512];
        if let Ok((n, src)) = udp_echo.recv_from(&mut b).await {
            let _ = udp_echo.send_to(&b[..n], src).await;
        }
    });

    let mut udp_ctrl = TcpStream::connect(&socks_addr).await.unwrap();
    udp_ctrl.write_all(&[5, 1, 0]).await.unwrap();
    let mut g2 = [0u8; 2];
    udp_ctrl.read_exact(&mut g2).await.unwrap();
    assert_eq!(g2, [5, 0]);

    udp_ctrl
        .write_all(&[5, 3, 0, 1, 0, 0, 0, 0, 0, 0])
        .await
        .unwrap();
    let mut urep = [0u8; 10];
    udp_ctrl.read_exact(&mut urep).await.unwrap();
    assert_eq!(urep[1], 0, "SOCKS5 UDP ASSOCIATE failed");
    let relay_port = u16::from_be_bytes([urep[8], urep[9]]);

    let cli_udp_sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let mut dgram = vec![0, 0, 0];
    TargetAddr::Ipv4(std::net::Ipv4Addr::LOCALHOST, udp_echo_port).encode_into(&mut dgram);
    dgram.extend_from_slice(b"hello-multipath-udp");

    let mut rbuf = [0u8; 512];
    let mut got_udp = None;
    for _ in 0..3 {
        cli_udp_sock
            .send_to(&dgram, ("127.0.0.1", relay_port))
            .await
            .unwrap();
        if let Ok(Ok((n, _))) =
            tokio::time::timeout(Duration::from_millis(500), cli_udp_sock.recv_from(&mut rbuf)).await
        {
            got_udp = Some(rbuf[..n].to_vec());
            break;
        }
    }
    let udp_resp = got_udp.expect("expected UDP echo response via SOCKS5 UDP ASSOCIATE");
    assert!(
        udp_resp.ends_with(b"hello-multipath-udp"),
        "unexpected udp reply: {:?}",
        udp_resp
    );

    cli_eng.close().await;
    srv_eng.close().await;
}
