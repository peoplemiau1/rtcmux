use anyhow::{Context, Result};
use async_trait::async_trait;
use rand::Rng;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Arc;
use tokio::net::UdpSocket;

use super::{CarrierLeg, LegHealth};

pub struct UdpCarrier {
    name: String,
    max_bitrate_bps: u64,
    sock: Arc<UdpSocket>,
    peer: SocketAddr,

    drop_ppm: Arc<AtomicU32>,
    killed: Arc<AtomicBool>,
}

impl UdpCarrier {
    pub async fn bind(name: String, bind_addr: &str, peer_addr: &str, max_bitrate_bps: u64) -> Result<Self> {
        let sock = UdpSocket::bind(bind_addr)
            .await
            .with_context(|| format!("udp carrier bind {bind_addr}"))?;
        let peer: SocketAddr = peer_addr
            .parse()
            .with_context(|| format!("parse udp peer {peer_addr}"))?;
        Ok(Self {
            name,
            max_bitrate_bps,
            sock: Arc::new(sock),
            peer,
            drop_ppm: Arc::new(AtomicU32::new(0)),
            killed: Arc::new(AtomicBool::new(false)),
        })
    }

    pub fn local_addr(&self) -> Result<SocketAddr> {
        Ok(self.sock.local_addr()?)
    }

    pub fn set_drop_ppm(&self, ppm: u32) {
        self.drop_ppm.store(ppm, Ordering::Relaxed);
    }

    pub fn set_killed(&self, killed: bool) {
        self.killed.store(killed, Ordering::Relaxed);
    }
}

#[async_trait]
impl CarrierLeg for UdpCarrier {
    fn name(&self) -> &str {
        &self.name
    }

    fn max_bitrate_bps(&self) -> u64 {
        self.max_bitrate_bps
    }

    fn health(&self) -> LegHealth {
        if self.killed.load(Ordering::Relaxed) {
            LegHealth::Down
        } else {
            LegHealth::Up
        }
    }

    async fn send_packet(&self, pkt: Vec<u8>) -> Result<()> {
        if self.killed.load(Ordering::Relaxed) {
            return Ok(());
        }
        let ppm = self.drop_ppm.load(Ordering::Relaxed);
        if ppm > 0 && rand::thread_rng().gen_range(0..1_000_000) < ppm {
            return Ok(());
        }
        self.sock.send_to(&pkt, self.peer).await?;
        Ok(())
    }

    async fn recv_packet(&self) -> Result<Vec<u8>> {
        let mut buf = vec![0u8; 4096];
        loop {
            let (n, _) = self.sock.recv_from(&mut buf).await?;
            if self.killed.load(Ordering::Relaxed) {
                continue;
            }
            if n > 0 {
                buf.truncate(n);
                return Ok(buf);
            }
        }
    }

    async fn close(&self) {
        self.killed.store(true, Ordering::Relaxed);
    }
}
