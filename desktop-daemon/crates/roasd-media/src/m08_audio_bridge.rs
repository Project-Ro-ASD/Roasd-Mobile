//! Module 08: Bidirectional Low-Latency UDP Audio Bridge <-> Fedora PipeWire.
//!
//! Bridges 20 ms real-time PCM s16le audio frames over UDP port 47896 (`ports::AUDIO_BRIDGE_UDP`)
//! between Samsung Galaxy S24 FE (`AudioBridgeEngine.kt`) and Fedora PipeWire (`pw-play` /
//! `pw-record` + virtual null-sink / virtual microphone source via `pactl`).
//!
//! Wire framing (`RAU1`, 12 bytes big-endian):
//! - `0..4`: `b"RAU1"`
//! - `4..8`: `seq: u32 BE`
//! - `8..10`: `sample_rate: u16 BE` (e.g. `48000`)
//! - `10`: `channels: u8`
//! - `11`: `flags: u8`
//! - `12..`: raw PCM s16le bytes (may be 0 bytes for UDP NAT/peer-punch packets)

use std::net::SocketAddr;
use std::process::Stdio;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    ports, DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload,
    ProtoError, ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::UdpSocket;
use tokio::process::{Child, Command};
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

use crate::m06_screen_mirror::command_in_path;
use crate::{run_cmd_output_timeout, run_cmd_status_timeout};

/// Magic prefix of the `RAU1` UDP audio frame header.
pub const RAU1_MAGIC: &[u8; 4] = b"RAU1";
/// Size of the `RAU1` UDP header in bytes.
pub const RAU1_HEADER_LEN: usize = 12;

/// Encode a 12-byte `RAU1` header matching `AudioBridgeEngine.kt` (`putInt(seq)`, `putShort(sr)`, `put(ch)`, `put(0)`).
pub fn encode_rau1_header(seq: u32, sample_rate: u32, channels: u8, flags: u8) -> [u8; RAU1_HEADER_LEN] {
    let mut hdr = [0u8; RAU1_HEADER_LEN];
    hdr[0..4].copy_from_slice(RAU1_MAGIC);
    hdr[4..8].copy_from_slice(&seq.to_be_bytes());
    hdr[8..10].copy_from_slice(&(sample_rate as u16).to_be_bytes());
    hdr[10] = channels;
    hdr[11] = flags;
    hdr
}

/// Strip the 12-byte `RAU1` header when present; falls back to raw PCM slice for legacy senders.
pub fn strip_rau1_header(packet: &[u8]) -> &[u8] {
    if packet.len() >= RAU1_HEADER_LEN && &packet[..4] == RAU1_MAGIC {
        &packet[RAU1_HEADER_LEN..]
    } else {
        packet
    }
}

/// Audio bridge direction matching `Payload::AudioBridgeControl::direction`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AudioDirection {
    PhoneToPcMic,
    PcToPhoneSpeaker,
    Duplex,
}

impl AudioDirection {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::PhoneToPcMic => "phone_to_pc_mic",
            Self::PcToPhoneSpeaker => "pc_to_phone_speaker",
            Self::Duplex => "duplex",
        }
    }

    pub fn parse(value: &str) -> Result<Self, ProtoError> {
        match value.trim().to_ascii_lowercase().as_str() {
            "phone_to_pc_mic" | "mic" | "phone_mic" => Ok(Self::PhoneToPcMic),
            "pc_to_phone_speaker" | "speaker" | "phone_speaker" => Ok(Self::PcToPhoneSpeaker),
            "duplex" | "bidirectional" => Ok(Self::Duplex),
            other => Err(ProtoError::Module(format!(
                "unsupported audio bridge direction: {other}"
            ))),
        }
    }

    pub fn receives_from_phone(&self) -> bool {
        matches!(self, Self::PhoneToPcMic | Self::Duplex)
    }

    pub fn sends_to_phone(&self) -> bool {
        matches!(self, Self::PcToPhoneSpeaker | Self::Duplex)
    }
}

