use anyhow::{bail, Result};
use clap::{Parser, Subcommand};
use std::path::PathBuf;
use std::sync::Arc;
use tracing::info;

use rtcmux::carrier::ktalk::{HubLaneSpec, KtalkCarrier, KtalkMultiHub, RoomPeerFallback};
use rtcmux::carrier::udp::UdpCarrier;
use rtcmux::carrier::CarrierLeg;
use rtcmux::config::{Config, LegConfig, Role};
use rtcmux::crypto::{generate_psk_hex, SessionCrypto};
use rtcmux::egress::{run_server_egress, run_stats_http};
use rtcmux::multipath::MultipathEngine;
use rtcmux::mux::StreamMux;
use rtcmux::server::{run_multi_stats_http, MultiUserServer};
use rtcmux::socks5::run_socks5_server;

#[derive(Parser)]
#[command(name = "rtcmux", version, about = "Multipath + Adaptive FEC WebRTC tunnel with pluggable carriers")]
struct Cli {
    #[command(subcommand)]
    cmd: Command,
}

#[derive(Subcommand)]
enum Command {

    Run {
        #[arg(short, long)]
        config: Option<PathBuf>,

        #[arg(short, long)]
        link: Option<String>,

        #[arg(long, default_value = "127.0.0.1:1080")]
        socks5: String,
    },

    Genkey,

    Share {
        #[arg(short, long)]
        config: PathBuf,
        #[arg(short, long)]
        name: Option<String>,

        #[arg(short, long)]
        user: Option<String>,
    },

