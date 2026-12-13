//! Module 07: S24 FE Virtual Webcam -> Fedora `v4l2loopback` (`/dev/video10`).
//!
//! Receives MJPEG or H.264 video packets on UDP port 47895 (`ports::WEBCAM_STREAM_UDP`) from
//! Samsung Galaxy S24 FE Camera2/CameraX and feeds them into a Fedora `v4l2loopback` virtual
//! video device compatible with PipeWire, OBS, Chrome, and Firefox WebRTC. Supports lens switching
//! (`back_wide`, `back_ultrawide`, `front`) and torch toggling.

use std::path::Path;
use std::process::Stdio;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    ports, DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload,
    ProtoError, ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncWriteExt;
use tokio::net::UdpSocket;
use tokio::process::{Child, Command};
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{info, warn};

use crate::m06_screen_mirror::command_in_path;

/// Default Fedora `v4l2loopback` device node.
pub const DEFAULT_V4L2_DEVICE: &str = "/dev/video10";

/// Supported Samsung Galaxy S24 FE camera lenses.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WebcamLens {
    BackWide,
    BackUltrawide,
    Front,
}

impl WebcamLens {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::BackWide => "back_wide",
            Self::BackUltrawide => "back_ultrawide",
            Self::Front => "front",
        }
    }

    pub fn parse(value: &str) -> Result<Self, ProtoError> {
        match value.trim().to_ascii_lowercase().as_str() {
            "back_wide" | "wide" | "back" => Ok(Self::BackWide),
            "back_ultrawide" | "ultrawide" | "ultra_wide" => Ok(Self::BackUltrawide),
            "front" | "selfie" => Ok(Self::Front),
            other => Err(ProtoError::Module(format!("unsupported webcam lens: {other}"))),
        }
    }
}

/// Active virtual webcam configuration.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebcamConfig {
    pub device_path: String,
    pub lens: WebcamLens,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub udp_port: u16,
    pub torch_enabled: bool,
}

impl Default for WebcamConfig {
    fn default() -> Self {
        Self {
            device_path: DEFAULT_V4L2_DEVICE.to_string(),
            lens: WebcamLens::BackWide,
            width: 1280,
            height: 720,
            fps: 30,
            udp_port: ports::WEBCAM_STREAM_UDP,
            torch_enabled: false,
        }
    }
}

/// Diagnostic snapshot for Fedora `v4l2loopback` and PipeWire webcam readiness.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct V4l2Diagnostics {
    pub device_path: String,
    pub device_exists: bool,
    pub kernel_module_loaded: bool,
    pub ffmpeg_available: bool,
    pub pipewire_available: bool,
    pub modprobe_command: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct WebcamMetrics {
    packets_received: u64,
    frames_written: u64,
    bytes_received: u64,
    active_peer: Option<String>,
    v4l2_pipe_active: bool,
    started_at: Option<DateTime<Utc>>,
    last_frame_at: Option<DateTime<Utc>>,
}

struct WebcamState {
    enabled: bool,
    lifecycle: ModuleState,
    config: WebcamConfig,
    diagnostics: V4l2Diagnostics,
    metrics: WebcamMetrics,
    last_error: Option<String>,
}

struct WebcamRuntime {
    shutdown_tx: Option<watch::Sender<bool>>,
    receiver_task: Option<JoinHandle<()>>,
    ffmpeg_child: Option<Child>,
}

/// Module M07: Virtual Webcam (`VirtualWebcamModule`).
pub struct VirtualWebcamModule {
    state: Arc<RwLock<WebcamState>>,
    runtime: Arc<Mutex<WebcamRuntime>>,
}

impl Default for VirtualWebcamModule {
    fn default() -> Self {
        Self::new()
    }
}