/// Configuration for M08 bidirectional audio bridge.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioBridgeConfig {
    pub direction: AudioDirection,
    pub sample_rate: u32,
    pub channels: u8,
    pub udp_port: u16,
    pub frame_ms: u16,
    pub virtual_mic_sink: String,
    pub virtual_mic_source: String,
    pub virtual_speaker_sink: String,
}

impl Default for AudioBridgeConfig {
    fn default() -> Self {
        Self {
            direction: AudioDirection::PhoneToPcMic,
            sample_rate: 48_000,
            channels: 2,
            udp_port: ports::AUDIO_BRIDGE_UDP,
            frame_ms: 20,
            virtual_mic_sink: "RoasdS24MicSink".to_string(),
            virtual_mic_source: "RoasdS24Mic".to_string(),
            virtual_speaker_sink: "RoasdS24SpeakerSink".to_string(),
        }
    }
}

impl AudioBridgeConfig {
    /// Compute PCM s16le byte count for a single `frame_ms` (default 20 ms) frame.
    pub fn pcm_frame_bytes(&self) -> usize {
        let samples_per_channel = (self.sample_rate as usize * self.frame_ms as usize) / 1000;
        (samples_per_channel * self.channels.max(1) as usize * 2).max(320)
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct PipeWireTools {
    pw_play: bool,
    pw_record: bool,
    pactl: bool,
    wpctl: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct AudioBridgeMetrics {
    rx_packets: u64,
    tx_packets: u64,
    rx_bytes: u64,
    tx_bytes: u64,
    active_peer: Option<String>,
    loaded_pulse_modules: Vec<u32>,
    started_at: Option<DateTime<Utc>>,
    last_packet_at: Option<DateTime<Utc>>,
}

struct AudioBridgeState {
    enabled: bool,
    lifecycle: ModuleState,
    config: AudioBridgeConfig,
    tools: PipeWireTools,
    metrics: AudioBridgeMetrics,
    peer_addr: Option<SocketAddr>,
    last_error: Option<String>,
}

struct AudioBridgeRuntime {
    shutdown_tx: Option<watch::Sender<bool>>,
    rx_task: Option<JoinHandle<()>>,
    tx_task: Option<JoinHandle<()>>,
    pw_play_child: Option<Child>,
    pw_record_child: Option<Child>,
    loaded_modules: Vec<u32>,
    previous_default_sink: Option<String>,
}

/// Module M08: Bidirectional Audio Bridge (`AudioBridgeModule`).
pub struct AudioBridgeModule {
    state: Arc<RwLock<AudioBridgeState>>,
    runtime: Arc<Mutex<AudioBridgeRuntime>>,
}

impl Default for AudioBridgeModule {
    fn default() -> Self {
        Self::new()
    }
}

impl AudioBridgeModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(AudioBridgeState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                config: AudioBridgeConfig::default(),
                tools: Self::probe_tools(),
                metrics: AudioBridgeMetrics::default(),
                peer_addr: None,
                last_error: None,
            })),
            runtime: Arc::new(Mutex::new(AudioBridgeRuntime {
                shutdown_tx: None,
                rx_task: None,
                tx_task: None,
                pw_play_child: None,
                pw_record_child: None,
                loaded_modules: Vec::new(),
                previous_default_sink: None,
            })),
        }
    }

    fn probe_tools() -> PipeWireTools {
        PipeWireTools {
            pw_play: command_in_path("pw-play"),
            pw_record: command_in_path("pw-record"),
            pactl: command_in_path("pactl"),
            wpctl: command_in_path("wpctl"),
        }
    }

    async fn load_pactl_module(args: &[String]) -> Option<u32> {
        let mut full_args = Vec::with_capacity(args.len() + 1);
        full_args.push("load-module".to_string());
        full_args.extend_from_slice(args);
        let output = run_cmd_output_timeout("pactl", &full_args, 3000).await?;
        if !output.status.success() {
            let stderr = String::from_utf8_lossy(&output.stderr);
            warn!(?args, stderr = %stderr.trim(), "M08 pactl load-module failed");
            return None;
        }
        String::from_utf8_lossy(&output.stdout)
            .trim()
            .parse::<u32>()
            .ok()
    }

    async fn get_default_sink() -> Option<String> {
        if !command_in_path("pactl") {
            return None;
        }
        let out = run_cmd_output_timeout("pactl", ["get-default-sink"], 2000).await?;
        if !out.status.success() {
            return None;
        }
        let name = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if name.is_empty() {
            None
        } else {
            Some(name)
        }
    }

    async fn set_default_sink(sink: &str) -> bool {
        if !command_in_path("pactl") || sink.trim().is_empty() {
            return false;
        }
        run_cmd_status_timeout("pactl", ["set-default-sink", sink], 2500).await
    }

    async fn unload_pactl_modules(module_ids: &[u32]) {
        if !command_in_path("pactl") {
            return;
        }
        for &id in module_ids.iter().rev() {
            let id_str = id.to_string();
            let _ = run_cmd_status_timeout("pactl", ["unload-module", &id_str], 2500).await;
        }
    }

    /// Provision PipeWire virtual null-sink & virtual microphone source nodes via `pactl`.
    async fn setup_pipewire_virtual_devices(cfg: &AudioBridgeConfig) -> Vec<u32> {
        if !command_in_path("pactl") {
            return Vec::new();
        }
        let mut loaded = Vec::new();

        if cfg.direction.receives_from_phone() {
            let sink_args = vec![
                "module-null-sink".to_string(),
                format!("sink_name={}", cfg.virtual_mic_sink),
                "sink_properties=device.description=Roasd_S24_Mic_Sink".to_string(),
            ];
            if let Some(id) = Self::load_pactl_module(&sink_args).await {
                loaded.push(id);
            }

            let source_args = vec![
                "module-remap-source".to_string(),
                format!("master={}.monitor", cfg.virtual_mic_sink),
                format!("source_name={}", cfg.virtual_mic_source),
                "source_properties=device.description=Roasd_S24_Wireless_Mic".to_string(),
            ];
            if let Some(id) = Self::load_pactl_module(&source_args).await {
                loaded.push(id);
            }
        }

        if cfg.direction.sends_to_phone() {
            let spk_args = vec![
                "module-null-sink".to_string(),
                format!("sink_name={}", cfg.virtual_speaker_sink),
                "sink_properties=device.description=Roasd_S24_Wireless_Speaker".to_string(),
            ];
            if let Some(id) = Self::load_pactl_module(&spk_args).await {
                loaded.push(id);
            }
        }

        loaded
    }

    async fn stop_bridge_internal(&self) {
        let (loaded_to_unload, prev_sink) = {
            let mut rt = self.runtime.lock().await;
            if let Some(tx) = rt.shutdown_tx.take() {
                let _ = tx.send(true);
            }
            if let Some(h) = rt.rx_task.take() {
                h.abort();
                let _ = h.await;
            }
            if let Some(h) = rt.tx_task.take() {
                h.abort();
                let _ = h.await;
            }
            if let Some(mut c) = rt.pw_play_child.take() {
                let _ = c.kill().await;
                let _ = c.wait().await;
            }
            if let Some(mut c) = rt.pw_record_child.take() {
                let _ = c.kill().await;
                let _ = c.wait().await;
            }
            (
                std::mem::take(&mut rt.loaded_modules),
                rt.previous_default_sink.take(),
            )
        };

        if let Some(prev) = prev_sink {
            if Self::set_default_sink(&prev).await {
                info!(sink = %prev, "M08 restored previous PipeWire default sink");
            }
        }

        if !loaded_to_unload.is_empty() {
            Self::unload_pactl_modules(&loaded_to_unload).await;
        }

        let mut st = self.state.write().await;
        st.metrics.loaded_pulse_modules.clear();
        st.metrics.active_peer = None;
        if st.lifecycle == ModuleState::Active || st.lifecycle == ModuleState::Degraded {
            st.lifecycle = ModuleState::Ready;
        }
    }

    async fn start_bridge_internal(
        &self,
        cfg: AudioBridgeConfig,
        ctx: Option<&ModuleContext>,
    ) -> ProtoResult<()> {
        self.stop_bridge_internal().await;

        let tools = Self::probe_tools();
        let bind_addr = format!("0.0.0.0:{}", cfg.udp_port);
        let socket = Arc::new(UdpSocket::bind(&bind_addr).await.map_err(|e| {
            ProtoError::Module(format!("failed to bind audio bridge UDP {bind_addr}: {e}"))
        })?);

        let previous_default_sink = if cfg.direction.sends_to_phone() && tools.pactl {
            Self::get_default_sink()
                .await
                .filter(|s| s != &cfg.virtual_speaker_sink)
        } else {
            None
        };

        let loaded_modules = Self::setup_pipewire_virtual_devices(&cfg).await;

        if cfg.direction.sends_to_phone() && tools.pactl {
            if Self::set_default_sink(&cfg.virtual_speaker_sink).await {
                info!(
                    sink = %cfg.virtual_speaker_sink,
                    prev = ?previous_default_sink,
                    "M08 switched PipeWire default sink to wireless phone speaker"
                );
            }
        }

        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let mut pw_play_child = None;
        let mut pw_play_stdin = None;
        if cfg.direction.receives_from_phone() && tools.pw_play {
            let rate = cfg.sample_rate.to_string();
            let channels = cfg.channels.max(1).to_string();
            match Command::new("pw-play")
                .args([
                    "--raw",
                    "--rate",
                    &rate,
                    "--channels",
                    &channels,
                    "--format",
                    "s16",
                    "--target",
                    &cfg.virtual_mic_sink,
                    "-",
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(mut child) => {
                    pw_play_stdin = child.stdin.take();
                    pw_play_child = Some(child);
                    info!(target = %cfg.virtual_mic_sink, "M08 attached pw-play virtual mic sink");
                }
                Err(err) => {
                    warn!(error = %err, "M08 failed to spawn pw-play");
                }
            }
        }

        let mut pw_record_child = None;
        let mut pw_record_stdout = None;
        if cfg.direction.sends_to_phone() && tools.pw_record {
            let rate = cfg.sample_rate.to_string();
            let channels = cfg.channels.max(1).to_string();
            let monitor = format!("{}.monitor", cfg.virtual_speaker_sink);
            match Command::new("pw-record")
                .args([
                    "--raw",
                    "--rate",
                    &rate,
                    "--channels",
                    &channels,
                    "--format",
                    "s16",
                    "--target",
                    &monitor,
                    "-",
                ])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(mut child) => {
                    pw_record_stdout = child.stdout.take();
                    pw_record_child = Some(child);
                    info!(source = %monitor, "M08 attached pw-record wireless speaker capture");
                }
                Err(err) => {
                    warn!(error = %err, "M08 failed to spawn pw-record");
                }
            }
        }

        // RX task: listens on UDP 47896, learns peer SocketAddr (including 0-byte punch packets),
        // strips the 12-byte RAU1 header, and feeds raw PCM s16le to pw-play.
        let rx_socket = Arc::clone(&socket);
        let rx_state = Arc::clone(&self.state);
        let mut rx_shutdown = shutdown_rx.clone();
        let rx_task = tokio::spawn(async move {
            let mut buf = vec![0u8; 8192];
            let mut sink = pw_play_stdin;
            info!(%bind_addr, "M08 audio bridge UDP RX loop started");
            loop {
                tokio::select! {
                    changed = rx_shutdown.changed() => {
                        if changed.is_err() || *rx_shutdown.borrow() {
                            break;
                        }
                    }
                    res = rx_socket.recv_from(&mut buf) => {
                        match res {
                            Ok((n, peer)) if n > 0 => {
                                let pcm = strip_rau1_header(&buf[..n]);
                                if !pcm.is_empty() {
                                    if let Some(ref mut stdin) = sink {
                                        if let Err(err) = stdin.write_all(pcm).await {
                                            warn!(error = %err, "M08 pw-play pipe closed");
                                            sink = None;
                                        }
                                    }
                                }
                                let mut st = rx_state.write().await;
                                st.peer_addr = Some(peer);
                                st.metrics.active_peer = Some(peer.to_string());
                                st.metrics.rx_packets += 1;
                                st.metrics.rx_bytes += pcm.len() as u64;
                                st.metrics.last_packet_at = Some(Utc::now());
                            }
                            Ok(_) => {}
                            Err(err) => {
                                warn!(error = %err, "M08 UDP recv error");
                                break;
                            }
                        }
                    }
                }
            }
            info!("M08 audio bridge UDP RX loop stopped");
        });

        // TX task: streams PipeWire speaker monitor frames to S24 FE with the 12-byte RAU1 header.
        let tx_task = if let Some(mut stdout) = pw_record_stdout {
            let tx_socket = Arc::clone(&socket);
            let tx_state = Arc::clone(&self.state);
            let mut tx_shutdown = shutdown_rx;
            let frame_bytes = cfg.pcm_frame_bytes().min(3840);
            let sample_rate = cfg.sample_rate;
            let channels = cfg.channels.max(1);
            Some(tokio::spawn(async move {
                let mut packet = vec![0u8; RAU1_HEADER_LEN + frame_bytes];
                let mut tx_seq: u32 = 0;
                info!(frame_bytes, "M08 audio bridge PipeWire TX loop started");
                loop {
                    tokio::select! {
                        changed = tx_shutdown.changed() => {
                            if changed.is_err() || *tx_shutdown.borrow() {
                                break;
                            }
                        }
                        res = stdout.read(&mut packet[RAU1_HEADER_LEN..]) => {
                            match res {
                                Ok(0) => break,
                                Ok(n) => {
                                    let peer = tx_state.read().await.peer_addr;
                                    if let Some(target) = peer {
                                        tx_seq = tx_seq.wrapping_add(1);
                                        let hdr = encode_rau1_header(tx_seq, sample_rate, channels, 0);
                                        packet[..RAU1_HEADER_LEN].copy_from_slice(&hdr);
                                        if let Ok(sent) = tx_socket
                                            .send_to(&packet[..RAU1_HEADER_LEN + n], target)
                                            .await
                                        {
                                            let mut st = tx_state.write().await;
                                            st.metrics.tx_packets += 1;
                                            st.metrics.tx_bytes += sent as u64;
                                            st.metrics.last_packet_at = Some(Utc::now());
                                        }
                                    }
                                }
                                Err(err) => {
                                    warn!(error = %err, "M08 pw-record read error");
                                    break;
                                }
                            }
                        }
                    }
                }
                info!("M08 audio bridge PipeWire TX loop stopped");
            }))
        } else {
            None
        };

        let pipewire_ready = (cfg.direction.receives_from_phone() && pw_play_child.is_some())
            || (cfg.direction.sends_to_phone() && pw_record_child.is_some());

        {
            let mut rt = self.runtime.lock().await;
            rt.shutdown_tx = Some(shutdown_tx);
            rt.rx_task = Some(rx_task);
            rt.tx_task = tx_task;
            rt.pw_play_child = pw_play_child;
            rt.pw_record_child = pw_record_child;
            rt.loaded_modules = loaded_modules.clone();
            rt.previous_default_sink = previous_default_sink;
        }

        {
            let mut st = self.state.write().await;
            st.config = cfg;
            st.tools = tools;
            st.lifecycle = if pipewire_ready {
                ModuleState::Active
            } else {
                ModuleState::Degraded
            };
            st.last_error = if pipewire_ready {
                None
            } else {
                Some("PipeWire pw-play/pw-record unavailable; UDP bridge running without audio sink".to_string())
            };
            st.metrics.loaded_pulse_modules = loaded_modules;
            st.metrics.started_at = Some(Utc::now());
            st.metrics.rx_packets = 0;
            st.metrics.tx_packets = 0;
            st.metrics.rx_bytes = 0;
            st.metrics.tx_bytes = 0;
        }

        if let Some(ctx) = ctx {
            let _ = ctx
                .event_tx
                .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        }

        Ok(())
    }

    fn build_control_envelope(
        ctx: &ModuleContext,
        action: &str,
        cfg: &AudioBridgeConfig,
    ) -> Envelope {
        Envelope::new(
            ModuleId::M08AudioBridge,
            ctx.local_device.device_id.clone(),
            Payload::AudioBridgeControl {
                action: action.to_string(),
                direction: cfg.direction.as_str().to_string(),
                sample_rate: cfg.sample_rate,
                channels: cfg.channels,
                udp_port: cfg.udp_port,
            },
        )
    }
}