    Genlink {

        #[arg(short, long, required = true)]
        room: Vec<String>,

        #[arg(short, long, default_value = "ktalk")]
        name: String,

        #[arg(short, long)]
        server_out: Option<PathBuf>,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let cli = Cli::parse();
    match cli.cmd {
        Command::Genkey => {
            println!("{}", generate_psk_hex());
            Ok(())
        }
        Command::Share { config, name, user } => {
            let cfg = Config::from_file(&config)?;
            let link = match user {
                Some(ref uname) => {
                    let u = cfg
                        .users
                        .iter()
                        .find(|u| u.name == *uname)
                        .ok_or_else(|| anyhow::anyhow!("user '{uname}' not found in config"))?;
                    cfg.to_share_link_with_psk(&u.psk, name.as_deref().or(Some(uname.as_str())))?
                }
                None => cfg.to_share_link(name.as_deref())?,
            };
            println!("{link}");
            Ok(())
        }
        Command::Genlink {
            room,
            name,
            server_out,
        } => {
            let psk = generate_psk_hex();
            let legs = room
                .iter()
                .enumerate()
                .map(|(i, url)| {

                    rtcmux::carrier::ktalk::parse_room_url(url)?;
                    Ok(LegConfig::Ktalk {
                        name: format!("ktalk-{}", i + 1),
                        room_url: url.clone(),
                        display_name: "Host".to_string(),
                        max_bitrate_bps: 80_000_000,
                    })
                })
                .collect::<Result<Vec<_>>>()?;
            let srv_cfg = Config {
                role: Role::Server,
                psk,
                users: Vec::new(),
                legs,
                fec: rtcmux::config::FecConfig {
                    enabled: false,
                    ..Default::default()
                },
                socks5_listen: "127.0.0.1:1080".to_string(),
                stats_listen: Some("127.0.0.1:25496".to_string()),
                allow_private_egress: false,
            };
            let link = srv_cfg.to_share_link(Some(&name))?;
            if let Some(out_path) = server_out {
                let yaml = serde_yaml::to_string(&srv_cfg)?;
                if let Some(parent) = out_path.parent() {
                    if !parent.as_os_str().is_empty() {
                        std::fs::create_dir_all(parent)?;
                    }
                }
                std::fs::write(&out_path, yaml)?;
                eprintln!("Saved server config to {}", out_path.display());
            }
            println!("{link}");
            Ok(())
        }
        Command::Run {
            config,
            link,
            socks5,
        } => {
            let cfg = match (config, link) {
                (Some(path), None) => Config::from_file(&path)?,
                (None, Some(uri)) => Config::from_share_link(&uri, socks5)?,
                (Some(_), Some(_)) => bail!("specify either --config or --link, not both"),
                (None, None) => bail!("must specify either --config <file> or --link <rtcmux://...>"),
            };
            run_node(cfg).await
        }
    }
}

async fn run_node(cfg: Config) -> Result<()> {
    let default_lanes: usize = std::env::var("RTCMUX_LANES")
        .ok()
        .and_then(|s| s.parse().ok())
        .unwrap_or(8usize)
        .clamp(2, 12);

    let all_ktalk = !cfg.legs.is_empty()
        && cfg
            .legs
            .iter()
            .all(|l| matches!(l, LegConfig::Ktalk { .. }));

    if cfg.role == Role::Server && all_ktalk {
        let user_keys = cfg.all_user_keys()?;
        let single_ktalk = cfg.legs.len() == 1;
        let mut specs = Vec::new();
        let mut rooms = Vec::new();

        for (idx, leg) in cfg.legs.iter().enumerate() {
            if let LegConfig::Ktalk {
                name,
                room_url,
                display_name,
                max_bitrate_bps,
            } = leg
            {
                rooms.push(room_url.clone());
                if single_ktalk {
                    for lane in 0..default_lanes {
                        let leg_name = if lane == 0 {
                            name.clone()
                        } else {
                            format!("{name}-lane{}", lane + 1)
                        };
                        let phase = ((lane as u64) * (120 / default_lanes as u64)) % 120;
                        let delay = std::time::Duration::from_millis((lane as u64) * 500);
                        specs.push(HubLaneSpec {
                            name: leg_name,
                            room_url: room_url.clone(),
                            display_name: display_name.clone(),
                            max_bitrate_bps: *max_bitrate_bps,
                            lane_id: lane,
                            initial_delay: delay,
                            rotate_phase_sec: phase,
                        });
                    }
                } else {
                    let phase0 = ((idx as u64) * 25) % 120;
                    specs.push(HubLaneSpec {
                        name: name.clone(),
                        room_url: room_url.clone(),
                        display_name: display_name.clone(),
                        max_bitrate_bps: *max_bitrate_bps,
                        lane_id: idx,
                        initial_delay: std::time::Duration::ZERO,
                        rotate_phase_sec: phase0,
                    });
                }
            }
        }

        info!(
            role = ?cfg.role,
            mode = "multi-user",
            lanes = specs.len(),
            keys = user_keys.len(),
            fec = cfg.fec.enabled,
            "starting rtcmux multi-user server hub"
        );

        let (hub, inbound_rx) = KtalkMultiHub::start(specs)?;
        let server = MultiUserServer::start(
            hub,
            inbound_rx,
            user_keys,
            cfg.fec,
            cfg.allow_private_egress,
            rooms,
        );

        if let Some(stats_addr) = cfg.stats_listen.clone() {
            let srv_s = Arc::clone(&server);
            tokio::spawn(async move {
                run_multi_stats_http(stats_addr, srv_s).await;
            });
        }

        let _ = tokio::signal::ctrl_c().await;
        info!("received Ctrl-C, shutting down multi-user server");
        server.close().await;
        return Ok(());
    }

    let psk = cfg.psk_bytes()?;
    let crypto = Arc::new(SessionCrypto::new(&psk, cfg.role));

    let role_tag = match cfg.role {
        Role::Server => "s",
        Role::Client => "c",
    };
    let single_ktalk = cfg.legs.len() == 1 && matches!(cfg.legs[0], LegConfig::Ktalk { .. });

    let mut carriers: Vec<Arc<dyn CarrierLeg>> = Vec::with_capacity(if single_ktalk { default_lanes } else { cfg.legs.len() });
    let base_phase = match cfg.role {
        Role::Server => 0u64,
        Role::Client => 15u64,
    };
    for (idx, leg) in cfg.legs.iter().enumerate() {
        match leg {
            LegConfig::Ktalk {
                name,
                room_url,
                display_name,
                max_bitrate_bps,
            } => {
                if single_ktalk {

                    let room_fb = RoomPeerFallback::new();
                    for lane in 0..default_lanes {
                        let leg_name = if lane == 0 {
                            name.clone()
                        } else {
                            format!("{name}-lane{}", lane + 1)
                        };
                        let phase = (base_phase + (lane as u64) * (120 / default_lanes as u64)) % 120;
                        let delay = std::time::Duration::from_millis((lane as u64) * 500);
                        let c = KtalkCarrier::start(
                            leg_name,
                            room_url,
                            display_name.clone(),
                            *max_bitrate_bps,
                            role_tag,
                            lane,
                            delay,
                            phase,
                            Arc::clone(&room_fb),
                        )?;
                        carriers.push(Arc::new(c));
                    }
                } else {
                    let phase0 = (base_phase + (idx as u64) * 25) % 120;
                    let c = KtalkCarrier::start(
                        name.clone(),
                        room_url,
                        display_name.clone(),
                        *max_bitrate_bps,
                        role_tag,
                        idx,
                        std::time::Duration::ZERO,
                        phase0,
                        RoomPeerFallback::new(),
                    )?;
                    carriers.push(Arc::new(c));
                }
            }
            LegConfig::Udp {
                name,
                bind,
                peer,
                max_bitrate_bps,
            } => {
                let c = UdpCarrier::bind(name.clone(), bind, peer, *max_bitrate_bps).await?;
                carriers.push(Arc::new(c));
            }
        }
    }

    info!(
        role = ?cfg.role,
        legs = carriers.len(),
        fec = cfg.fec.enabled,
        "starting rtcmux multipath engine"
    );

    let (engine, frame_rx) = MultipathEngine::start(crypto, carriers, cfg.fec);
    let start_stream_id = match cfg.role {
        Role::Client => 1,
        Role::Server => 2,
    };
    let (mux, stream_rx, udp_rx) = StreamMux::start(Arc::clone(&engine), frame_rx, start_stream_id);

    if let Some(stats_addr) = cfg.stats_listen.clone() {
        let mux_s = Arc::clone(&mux);
        tokio::spawn(async move {
            run_stats_http(stats_addr, mux_s).await;
        });
    }

    match cfg.role {
        Role::Server => {
            tokio::select! {
                _ = run_server_egress(Arc::clone(&mux), stream_rx, udp_rx, cfg.allow_private_egress) => {}
                _ = tokio::signal::ctrl_c() => {
                    info!("received Ctrl-C, shutting down server");
                }
            }
        }
        Role::Client => {
            tokio::select! {
                res = run_socks5_server(&cfg.socks5_listen, Arc::clone(&mux), udp_rx) => {
                    res?;
                }
                _ = tokio::signal::ctrl_c() => {
                    info!("received Ctrl-C, shutting down client");
                }
            }
        }
    }

    engine.close().await;
    Ok(())
}