impl VirtualWebcamModule {
    pub fn new() -> Self {
        let config = WebcamConfig::default();
        let diagnostics = Self::probe_v4l2_loopback(&config.device_path);
        Self {
            state: Arc::new(RwLock::new(WebcamState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                config,
                diagnostics,
                metrics: WebcamMetrics::default(),
                last_error: None,
            })),
            runtime: Arc::new(Mutex::new(WebcamRuntime {
                shutdown_tx: None,
                receiver_task: None,
                ffmpeg_child: None,
            })),
        }
    }

    /// Inspect Fedora `/proc/modules`, `/dev/videoN`, `ffmpeg`, and PipeWire availability.
    pub fn probe_v4l2_loopback(device_path: &str) -> V4l2Diagnostics {
        let video_nr = device_path
            .strip_prefix("/dev/video")
            .and_then(|n| n.parse::<u32>().ok())
            .unwrap_or(10);

        let kernel_module_loaded = std::fs::read_to_string("/proc/modules")
            .map(|content| {
                content
                    .lines()
                    .any(|line| line.split_whitespace().next() == Some("v4l2loopback"))
            })
            .unwrap_or(false);

        let device_exists = Path::new(device_path).exists();
        let ffmpeg_available = command_in_path("ffmpeg");
        let pipewire_available = command_in_path("pw-cli") || command_in_path("wpctl");

        let modprobe_command = format!(
            "sudo modprobe v4l2loopback devices=1 video_nr={video_nr} card_label=\"Roasd S24 FE Camera\" exclusive_caps=1"
        );

        V4l2Diagnostics {
            device_path: device_path.to_string(),
            device_exists,
            kernel_module_loaded,
            ffmpeg_available,
            pipewire_available,
            modprobe_command,
        }
    }

    /// Detect whether a UDP packet begins or ends a JPEG frame or carries an Annex-B H.264 NAL.
    fn is_frame_boundary(packet: &[u8]) -> bool {
        if packet.len() >= 2 {
            // JPEG EOI marker (0xFF 0xD9) at the tail of packet
            let tail = &packet[packet.len() - 2..];
            if tail == [0xFF, 0xD9] {
                return true;
            }
            // JPEG SOI marker (0xFF 0xD8) for single-packet frames
            if packet[0] == 0xFF && packet[1] == 0xD8 {
                return true;
            }
        }
        packet.len() >= 4 && packet[0] == 0x00 && packet[1] == 0x00 && packet[2] == 0x00 && packet[3] == 0x01
    }

    async fn stop_stream_internal(&self) {
        let mut rt = self.runtime.lock().await;
        if let Some(tx) = rt.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        if let Some(handle) = rt.receiver_task.take() {
            handle.abort();
        }
        if let Some(mut child) = rt.ffmpeg_child.take() {
            let _ = child.kill().await;
        }

        let mut st = self.state.write().await;
        st.metrics.v4l2_pipe_active = false;
        st.metrics.active_peer = None;
        if st.lifecycle == ModuleState::Active || st.lifecycle == ModuleState::Degraded {
            st.lifecycle = ModuleState::Ready;
        }
    }

    async fn start_stream_internal(
        &self,
        cfg: WebcamConfig,
        ctx: Option<&ModuleContext>,
    ) -> ProtoResult<()> {
        self.stop_stream_internal().await;

        let diagnostics = Self::probe_v4l2_loopback(&cfg.device_path);
        let bind_addr = format!("0.0.0.0:{}", cfg.udp_port);
        let socket = UdpSocket::bind(&bind_addr).await.map_err(|e| {
            ProtoError::Module(format!("failed to bind webcam UDP socket {bind_addr}: {e}"))
        })?;

        let mut ffmpeg_child = None;
        let mut ffmpeg_stdin = None;
        let mut v4l2_pipe_active = false;

        if diagnostics.device_exists && diagnostics.ffmpeg_available {
            let scale_filter = format!("scale={}:{}", cfg.width, cfg.height);
            let fps_str = cfg.fps.to_string();
            match Command::new("ffmpeg")
                .args([
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-f",
                    "mjpeg",
                    "-framerate",
                    &fps_str,
                    "-i",
                    "pipe:0",
                    "-vf",
                    &scale_filter,
                    "-pix_fmt",
                    "yuv420p",
                    "-f",
                    "v4l2",
                    &cfg.device_path,
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(mut child) => {
                    ffmpeg_stdin = child.stdin.take();
                    ffmpeg_child = Some(child);
                    v4l2_pipe_active = ffmpeg_stdin.is_some();
                    info!(device = %cfg.device_path, "M07 ffmpeg -> v4l2loopback sink attached");
                }
                Err(err) => {
                    warn!(error = %err, "M07 failed to spawn ffmpeg sink; running UDP ingest only");
                }
            }
        } else {
            warn!(
                device = %cfg.device_path,
                device_exists = diagnostics.device_exists,
                kernel_module_loaded = diagnostics.kernel_module_loaded,
                hint = %diagnostics.modprobe_command,
                "M07 v4l2loopback device or ffmpeg unavailable; running UDP ingest in degraded mode"
            );
        }

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state_ref = Arc::clone(&self.state);

        let receiver_task = tokio::spawn(async move {
            let mut buf = vec![0u8; 65_535];
            let mut pipe = ffmpeg_stdin;
            info!(%bind_addr, "M07 virtual webcam UDP receiver started");
            loop {
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    recv = socket.recv_from(&mut buf) => {
                        match recv {
                            Ok((n, peer)) if n > 0 => {
                                let packet = &buf[..n];
                                if let Some(ref mut stdin) = pipe {
                                    if let Err(err) = stdin.write_all(packet).await {
                                        warn!(error = %err, "M07 v4l2 ffmpeg pipe closed");
                                        pipe = None;
                                        let mut st = state_ref.write().await;
                                        st.metrics.v4l2_pipe_active = false;
                                        st.lifecycle = ModuleState::Degraded;
                                    }
                                }
                                let frame_tick = u64::from(Self::is_frame_boundary(packet));
                                let mut st = state_ref.write().await;
                                st.metrics.packets_received += 1;
                                st.metrics.bytes_received += n as u64;
                                st.metrics.frames_written += frame_tick;
                                st.metrics.active_peer = Some(peer.to_string());
                                st.metrics.last_frame_at = Some(Utc::now());
                            }
                            Ok(_) => {}
                            Err(err) => {
                                warn!(error = %err, "M07 UDP recv error");
                                break;
                            }
                        }
                    }
                }
            }
            info!("M07 virtual webcam UDP receiver stopped");
        });

        {
            let mut rt = self.runtime.lock().await;
            rt.shutdown_tx = Some(shutdown_tx);
            rt.receiver_task = Some(receiver_task);
            rt.ffmpeg_child = ffmpeg_child;
        }

        {
            let mut st = self.state.write().await;
            st.config = cfg;
            st.diagnostics = diagnostics.clone();
            st.lifecycle = if v4l2_pipe_active {
                ModuleState::Active
            } else {
                ModuleState::Degraded
            };
            st.last_error = if v4l2_pipe_active {
                None
            } else {
                Some(format!(
                    "v4l2loopback unavailable; run: {}",
                    diagnostics.modprobe_command
                ))
            };
            st.metrics.v4l2_pipe_active = v4l2_pipe_active;
            st.metrics.started_at = Some(Utc::now());
            st.metrics.packets_received = 0;
            st.metrics.frames_written = 0;
            st.metrics.bytes_received = 0;
        }

        if let Some(ctx) = ctx {
            let _ = ctx
                .event_tx
                .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        }

        Ok(())
    }

    fn build_control_envelope(ctx: &ModuleContext, action: &str, cfg: &WebcamConfig) -> Envelope {
        Envelope::new(
            ModuleId::M07VirtualWebcam,
            ctx.local_device.device_id.clone(),
            Payload::WebcamControl {
                action: action.to_string(),
                lens: cfg.lens.as_str().to_string(),
                width: cfg.width,
                height: cfg.height,
                fps: cfg.fps,
                udp_port: cfg.udp_port,
            },
        )
    }
}