#[async_trait]
impl RoasdModule for AudioBridgeModule {
    fn id(&self) -> ModuleId {
        ModuleId::M08AudioBridge
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        {
            let mut st = self.state.write().await;
            st.tools = Self::probe_tools();
            st.lifecycle = ModuleState::Ready;
        }
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        info!("M08 AudioBridgeModule ready (UDP port {})", ports::AUDIO_BRIDGE_UDP);
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        self.stop_bridge_internal().await;
        let mut st = self.state.write().await;
        st.lifecycle = ModuleState::Inactive;
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::AudioBridgeControl {
                action,
                direction,
                sample_rate,
                channels,
                udp_port,
            } => {
                let (current_cfg, lifecycle) = {
                    let st = self.state.read().await;
                    (st.config.clone(), st.lifecycle)
                };
                let mut cfg = current_cfg.clone();
                if !direction.trim().is_empty() {
                    cfg.direction = AudioDirection::parse(direction)?;
                }
                if *sample_rate > 0 {
                    cfg.sample_rate = (*sample_rate).clamp(16_000, 96_000);
                }
                if *channels > 0 {
                    cfg.channels = (*channels).clamp(1, 2);
                }
                if *udp_port > 0 {
                    cfg.udp_port = *udp_port;
                }

                // Never echo AudioBridgeControl back to Android (avoids double-restart loop).
                match action.as_str() {
                    "start" => {
                        let same_running = matches!(
                            lifecycle,
                            ModuleState::Active | ModuleState::Degraded
                        ) && current_cfg.direction == cfg.direction
                            && current_cfg.sample_rate == cfg.sample_rate
                            && current_cfg.channels == cfg.channels
                            && current_cfg.udp_port == cfg.udp_port;
                        if !same_running {
                            self.start_bridge_internal(cfg, Some(ctx)).await?;
                        } else {
                            debug!("M08 ignoring redundant start from phone with identical direction");
                        }
                        Ok(None)
                    }
                    "stop" => {
                        self.stop_bridge_internal().await;
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(None)
                    }
                    other => {
                        debug!(action = other, "M08 ignoring unknown audio bridge action from phone");
                        Ok(None)
                    }
                }
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let dir_label = match st.config.direction {
            AudioDirection::PhoneToPcMic => "Telefon mikrofonu",
            AudioDirection::PcToPhoneSpeaker => "Telefon hoparlörü",
            AudioDirection::Duplex => "Çift yönlü ses",
        };
        let summary = match st.lifecycle {
            ModuleState::Active => format!("{dir_label} etkin"),
            ModuleState::Degraded => "Ses köprüsü kısıtlı modda".to_string(),
            ModuleState::Ready => "Ses köprüsü hazır".to_string(),
            ModuleState::Inactive => "Kapalı".to_string(),
            ModuleState::Error => st
                .last_error
                .clone()
                .unwrap_or_else(|| "Ses köprüsü hatası".to_string()),
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: st.lifecycle,
            enabled: st.enabled,
            summary,
            metrics: serde_json::json!({
                "config": st.config,
                "tools": st.tools,
                "metrics": st.metrics,
            }),
        }
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "start" => {
                let mut cfg = self.state.read().await.config.clone();
                if let Some(dir) = params.get("direction").and_then(|v| v.as_str()) {
                    cfg.direction = AudioDirection::parse(dir)?;
                }
                if let Some(sr) = params.get("sample_rate").and_then(|v| v.as_u64()) {
                    cfg.sample_rate = (sr as u32).clamp(16_000, 96_000);
                }
                if let Some(ch) = params.get("channels").and_then(|v| v.as_u64()) {
                    cfg.channels = (ch as u8).clamp(1, 2);
                }
                if let Some(port) = params.get("udp_port").and_then(|v| v.as_u64()) {
                    cfg.udp_port = port as u16;
                }
                if let Some(peer_str) = params.get("peer_addr").and_then(|v| v.as_str()) {
                    if let Ok(addr) = peer_str.parse::<SocketAddr>() {
                        self.state.write().await.peer_addr = Some(addr);
                    }
                }
                self.start_bridge_internal(cfg.clone(), Some(ctx)).await?;
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "start", &cfg));
                Ok(serde_json::json!({ "ok": true, "config": cfg }))
            }
            "stop" => {
                self.stop_bridge_internal().await;
                let cfg = self.state.read().await.config.clone();
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "stop", &cfg));
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(serde_json::json!({ "ok": true }))
            }
            "set_direction" => {
                let dir_str = params
                    .get("direction")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| {
                        ProtoError::Module("set_direction requires `direction`".to_string())
                    })?;
                let dir = AudioDirection::parse(dir_str)?;
                let mut cfg = self.state.read().await.config.clone();
                cfg.direction = dir;
                let was_active = matches!(
                    self.state.read().await.lifecycle,
                    ModuleState::Active | ModuleState::Degraded
                );
                if was_active {
                    self.start_bridge_internal(cfg.clone(), Some(ctx)).await?;
                    let _ = ctx
                        .outbound_tx
                        .send(Self::build_control_envelope(ctx, "start", &cfg));
                } else {
                    self.state.write().await.config = cfg.clone();
                }
                Ok(serde_json::json!({ "ok": true, "direction": cfg.direction.as_str() }))
            }
            "probe_pipewire" => {
                let tools = Self::probe_tools();
                self.state.write().await.tools = tools.clone();
                Ok(serde_json::to_value(tools)?)
            }
            "status" => Ok(serde_json::to_value(self.status().await)?),
            other => Err(ProtoError::Module(format!(
                "unknown M08 audio bridge UI action: {other}"
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audio_direction_and_frame_size_calculations() {
        assert_eq!(
            AudioDirection::parse("phone_to_pc_mic").unwrap(),
            AudioDirection::PhoneToPcMic
        );
        assert_eq!(
            AudioDirection::parse("pc_to_phone_speaker").unwrap(),
            AudioDirection::PcToPhoneSpeaker
        );
        assert!(AudioDirection::Duplex.receives_from_phone());
        assert!(AudioDirection::Duplex.sends_to_phone());

        let cfg = AudioBridgeConfig::default();
        // 48000 Hz * 20 ms = 960 samples * 2 ch * 2 bytes = 3840 bytes
        assert_eq!(cfg.pcm_frame_bytes(), 3840);
    }

    #[test]
    fn rau1_header_encode_and_strip_matches_android() {
        let hdr = encode_rau1_header(42, 48_000, 2, 0);
        assert_eq!(&hdr[0..4], b"RAU1");
        assert_eq!(u32::from_be_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]), 42);
        assert_eq!(u16::from_be_bytes([hdr[8], hdr[9]]), 48_000);
        assert_eq!(hdr[10], 2);
        assert_eq!(hdr[11], 0);

        let mut pkt = hdr.to_vec();
        pkt.extend_from_slice(&[1, 2, 3, 4]);
        assert_eq!(strip_rau1_header(&pkt), &[1, 2, 3, 4]);
        // 0-byte punch packet strips cleanly to empty slice
        assert!(strip_rau1_header(&hdr).is_empty());
        // Legacy raw PCM passes through untouched
        assert_eq!(strip_rau1_header(&[9, 8, 7, 6]), &[9, 8, 7, 6]);
    }
}
