use anyhow::{bail, Result};
use reed_solomon_erasure::galois_8::ReedSolomon;
use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::{AtomicU64, Ordering};

use crate::config::FecConfig;

pub const FEC_HEADER_LEN: usize = 9;
const MAX_ACTIVE_BLOCKS: usize = 128;

#[derive(Debug, Clone)]
pub struct FecShard {
    pub block_id: u32,
    pub shard_idx: u8,
    pub data_n: u8,
    pub parity_n: u8,
    pub orig_len: u16,
    pub payload: Vec<u8>,
}

impl FecShard {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(FEC_HEADER_LEN + self.payload.len());
        out.extend_from_slice(&self.block_id.to_be_bytes());
        out.push(self.shard_idx);
        out.push(self.data_n);
        out.push(self.parity_n);
        out.extend_from_slice(&self.orig_len.to_be_bytes());
        out.extend_from_slice(&self.payload);
        out
    }

    pub fn decode(raw: &[u8]) -> Result<Self> {
        if raw.len() < FEC_HEADER_LEN {
            bail!("fec shard too short: {}", raw.len());
        }
        let block_id = u32::from_be_bytes(raw[0..4].try_into().unwrap());
        let shard_idx = raw[4];
        let data_n = raw[5];
        let parity_n = raw[6];
        let orig_len = u16::from_be_bytes(raw[7..9].try_into().unwrap());
        if data_n == 0 || (shard_idx as usize) >= (data_n as usize + parity_n as usize) {
            bail!("invalid fec shard geometry idx={shard_idx} d={data_n} p={parity_n}");
        }
        Ok(Self {
            block_id,
            shard_idx,
            data_n,
            parity_n,
            orig_len,
            payload: raw[FEC_HEADER_LEN..].to_vec(),
        })
    }
}

pub struct FecEncoder {
    cfg: FecConfig,
    cur_parity: usize,
    next_block_id: u32,
    pending: Vec<Vec<u8>>,
    codecs: HashMap<(usize, usize), ReedSolomon>,
}

impl FecEncoder {
    pub fn new(cfg: FecConfig) -> Self {
        Self {
            cur_parity: cfg.parity_shards,
            cfg,
            next_block_id: 1,
            pending: Vec::with_capacity(cfg.data_shards),
            codecs: HashMap::new(),
        }
    }

    pub fn adapt_to_loss(&mut self, loss_ratio: f64) {
        if !self.cfg.enabled {
            return;
        }
        let target = if loss_ratio >= 0.08 {
            self.cfg.max_parity_shards
        } else if loss_ratio >= 0.03 {
            (self.cfg.parity_shards + 1).min(self.cfg.max_parity_shards)
        } else {
            self.cfg.parity_shards
        };
        if self.pending.is_empty() {
            self.cur_parity = target;
        }
    }

    pub fn push_data(&mut self, payload: Vec<u8>) -> Result<Vec<Vec<u8>>> {
        if !self.cfg.enabled {
            let shard = FecShard {
                block_id: self.next_block_id,
                shard_idx: 0,
                data_n: 1,
                parity_n: 0,
                orig_len: payload.len() as u16,
                payload,
            };
            self.next_block_id = self.next_block_id.wrapping_add(1).max(1);
            return Ok(vec![shard.encode()]);
        }

        let block_id = self.next_block_id;
        let idx = self.pending.len() as u8;
        let data_n = self.cfg.data_shards as u8;
        let parity_n = self.cur_parity as u8;
        let orig_len = payload.len() as u16;

        let data_shard = FecShard {
            block_id,
            shard_idx: idx,
            data_n,
            parity_n,
            orig_len,
            payload: payload.clone(),
        };
        self.pending.push(payload);

        let mut out = Vec::with_capacity(1 + self.cur_parity);
        out.push(data_shard.encode());

        if self.pending.len() >= self.cfg.data_shards {
            let mut parities = self.emit_parity_for_pending(block_id)?;
            out.append(&mut parities);
            self.next_block_id = self.next_block_id.wrapping_add(1).max(1);
        }
        Ok(out)
    }

    pub fn flush_partial(&mut self) -> Result<Vec<Vec<u8>>> {
        if !self.cfg.enabled || self.pending.is_empty() {
            return Ok(Vec::new());
        }

        let block_id = self.next_block_id;
        while self.pending.len() < self.cfg.data_shards {
            self.pending.push(Vec::new());
        }
        let parities = self.emit_parity_for_pending(block_id)?;
        self.next_block_id = self.next_block_id.wrapping_add(1).max(1);
        Ok(parities)
    }

    fn emit_parity_for_pending(&mut self, block_id: u32) -> Result<Vec<Vec<u8>>> {
        let data_n = self.cfg.data_shards;
        let parity_n = self.cur_parity;
        let max_body = self
            .pending
            .iter()
            .map(|p| p.len())
            .max()
            .unwrap_or(0);

        let shard_len = (2 + max_body).max(2);

        let mut shards: Vec<Vec<u8>> = Vec::with_capacity(data_n + parity_n);
        for p in self.pending.drain(..) {
            let mut buf = vec![0u8; shard_len];
            buf[0..2].copy_from_slice(&(p.len() as u16).to_be_bytes());
            buf[2..2 + p.len()].copy_from_slice(&p);
            shards.push(buf);
        }
        for _ in 0..parity_n {
            shards.push(vec![0u8; shard_len]);
        }

        let rs = self
            .codecs
            .entry((data_n, parity_n))
            .or_insert_with(|| ReedSolomon::new(data_n, parity_n).expect("valid RS params"));
        rs.encode(&mut shards)?;

        let mut out = Vec::with_capacity(parity_n);
        for (i, parity) in shards.into_iter().skip(data_n).enumerate() {
            let shard = FecShard {
                block_id,
                shard_idx: (data_n + i) as u8,
                data_n: data_n as u8,
                parity_n: parity_n as u8,
                orig_len: shard_len as u16,
                payload: parity,
            };
            out.push(shard.encode());
        }
        Ok(out)
    }
}

