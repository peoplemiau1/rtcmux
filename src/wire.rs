use anyhow::{bail, Result};
use std::net::{Ipv4Addr, Ipv6Addr};

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameType {
    LegPing = 1,
    LegPong = 2,
    StreamSyn = 10,
    StreamSynAck = 11,
    StreamData = 12,
    StreamAck = 13,
    StreamFin = 14,
    StreamRst = 15,
    UdpData = 20,
    UdpClose = 21,
}

impl FrameType {
    fn from_u8(v: u8) -> Result<Self> {
        match v {
            1 => Ok(Self::LegPing),
            2 => Ok(Self::LegPong),
            10 => Ok(Self::StreamSyn),
            11 => Ok(Self::StreamSynAck),
            12 => Ok(Self::StreamData),
            13 => Ok(Self::StreamAck),
            14 => Ok(Self::StreamFin),
            15 => Ok(Self::StreamRst),
            20 => Ok(Self::UdpData),
            21 => Ok(Self::UdpClose),
            _ => bail!("unknown frame type {v}"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TargetAddr {
    Ipv4(Ipv4Addr, u16),
    Ipv6(Ipv6Addr, u16),
    Domain(String, u16),
}

impl TargetAddr {
    pub fn port(&self) -> u16 {
        match self {
            TargetAddr::Ipv4(_, p) | TargetAddr::Ipv6(_, p) | TargetAddr::Domain(_, p) => *p,
        }
    }

    pub fn host_string(&self) -> String {
        match self {
            TargetAddr::Ipv4(ip, _) => ip.to_string(),
            TargetAddr::Ipv6(ip, _) => ip.to_string(),
            TargetAddr::Domain(d, _) => d.clone(),
        }
    }

    pub fn encode_into(&self, out: &mut Vec<u8>) {
        match self {
            TargetAddr::Ipv4(ip, port) => {
                out.push(1);
                out.extend_from_slice(&ip.octets());
                out.extend_from_slice(&port.to_be_bytes());
            }
            TargetAddr::Ipv6(ip, port) => {
                out.push(4);
                out.extend_from_slice(&ip.octets());
                out.extend_from_slice(&port.to_be_bytes());
            }
            TargetAddr::Domain(host, port) => {
                out.push(3);
                let bytes = host.as_bytes();
                let len = bytes.len().min(255);
                out.push(len as u8);
                out.extend_from_slice(&bytes[..len]);
                out.extend_from_slice(&port.to_be_bytes());
            }
        }
    }

    pub fn decode(raw: &[u8]) -> Result<(Self, usize)> {
        if raw.is_empty() {
            bail!("empty target addr");
        }
        match raw[0] {
            1 => {
                if raw.len() < 7 {
                    bail!("truncated ipv4 addr");
                }
                let ip = Ipv4Addr::new(raw[1], raw[2], raw[3], raw[4]);
                let port = u16::from_be_bytes([raw[5], raw[6]]);
                Ok((TargetAddr::Ipv4(ip, port), 7))
            }
            4 => {
                if raw.len() < 19 {
                    bail!("truncated ipv6 addr");
                }
                let octets: [u8; 16] = raw[1..17].try_into().unwrap();
                let port = u16::from_be_bytes([raw[17], raw[18]]);
                Ok((TargetAddr::Ipv6(Ipv6Addr::from(octets), port), 19))
            }
            3 => {
                if raw.len() < 2 {
                    bail!("truncated domain addr");
                }
                let len = raw[1] as usize;
                if raw.len() < 2 + len + 2 {
                    bail!("truncated domain payload");
                }
                let host = std::str::from_utf8(&raw[2..2 + len])?.to_string();
                let port = u16::from_be_bytes([raw[2 + len], raw[2 + len + 1]]);
                Ok((TargetAddr::Domain(host, port), 2 + len + 2))
            }
            t => bail!("invalid target addr type {t}"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MuxFrame {
    LegPing {
        leg_id: u8,
        ts_micros: u64,
    },
    LegPong {
        leg_id: u8,
        ts_micros: u64,
        rx_loss_ppm: u32,
    },
    StreamSyn {
        stream_id: u32,
        target: TargetAddr,
    },
    StreamSynAck {
        stream_id: u32,
        ok: bool,
    },
    StreamData {
        stream_id: u32,
        seq: u32,
        payload: Vec<u8>,
    },
    StreamAck {
        stream_id: u32,

        ack_seq: u32,

        sack_bits: u64,

        rwnd: u32,
    },
    StreamFin {
        stream_id: u32,
        seq: u32,
    },
    StreamRst {
        stream_id: u32,
    },
    UdpData {
        flow_id: u32,
        target: TargetAddr,
        payload: Vec<u8>,
    },
    UdpClose {
        flow_id: u32,
    },
}

impl MuxFrame {

    pub fn is_priority(&self) -> bool {
        matches!(
            self,
            MuxFrame::LegPing { .. }
                | MuxFrame::LegPong { .. }
                | MuxFrame::StreamSyn { .. }
                | MuxFrame::StreamSynAck { .. }
                | MuxFrame::StreamAck { .. }
                | MuxFrame::StreamFin { .. }
                | MuxFrame::StreamRst { .. }
        ) || matches!(self, MuxFrame::UdpData { payload, .. } if payload.len() <= 256)
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(64);
        match self {
            MuxFrame::LegPing { leg_id, ts_micros } => {
                out.push(FrameType::LegPing as u8);
                out.push(*leg_id);
                out.extend_from_slice(&ts_micros.to_be_bytes());
            }
            MuxFrame::LegPong {
                leg_id,
                ts_micros,
                rx_loss_ppm,
            } => {
                out.push(FrameType::LegPong as u8);
                out.push(*leg_id);
                out.extend_from_slice(&ts_micros.to_be_bytes());
                out.extend_from_slice(&rx_loss_ppm.to_be_bytes());
            }
            MuxFrame::StreamSyn { stream_id, target } => {
                out.push(FrameType::StreamSyn as u8);
                out.extend_from_slice(&stream_id.to_be_bytes());
                target.encode_into(&mut out);
            }
            MuxFrame::StreamSynAck { stream_id, ok } => {
                out.push(FrameType::StreamSynAck as u8);
                out.extend_from_slice(&stream_id.to_be_bytes());
                out.push(u8::from(*ok));
            }
            MuxFrame::StreamData {
                stream_id,
                seq,
                payload,
            } => {
                out.reserve(9 + payload.len());
                out.push(FrameType::StreamData as u8);
                out.extend_from_slice(&stream_id.to_be_bytes());
                out.extend_from_slice(&seq.to_be_bytes());
                out.extend_from_slice(payload);
            }
            MuxFrame::StreamAck {
                stream_id,
                ack_seq,
                sack_bits,
                rwnd,
            } => {
                out.push(FrameType::StreamAck as u8);
                out.extend_from_slice(&stream_id.to_be_bytes());
                out.extend_from_slice(&ack_seq.to_be_bytes());
                out.extend_from_slice(&sack_bits.to_be_bytes());
                out.extend_from_slice(&rwnd.to_be_bytes());
            }
            MuxFrame::StreamFin { stream_id, seq } => {
                out.push(FrameType::StreamFin as u8);
                out.extend_from_slice(&stream_id.to_be_bytes());
                out.extend_from_slice(&seq.to_be_bytes());
            }
            MuxFrame::StreamRst { stream_id } => {
                out.push(FrameType::StreamRst as u8);
                out.extend_from_slice(&stream_id.to_be_bytes());
            }
            MuxFrame::UdpData {
                flow_id,
                target,
                payload,
            } => {
                out.reserve(16 + payload.len());
                out.push(FrameType::UdpData as u8);
                out.extend_from_slice(&flow_id.to_be_bytes());
                target.encode_into(&mut out);
                out.extend_from_slice(payload);
            }
            MuxFrame::UdpClose { flow_id } => {
                out.push(FrameType::UdpClose as u8);
                out.extend_from_slice(&flow_id.to_be_bytes());
            }
        }
        out
    }

    pub fn decode(raw: &[u8]) -> Result<Self> {
        if raw.is_empty() {
            bail!("empty mux frame");
        }
        let kind = FrameType::from_u8(raw[0])?;
        let body = &raw[1..];
        match kind {
            FrameType::LegPing => {
                if body.len() < 9 {
                    bail!("truncated LegPing");
                }
                Ok(MuxFrame::LegPing {
                    leg_id: body[0],
                    ts_micros: u64::from_be_bytes(body[1..9].try_into().unwrap()),
                })
            }
            FrameType::LegPong => {
                if body.len() < 13 {
                    bail!("truncated LegPong");
                }
                Ok(MuxFrame::LegPong {
                    leg_id: body[0],
                    ts_micros: u64::from_be_bytes(body[1..9].try_into().unwrap()),
                    rx_loss_ppm: u32::from_be_bytes(body[9..13].try_into().unwrap()),
                })
            }
            FrameType::StreamSyn => {
                if body.len() < 5 {
                    bail!("truncated StreamSyn");
                }
                let stream_id = u32::from_be_bytes(body[0..4].try_into().unwrap());
                let (target, _) = TargetAddr::decode(&body[4..])?;
                Ok(MuxFrame::StreamSyn { stream_id, target })
            }
            FrameType::StreamSynAck => {
                if body.len() < 5 {
                    bail!("truncated StreamSynAck");
                }
                Ok(MuxFrame::StreamSynAck {
                    stream_id: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                    ok: body[4] != 0,
                })
            }
            FrameType::StreamData => {
                if body.len() < 8 {
                    bail!("truncated StreamData");
                }
                Ok(MuxFrame::StreamData {
                    stream_id: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                    seq: u32::from_be_bytes(body[4..8].try_into().unwrap()),
                    payload: body[8..].to_vec(),
                })
            }
            FrameType::StreamAck => {
                if body.len() < 20 {
                    bail!("truncated StreamAck");
                }
                Ok(MuxFrame::StreamAck {
                    stream_id: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                    ack_seq: u32::from_be_bytes(body[4..8].try_into().unwrap()),
                    sack_bits: u64::from_be_bytes(body[8..16].try_into().unwrap()),
                    rwnd: u32::from_be_bytes(body[16..20].try_into().unwrap()),
                })
            }
            FrameType::StreamFin => {
                if body.len() < 8 {
                    bail!("truncated StreamFin");
                }
                Ok(MuxFrame::StreamFin {
                    stream_id: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                    seq: u32::from_be_bytes(body[4..8].try_into().unwrap()),
                })
            }
            FrameType::StreamRst => {
                if body.len() < 4 {
                    bail!("truncated StreamRst");
                }
                Ok(MuxFrame::StreamRst {
                    stream_id: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                })
            }
            FrameType::UdpData => {
                if body.len() < 5 {
                    bail!("truncated UdpData");
                }
                let flow_id = u32::from_be_bytes(body[0..4].try_into().unwrap());
                let (target, consumed) = TargetAddr::decode(&body[4..])?;
                Ok(MuxFrame::UdpData {
                    flow_id,
                    target,
                    payload: body[4 + consumed..].to_vec(),
                })
            }
            FrameType::UdpClose => {
                if body.len() < 4 {
                    bail!("truncated UdpClose");
                }
                Ok(MuxFrame::UdpClose {
                    flow_id: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                })
            }
        }
    }
}

pub const VP8_KEYFRAME_HEAD: [u8; 24] = [
    0x10, 0x00, 0x00, 0x9d, 0x01, 0x2a, 0x10, 0x00, 0x10, 0x00, 0x00, 0x47, 0x08, 0x85, 0x85, 0x88,
    0x85, 0x84, 0x88, 0x02, 0x02, 0x00, 0x0c, 0x0d,
];

const BATCH_MAGIC: [u8; 4] = *b"RMXB";

pub fn pack_vp8_batch(packets: &[Vec<u8>]) -> Vec<u8> {
    let body_size: usize = packets.iter().map(|p| 2 + p.len()).sum();
    let mut out = Vec::with_capacity(VP8_KEYFRAME_HEAD.len() + 4 + body_size + 4);
    out.extend_from_slice(&VP8_KEYFRAME_HEAD);
    out.extend_from_slice(&BATCH_MAGIC);
    for p in packets {
        let len = p.len().min(u16::MAX as usize) as u16;
        out.extend_from_slice(&len.to_be_bytes());
        out.extend_from_slice(&p[..len as usize]);
    }
    let crc = crc32fast::hash(&out[VP8_KEYFRAME_HEAD.len()..]);
    out.extend_from_slice(&crc.to_be_bytes());
    out
}

pub fn unpack_vp8_batch(sample: &[u8]) -> Option<Vec<Vec<u8>>> {
    let min_len = VP8_KEYFRAME_HEAD.len() + 4 + 4;
    if sample.len() < min_len {
        return None;
    }
    let payload = &sample[VP8_KEYFRAME_HEAD.len()..];
    if payload[0..4] != BATCH_MAGIC {
        return None;
    }
    let crc_off = payload.len() - 4;
    let want_crc = u32::from_be_bytes(payload[crc_off..].try_into().ok()?);
    if crc32fast::hash(&payload[..crc_off]) != want_crc {
        return None;
    }
    let mut rest = &payload[4..crc_off];
    let mut packets = Vec::new();
    while !rest.is_empty() {
        if rest.len() < 2 {
            return None;
        }
        let len = u16::from_be_bytes([rest[0], rest[1]]) as usize;
        rest = &rest[2..];
        if len == 0 || rest.len() < len {
            return None;
        }
        packets.push(rest[..len].to_vec());
        rest = &rest[len..];
    }
    Some(packets)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mux_frame_and_vp8_batch_roundtrip() {
        let f = MuxFrame::StreamSyn {
            stream_id: 42,
            target: TargetAddr::Domain("example.com".into(), 443),
        };
        let raw = f.encode();
        assert_eq!(MuxFrame::decode(&raw).unwrap(), f);

        let batch = pack_vp8_batch(&[b"pkt-one".to_vec(), b"pkt-two".to_vec()]);
        let unpacked = unpack_vp8_batch(&batch).unwrap();
        assert_eq!(unpacked, vec![b"pkt-one".to_vec(), b"pkt-two".to_vec()]);
    }
}
