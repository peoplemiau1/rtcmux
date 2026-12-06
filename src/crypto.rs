use anyhow::{anyhow, bail, Result};
use chacha20poly1305::{
    aead::{AeadInPlace, KeyInit},
    ChaCha20Poly1305, Nonce, Tag,
};
use rand::RngCore;
use std::sync::{
    atomic::{AtomicU64, Ordering},
    Mutex,
};

use crate::config::Role;

pub const MAGIC: [u8; 2] = *b"RM";
pub const HEADER_LEN: usize = 14;
pub const TAG_LEN: usize = 16;
pub const OVERHEAD: usize = HEADER_LEN + TAG_LEN;

const REPLAY_WINDOW: u64 = 16384;
const REPLAY_WORDS: usize = 256;

pub fn generate_psk_hex() -> String {
    let mut key = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut key);
    hex::encode(key)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OpenOutcome {

    Accepted,

    DuplicateRecent,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ReplayCheck {
    Accepted,
    DuplicateRecent,
    Stale,
}

pub fn peek_packet_salt(packet: &[u8]) -> Option<[u8; 4]> {
    if packet.len() < OVERHEAD || packet[0..2] != MAGIC {
        return None;
    }
    Some([packet[2], packet[3], packet[4], packet[5]])
}

pub struct UserKeyEntry {
    pub name: String,
    pub psk: [u8; 32],
    c2s_cipher: ChaCha20Poly1305,
}

impl UserKeyEntry {
    pub fn new(name: String, psk: [u8; 32]) -> Self {
        let c2s = blake3::derive_key("rtcmux-v1-client-to-server", &psk);
        Self {
            name,
            psk,
            c2s_cipher: ChaCha20Poly1305::new((&c2s).into()),
        }
    }

    pub fn verify_client_packet(&self, packet: &[u8]) -> bool {
        if packet.len() < OVERHEAD || packet[0..2] != MAGIC {
            return false;
        }
        let counter = u64::from_be_bytes(packet[6..14].try_into().unwrap());
        if counter == 0 {
            return false;
        }
        let aad = &packet[..HEADER_LEN];
        let mut nonce_bytes = [0u8; 12];
        nonce_bytes.copy_from_slice(&packet[2..14]);
        let nonce = Nonce::from_slice(&nonce_bytes);
        let ct_end = packet.len() - TAG_LEN;
        let tag = Tag::from_slice(&packet[ct_end..]);
        let mut scratch = packet[HEADER_LEN..ct_end].to_vec();
        self.c2s_cipher
            .decrypt_in_place_detached(nonce, aad, scratch.as_mut_slice(), tag)
            .is_ok()
    }
}

pub struct SessionCrypto {
    send_cipher: ChaCha20Poly1305,
    recv_cipher: ChaCha20Poly1305,
    send_salt: [u8; 4],
    send_counter: AtomicU64,
    replay: Mutex<ReplayState>,
}

struct ReplayState {

    last_salt: [u8; 4],
    highest: u64,
    bitmap: [u64; REPLAY_WORDS],
    initialized: bool,
}

impl ReplayState {
    fn new() -> Self {
        Self {
            last_salt: [0u8; 4],
            highest: 0,
            bitmap: [0u64; REPLAY_WORDS],
            initialized: false,
        }
    }

    fn check_and_accept(&mut self, salt: [u8; 4], counter: u64) -> ReplayCheck {
        if counter == 0 {
            return ReplayCheck::Stale;
        }
        if !self.initialized || self.last_salt != salt {
            self.initialized = true;
            self.last_salt = salt;
            self.highest = counter;
            self.bitmap = [0u64; REPLAY_WORDS];
            self.bitmap[0] = 1;
            return ReplayCheck::Accepted;
        }
        if counter > self.highest {
            let shift = counter - self.highest;
            self.shift_bitmap(shift);
            self.bitmap[0] |= 1;
            self.highest = counter;
            return ReplayCheck::Accepted;
        }
        let delta = self.highest - counter;
        if delta >= REPLAY_WINDOW {
            return ReplayCheck::Stale;
        }
        let word = (delta / 64) as usize;
        let bit = 1u64 << (delta % 64);
        if (self.bitmap[word] & bit) != 0 {
            return ReplayCheck::DuplicateRecent;
        }
        self.bitmap[word] |= bit;
        ReplayCheck::Accepted
    }

    fn shift_bitmap(&mut self, shift: u64) {
        if shift >= REPLAY_WINDOW {
            self.bitmap = [0; REPLAY_WORDS];
            return;
        }
        let word_shift = (shift / 64) as usize;
        let bit_shift = (shift % 64) as u32;
        let mut next = [0u64; REPLAY_WORDS];
        for i in 0..REPLAY_WORDS {
            if i + word_shift < REPLAY_WORDS {
                next[i + word_shift] |= self.bitmap[i] << bit_shift;
            }
            if bit_shift > 0 && i + word_shift + 1 < REPLAY_WORDS {
                next[i + word_shift + 1] |= self.bitmap[i] >> (64 - bit_shift);
            }
        }
        self.bitmap = next;
    }
}

impl SessionCrypto {
    pub fn new(psk: &[u8; 32], role: Role) -> Self {
        let c2s = blake3::derive_key("rtcmux-v1-client-to-server", psk);
        let s2c = blake3::derive_key("rtcmux-v1-server-to-client", psk);
        let (send_key, recv_key) = match role {
            Role::Client => (c2s, s2c),
            Role::Server => (s2c, c2s),
        };
        let mut send_salt = [0u8; 4];
        rand::thread_rng().fill_bytes(&mut send_salt);

        Self {
            send_cipher: ChaCha20Poly1305::new((&send_key).into()),
            recv_cipher: ChaCha20Poly1305::new((&recv_key).into()),
            send_salt,
            send_counter: AtomicU64::new(1),
            replay: Mutex::new(ReplayState::new()),
        }
    }

    pub fn seal_into(&self, plaintext: &[u8], out: &mut Vec<u8>) -> Result<()> {
        let counter = self.send_counter.fetch_add(1, Ordering::Relaxed);
        out.clear();
        out.reserve(HEADER_LEN + plaintext.len() + TAG_LEN);

        out.extend_from_slice(&MAGIC);
        out.extend_from_slice(&self.send_salt);
        out.extend_from_slice(&counter.to_be_bytes());
        let aad: [u8; HEADER_LEN] = out[..HEADER_LEN].try_into().unwrap();

        let mut nonce_bytes = [0u8; 12];
        nonce_bytes[..4].copy_from_slice(&self.send_salt);
        nonce_bytes[4..12].copy_from_slice(&counter.to_be_bytes());
        let nonce = Nonce::from_slice(&nonce_bytes);

        let body_start = out.len();
        out.extend_from_slice(plaintext);
        let tag: Tag = self
            .send_cipher
            .encrypt_in_place_detached(nonce, &aad, &mut out[body_start..])
            .map_err(|_| anyhow!("aead encrypt failed"))?;
        out.extend_from_slice(tag.as_slice());
        Ok(())
    }

    pub fn open_into(&self, packet: &[u8], out: &mut Vec<u8>) -> Result<()> {
        match self.open_into_detailed(packet, out)? {
            OpenOutcome::Accepted => Ok(()),
            OpenOutcome::DuplicateRecent => bail!("replayed packet"),
        }
    }

    pub fn open_into_detailed(&self, packet: &[u8], out: &mut Vec<u8>) -> Result<OpenOutcome> {
        if packet.len() < OVERHEAD {
            bail!("packet too short: {}", packet.len());
        }
        if packet[0..2] != MAGIC {
            bail!("bad packet magic");
        }
        let salt: [u8; 4] = packet[2..6].try_into().unwrap();
        let counter = u64::from_be_bytes(packet[6..14].try_into().unwrap());
        let aad = &packet[..HEADER_LEN];

        let mut nonce_bytes = [0u8; 12];
        nonce_bytes[..4].copy_from_slice(&salt);
        nonce_bytes[4..12].copy_from_slice(&packet[6..14]);
        let nonce = Nonce::from_slice(&nonce_bytes);

        let ct_end = packet.len() - TAG_LEN;
        let tag = Tag::from_slice(&packet[ct_end..]);

        out.clear();
        out.extend_from_slice(&packet[HEADER_LEN..ct_end]);
        self.recv_cipher
            .decrypt_in_place_detached(nonce, aad, out.as_mut_slice(), tag)
            .map_err(|_| anyhow!("aead authentication failed"))?;

        let mut replay = self.replay.lock().unwrap();
        match replay.check_and_accept(salt, counter) {
            ReplayCheck::Accepted => Ok(OpenOutcome::Accepted),
            ReplayCheck::DuplicateRecent => {
                out.clear();
                Ok(OpenOutcome::DuplicateRecent)
            }
            ReplayCheck::Stale => {
                out.clear();
                bail!("stale packet counter={counter}");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_replay_protection() {
        let psk = [0x42u8; 32];
        let cli = SessionCrypto::new(&psk, Role::Client);
        let srv = SessionCrypto::new(&psk, Role::Server);

        let mut sealed = Vec::new();
        let mut opened = Vec::new();
        cli.seal_into(b"hello-rtcmux", &mut sealed).unwrap();
        srv.open_into(&sealed, &mut opened).unwrap();
        assert_eq!(opened, b"hello-rtcmux");

        assert!(srv.open_into(&sealed, &mut opened).is_err());

        let mut s1 = Vec::new();
        let mut s2 = Vec::new();
        cli.seal_into(b"one", &mut s1).unwrap();
        cli.seal_into(b"two", &mut s2).unwrap();
        srv.open_into(&s2, &mut opened).unwrap();
        assert_eq!(opened, b"two");
        srv.open_into(&s1, &mut opened).unwrap();
        assert_eq!(opened, b"one");
    }
}
