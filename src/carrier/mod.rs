pub mod ktalk;
pub mod udp;

use anyhow::Result;
use async_trait::async_trait;
use serde::Serialize;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum LegHealth {
    Connecting,
    Up,
    Degraded,
    Rejoining,
    Down,
}

#[async_trait]
pub trait CarrierLeg: Send + Sync + 'static {
    fn name(&self) -> &str;
    fn max_bitrate_bps(&self) -> u64;
    fn health(&self) -> LegHealth;

    fn is_reliable(&self) -> bool {
        false
    }

    async fn send_packet(&self, pkt: Vec<u8>) -> Result<()>;

    async fn send_priority(&self, pkt: Vec<u8>) -> Result<()> {
        self.send_packet(pkt).await
    }

    async fn recv_packet(&self) -> Result<Vec<u8>>;

    fn on_rx_authenticated(&self) {}

    async fn close(&self);
}
