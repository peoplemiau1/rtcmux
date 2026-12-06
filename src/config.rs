use anyhow::{bail, Context, Result};
use serde::{Deserialize, Serialize};
use std::path::Path;
use url::Url;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UserConfig {
    pub name: String,

    pub psk: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Config {
    pub role: Role,

    pub psk: String,

    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub users: Vec<UserConfig>,

    pub legs: Vec<LegConfig>,
    #[serde(default)]
    pub fec: FecConfig,

    #[serde(default = "default_socks5_listen")]
    pub socks5_listen: String,

    #[serde(default)]
    pub stats_listen: Option<String>,

    #[serde(default)]
    pub allow_private_egress: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Role {
    Server,
    Client,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "lowercase")]
pub enum LegConfig {

    Ktalk {
        name: String,

        room_url: String,
        #[serde(default = "default_display_name")]
        display_name: String,
        #[serde(default = "default_ktalk_bitrate")]
        max_bitrate_bps: u64,
    },

    Udp {
        name: String,

        bind: String,

        peer: String,
        #[serde(default = "default_udp_bitrate")]
        max_bitrate_bps: u64,
    },
}

impl LegConfig {
    pub fn name(&self) -> &str {
        match self {
            LegConfig::Ktalk { name, .. } | LegConfig::Udp { name, .. } => name,
        }
    }

    pub fn max_bitrate_bps(&self) -> u64 {
        match self {
            LegConfig::Ktalk {
                max_bitrate_bps, ..
            }
            | LegConfig::Udp {
                max_bitrate_bps, ..
            } => *max_bitrate_bps,
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub struct FecConfig {
    #[serde(default = "default_fec_enabled")]
    pub enabled: bool,

    #[serde(default = "default_data_shards")]
    pub data_shards: usize,

    #[serde(default = "default_parity_shards")]
    pub parity_shards: usize,

    #[serde(default = "default_max_parity_shards")]
    pub max_parity_shards: usize,
}

impl Default for FecConfig {
    fn default() -> Self {
        Self {
            enabled: default_fec_enabled(),
            data_shards: default_data_shards(),
            parity_shards: default_parity_shards(),
            max_parity_shards: default_max_parity_shards(),
        }
    }
}

fn default_socks5_listen() -> String {
    "127.0.0.1:1080".to_string()
}
fn default_display_name() -> String {
    "Guest".to_string()
}
fn default_ktalk_bitrate() -> u64 {
    80_000_000
}
fn default_udp_bitrate() -> u64 {
    50_000_000
}
fn default_fec_enabled() -> bool {
    true
}
fn default_data_shards() -> usize {
    10
}
fn default_parity_shards() -> usize {
    2
}
fn default_max_parity_shards() -> usize {
    4
}

impl Config {
    pub fn from_file(path: &Path) -> Result<Self> {
        let raw = std::fs::read_to_string(path)
            .with_context(|| format!("read config {}", path.display()))?;
        let cfg: Config = serde_yaml::from_str(&raw).context("parse yaml config")?;
        cfg.validate()?;
        Ok(cfg)
    }

    pub fn psk_bytes(&self) -> Result<[u8; 32]> {
        decode_psk_hex(&self.psk)
    }

    pub fn all_user_keys(&self) -> Result<Vec<(String, [u8; 32])>> {
        let mut out = Vec::with_capacity(1 + self.users.len());
        out.push(("default".to_string(), self.psk_bytes()?));
        for u in &self.users {
            let name = u.name.trim();
            if name.is_empty() {
                bail!("user entry has empty name");
            }
            out.push((name.to_string(), decode_psk_hex(&u.psk)?));
        }
        Ok(out)
    }

    pub fn validate(&self) -> Result<()> {
        let _ = self.all_user_keys()?;
        if self.legs.is_empty() {
            bail!("config must define at least one leg");
        }
        if self.fec.enabled {
            if self.fec.data_shards == 0 || self.fec.data_shards > 64 {
                bail!("fec.data_shards must be 1..=64");
            }
            if self.fec.parity_shards == 0 || self.fec.max_parity_shards < self.fec.parity_shards {
                bail!("invalid fec parity bounds");
            }
            if self.fec.data_shards + self.fec.max_parity_shards > 128 {
                bail!("fec total shards must be <= 128");
            }
        }
        Ok(())
    }

    pub fn to_share_link(&self, label: Option<&str>) -> Result<String> {
        self.to_share_link_with_psk(&self.psk, label)
    }

    pub fn to_share_link_with_psk(&self, psk_hex: &str, label: Option<&str>) -> Result<String> {
        let _ = decode_psk_hex(psk_hex)?;
        let mut rooms: Vec<(&str, u64)> = Vec::new();
        for leg in &self.legs {
            if let LegConfig::Ktalk {
                room_url,
                max_bitrate_bps,
                ..
            } = leg
            {
                rooms.push((room_url.as_str(), *max_bitrate_bps));
            }
        }
        if rooms.is_empty() {
            bail!("share link requires at least one ktalk leg");
        }

        let mut u = Url::parse(&format!("rtcmux://{}@ktalk", psk_hex.trim()))?;
        {
            let mut pairs = u.query_pairs_mut();
            for (room, _) in &rooms {
                pairs.append_pair("room", room);
            }
            pairs.append_pair("fec", if self.fec.enabled { "1" } else { "0" });
            if let Some((_, bps)) = rooms.first() {
                if *bps != default_ktalk_bitrate() {
                    pairs.append_pair("bitrate", &bps.to_string());
                }
            }
        }
        let frag = label
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| self.legs[0].name());
        u.set_fragment(Some(frag));
        Ok(u.to_string())
    }

    pub fn from_share_link(link: &str, socks5_listen: String) -> Result<Self> {
        let u = Url::parse(link.trim()).context("parse rtcmux:// link")?;
        if u.scheme() != "rtcmux" {
            bail!("expected rtcmux:// scheme, got '{}'", u.scheme());
        }
        let psk = u.username().trim().to_string();
        if psk.is_empty() {
            bail!("rtcmux:// link missing PSK in userinfo (rtcmux://<psk>@ktalk?...)");
        }
        let host = u.host_str().unwrap_or("ktalk");
        if host != "ktalk" {
            bail!("unsupported carrier '{}' in rtcmux:// link (expected 'ktalk')", host);
        }

        let mut rooms: Vec<String> = Vec::new();
        let mut fec_enabled = false;
        let mut display_name = default_display_name();
        let mut max_bitrate_bps = default_ktalk_bitrate();

        for (k, v) in u.query_pairs() {
            match k.as_ref() {
                "room" if !v.trim().is_empty() => rooms.push(v.trim().to_string()),
                "fec" => fec_enabled = v == "1" || v.eq_ignore_ascii_case("true"),
                "name" if !v.trim().is_empty() => display_name = v.trim().to_string(),
                "bitrate" => {
                    if let Ok(b) = v.parse::<u64>() {
                        if b > 0 {
                            max_bitrate_bps = b;
                        }
                    }
                }
                _ => {}
            }
        }
        if rooms.is_empty() {
            bail!("rtcmux:// link must specify at least one ?room=<url> parameter");
        }

        let legs = rooms
            .into_iter()
            .enumerate()
            .map(|(i, room_url)| LegConfig::Ktalk {
                name: format!("ktalk-{}", i + 1),
                room_url,
                display_name: display_name.clone(),
                max_bitrate_bps,
            })
            .collect();

        let cfg = Config {
            role: Role::Client,
            psk,
            users: Vec::new(),
            legs,
            fec: FecConfig {
                enabled: fec_enabled,
                ..FecConfig::default()
            },
            socks5_listen,
            stats_listen: None,
            allow_private_egress: false,
        };
        cfg.validate()?;
        Ok(cfg)
    }
}

pub fn decode_psk_hex(raw: &str) -> Result<[u8; 32]> {
    let bytes = hex::decode(raw.trim()).context("decode psk hex")?;
    if bytes.len() != 32 {
        bail!(
            "psk must be exactly 32 bytes (64 hex chars), got {}",
            bytes.len()
        );
    }
    let mut out = [0u8; 32];
    out.copy_from_slice(&bytes);
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn share_link_roundtrip_multi_room() {
        let psk = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        let cfg = Config {
            role: Role::Server,
            psk: psk.to_string(),
            users: Vec::new(),
            legs: vec![
                LegConfig::Ktalk {
                    name: "talk-1".into(),
                    room_url: "https://example.ktalk.ru/sample-room".into(),
                    display_name: "Host".into(),
                    max_bitrate_bps: 80_000_000,
                },
                LegConfig::Ktalk {
                    name: "talk-2".into(),
                    room_url: "https://example.ktalk.ru/secondroom".into(),
                    display_name: "Host".into(),
                    max_bitrate_bps: 80_000_000,
                },
            ],
            fec: FecConfig {
                enabled: false,
                ..FecConfig::default()
            },
            socks5_listen: default_socks5_listen(),
            stats_listen: None,
            allow_private_egress: false,
        };
        let link = cfg.to_share_link(Some("my-ktalk")).unwrap();
        assert!(link.starts_with(&format!("rtcmux://{psk}@ktalk?")));
        assert!(link.ends_with("#my-ktalk"));

        let parsed = Config::from_share_link(&link, "127.0.0.1:1080".into()).unwrap();
        assert_eq!(parsed.role, Role::Client);
        assert_eq!(parsed.psk, psk);
        assert!(!parsed.fec.enabled);
        assert_eq!(parsed.legs.len(), 2);
        match &parsed.legs[0] {
            LegConfig::Ktalk { room_url, .. } => {
                assert_eq!(room_url, "https://example.ktalk.ru/sample-room")
            }
            _ => panic!("expected ktalk leg"),
        }
    }
}