struct RxBlock {
    data_n: usize,
    parity_n: usize,
    shard_len: usize,
    shards: Vec<Option<Vec<u8>>>,
    delivered: Vec<bool>,
    received_count: usize,
    reconstructed: bool,
}

pub struct FecDecoder {
    blocks: BTreeMap<u32, RxBlock>,
    codecs: HashMap<(usize, usize), ReedSolomon>,
    recovered: AtomicU64,
}

impl FecDecoder {
    pub fn new() -> Self {
        Self {
            blocks: BTreeMap::new(),
            codecs: HashMap::new(),
            recovered: AtomicU64::new(0),
        }
    }

    pub fn recovered_count(&self) -> u64 {
        self.recovered.load(Ordering::Relaxed)
    }

    pub fn push_shard(&mut self, raw: &[u8]) -> Result<Vec<Vec<u8>>> {
        let shard = FecShard::decode(raw)?;
        if shard.parity_n == 0 {
            return Ok(vec![shard.payload]);
        }

        let data_n = shard.data_n as usize;
        let parity_n = shard.parity_n as usize;
        let total = data_n + parity_n;
        let idx = shard.shard_idx as usize;

        if self.blocks.len() >= MAX_ACTIVE_BLOCKS {
            if let Some(&oldest) = self.blocks.keys().next() {
                if oldest != shard.block_id {
                    self.blocks.remove(&oldest);
                }
            }
        }

        let block = self.blocks.entry(shard.block_id).or_insert_with(|| RxBlock {
            data_n,
            parity_n,
            shard_len: 0,
            shards: vec![None; total],
            delivered: vec![false; data_n],
            received_count: 0,
            reconstructed: false,
        });

        if block.data_n != data_n || block.parity_n != parity_n {
            return Ok(Vec::new());
        }

        let mut ready = Vec::new();
        if block.shards[idx].is_some() {
            return Ok(ready);
        }

        if idx < data_n {

            let payload = shard.payload;
            let mut rs_buf = Vec::with_capacity(2 + payload.len());
            rs_buf.extend_from_slice(&(payload.len() as u16).to_be_bytes());
            rs_buf.extend_from_slice(&payload);
            block.shard_len = block.shard_len.max(rs_buf.len());
            block.shards[idx] = Some(rs_buf);
            block.received_count += 1;
            if !block.delivered[idx] {
                block.delivered[idx] = true;
                if !payload.is_empty() {
                    ready.push(payload);
                }
            }
        } else {

            block.shard_len = block.shard_len.max(shard.payload.len());
            block.shards[idx] = Some(shard.payload);
            block.received_count += 1;
        }

        let has_parity = block.shards[data_n..].iter().any(|s| s.is_some());
        let missing_data = block.delivered.iter().any(|d| !*d);
        if !block.reconstructed && has_parity && missing_data && block.received_count >= data_n {
            let shard_len = block.shard_len;
            for s in block.shards.iter_mut().flatten() {
                if s.len() < shard_len {
                    s.resize(shard_len, 0);
                }
            }
            let rs = self
                .codecs
                .entry((data_n, parity_n))
                .or_insert_with(|| ReedSolomon::new(data_n, parity_n).expect("valid RS params"));
            if rs.reconstruct_data(&mut block.shards).is_ok() {
                block.reconstructed = true;
                for i in 0..data_n {
                    if !block.delivered[i] {
                        block.delivered[i] = true;
                        if let Some(ref buf) = block.shards[i] {
                            if buf.len() >= 2 {
                                let orig_len = u16::from_be_bytes([buf[0], buf[1]]) as usize;
                                if orig_len > 0 && 2 + orig_len <= buf.len() {
                                    self.recovered.fetch_add(1, Ordering::Relaxed);
                                    ready.push(buf[2..2 + orig_len].to_vec());
                                }
                            }
                        }
                    }
                }
            }
        }

        Ok(ready)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recovers_two_lost_packets_in_ten_packet_block() {
        let cfg = FecConfig {
            enabled: true,
            data_shards: 10,
            parity_shards: 2,
            max_parity_shards: 4,
        };
        let mut enc = FecEncoder::new(cfg);
        let mut dec = FecDecoder::new();

        let mut wire_shards = Vec::new();
        for i in 0..10u8 {
            let payload = vec![i + 1; 50 + (i as usize) * 13];
            wire_shards.extend(enc.push_data(payload).unwrap());
        }
        assert_eq!(wire_shards.len(), 12);

        let mut got = Vec::new();
        for (idx, shard) in wire_shards.iter().enumerate() {
            if idx == 2 || idx == 7 {
                continue;
            }
            got.extend(dec.push_shard(shard).unwrap());
        }
        assert_eq!(got.len(), 10);
        assert_eq!(dec.recovered_count(), 2);
        assert!(got.iter().any(|p| p.len() == 50 + 2 * 13 && p[0] == 3));
        assert!(got.iter().any(|p| p.len() == 50 + 7 * 13 && p[0] == 8));
    }
}