#[async_trait]
impl RoasdModule for VirtualWebcamModule {
    fn id(&self) -> ModuleId {
        ModuleId::M07VirtualWebcam
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        {
            let mut st = self.state.write().await;
            st.diagnostics = Self::probe_v4l2_loopback(&st.config.device_path);
            st.lifecycle = ModuleState::Ready;
        }
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        info!(
            "M07 VirtualWebcamModule ready (UDP port {}, device {})",
            ports::WEBCAM_STREAM_UDP,
            DEFAULT_V4L2_DEVICE
        );
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        self.stop_stream_internal().await;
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
            Payload::WebcamControl {
                action,
                lens,
                width,
                height,
                fps,
                udp_port,
            } => {
                let mut cfg = self.state.read().await.config.clone();
                if !lens.trim().is_empty() {
                    cfg.lens = WebcamLens::parse(lens)?;
                }
                if *width > 0 {
                    cfg.width = (*width).clamp(320, 3840);
                }
                if *height > 0 {
                    cfg.height = (*height).clamp(240, 2160);
                }
                if *fps > 0 {
                    cfg.fps = (*fps).clamp(10, 60);
                }
                if *udp_port > 0 {
                    cfg.udp_port = *udp_port;
                }

                match action.as_str() {
                    "start" => {
                        self.start_stream_internal(cfg.clone(), Some(ctx)).await?;
                        Ok(Some(Self::build_control_envelope(ctx, "start", &cfg)))
                    }
                    "stop" => {
                        self.stop_stream_internal().await;
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(Some(Self::build_control_envelope(ctx, "stop", &cfg)))
                    }
                    "switch_lens" => {
                        {
                            let mut st = self.state.write().await;
                            st.config.lens = cfg.lens;
                        }
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(Some(Self::build_control_envelope(ctx, "switch_lens", &cfg)))
                    }
                    "torch" => {
                        {
                            let mut st = self.state.write().await;
                            st.config.torch_enabled = !st.config.torch_enabled;
                        }
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(Some(Self::build_control_envelope(ctx, "torch", &cfg)))
                    }
                    other => Err(ProtoError::Module(format!(
                        "unsupported webcam action: {other}"
                    ))),
                }
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let summary = match st.lifecycle {
            ModuleState::Active => format!(
                "Streaming {} {}x{}@{}fps -> {} (torch={})",
                st.config.lens.as_str(),
                st.config.width,
                st.config.height,
                st.config.fps,
                st.config.device_path,
                if st.config.torch_enabled { "on" } else { "off" }
            ),
            ModuleState::Degraded => format!(
                "UDP:{} receiving (v4l2loopback not attached to {})",
                st.config.udp_port, st.config.device_path
            ),
            ModuleState::Ready => format!(
                "Ready ({}, v4l2loopback={})",
                st.config.device_path,
                if st.diagnostics.device_exists {
                    "present"
                } else {
                    "missing"
                }
            ),
            ModuleState::Inactive => "Inactive".to_string(),
            ModuleState::Error => st
                .last_error
                .clone()
                .unwrap_or_else(|| "Webcam error".to_string()),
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
                "diagnostics": st.diagnostics,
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
                if let Some(lens) = params.get("lens").and_then(|v| v.as_str()) {
                    cfg.lens = WebcamLens::parse(lens)?;
                }
                if let Some(w) = params.get("width").and_then(|v| v.as_u64()) {
                    cfg.width = (w as u32).clamp(320, 3840);
                }
                if let Some(h) = params.get("height").and_then(|v| v.as_u64()) {
                    cfg.height = (h as u32).clamp(240, 2160);
                }
                if let Some(fps) = params.get("fps").and_then(|v| v.as_u64()) {
                    cfg.fps = (fps as u32).clamp(10, 60);
                }
                if let Some(port) = params.get("udp_port").and_then(|v| v.as_u64()) {
                    cfg.udp_port = port as u16;
                }
                if let Some(dev) = params.get("device_path").and_then(|v| v.as_str()) {
                    if !dev.trim().is_empty() {
                        cfg.device_path = dev.trim().to_string();
                    }
                }
                self.start_stream_internal(cfg.clone(), Some(ctx)).await?;
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "start", &cfg));
                Ok(serde_json::json!({ "ok": true, "config": cfg }))
            }
            "stop" => {
                self.stop_stream_internal().await;
                let cfg = self.state.read().await.config.clone();
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "stop", &cfg));
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(serde_json::json!({ "ok": true }))
            }
            "switch_lens" => {
                let lens_str = params
                    .get("lens")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("switch_lens requires `lens`".to_string()))?;
                let lens = WebcamLens::parse(lens_str)?;
                let cfg = {
                    let mut st = self.state.write().await;
                    st.config.lens = lens;
                    st.config.clone()
                };
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "switch_lens", &cfg));
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(serde_json::json!({ "ok": true, "lens": lens.as_str() }))
            }
            "toggle_torch" | "torch" => {
                let explicit = params.get("enabled").and_then(|v| v.as_bool());
                let cfg = {
                    let mut st = self.state.write().await;
                    st.config.torch_enabled = explicit.unwrap_or(!st.config.torch_enabled);
                    st.config.clone()
                };
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "torch", &cfg));
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(serde_json::json!({ "ok": true, "torch_enabled": cfg.torch_enabled }))
            }
            "check_v4l2" => {
                let device_path = self.state.read().await.config.device_path.clone();
                let diag = Self::probe_v4l2_loopback(&device_path);
                self.state.write().await.diagnostics = diag.clone();
                Ok(serde_json::to_value(diag)?)
            }
            "status" => Ok(serde_json::to_value(self.status().await)?),
            other => Err(ProtoError::Module(format!(
                "unknown M07 webcam UI action: {other}"
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lens_parsing_accepts_s24_fe_lenses() {
        assert_eq!(WebcamLens::parse("back_wide").unwrap(), WebcamLens::BackWide);
        assert_eq!(
            WebcamLens::parse("back_ultrawide").unwrap(),
            WebcamLens::BackUltrawide
        );
        assert_eq!(WebcamLens::parse("front").unwrap(), WebcamLens::Front);
        assert!(WebcamLens::parse("telephoto_invalid").is_err());
    }

    #[test]
    fn v4l2_modprobe_command_uses_video_number() {
        let diag = VirtualWebcamModule::probe_v4l2_loopback("/dev/video10");
        assert!(diag.modprobe_command.contains("video_nr=10"));
        assert!(diag.modprobe_command.contains("exclusive_caps=1"));
    }
}
