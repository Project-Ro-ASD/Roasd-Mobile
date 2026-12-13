//! Module 06: Low-Latency Screen & Single-App Mirroring (DeX-like virtual display).
//!
//! Orchestrates full-screen and single-app virtual display mirroring from Samsung Galaxy S24 FE
//! over TCP port 47894 (`ports::SCREEN_STREAM_TCP`) and/or an ADB `scrcpy` bridge with
//! configurable resolution, FPS, bitrate, and Android package launch.

use std::path::Path;
use std::process::Stdio;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    ports, DaemonEvent, Envelope, FrameKind, ModuleContext, ModuleId, ModuleState, ModuleStatus,
    Payload, ProtoError, ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncReadExt;
use tokio::net::TcpListener;
use tokio::process::{Child, Command};
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

/// Configuration for M06 screen and single-app mirroring sessions.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ScreenMirrorConfig {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub stream_port: u16,
    pub package_name: Option<String>,
    pub use_scrcpy_bridge: bool,
}

impl Default for ScreenMirrorConfig {
    fn default() -> Self {
        Self {
            width: 1920,
            height: 1080,
            fps: 60,
            bitrate_kbps: 8000,
            stream_port: ports::SCREEN_STREAM_TCP,
            package_name: None,
            use_scrcpy_bridge: true,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct ScreenMirrorMetrics {
    frames_received: u64,
    bytes_received: u64,
    active_peer: Option<String>,
    scrcpy_pid: Option<u32>,
    scrcpy_available: bool,
    adb_available: bool,
    started_at: Option<DateTime<Utc>>,
    last_frame_at: Option<DateTime<Utc>>,
}

struct ScreenMirrorState {
    enabled: bool,
    lifecycle: ModuleState,
    config: ScreenMirrorConfig,
    metrics: ScreenMirrorMetrics,
    last_error: Option<String>,
}

struct ScreenMirrorRuntime {
    shutdown_tx: Option<watch::Sender<bool>>,
    listener_task: Option<JoinHandle<()>>,
    scrcpy_child: Option<Child>,
}

/// Module M06: Low-Latency Screen & Single-App Mirroring (`ScreenMirrorModule`).
pub struct ScreenMirrorModule {
    state: Arc<RwLock<ScreenMirrorState>>,
    runtime: Arc<Mutex<ScreenMirrorRuntime>>,
}

impl Default for ScreenMirrorModule {
    fn default() -> Self {
        Self::new()
    }
}

impl ScreenMirrorModule {
    pub fn new() -> Self {
        let scrcpy_available = command_in_path("scrcpy");
        let adb_available = command_in_path("adb");
        Self {
            state: Arc::new(RwLock::new(ScreenMirrorState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                config: ScreenMirrorConfig::default(),
                metrics: ScreenMirrorMetrics {
                    scrcpy_available,
                    adb_available,
                    ..Default::default()
                },
                last_error: None,
            })),
            runtime: Arc::new(Mutex::new(ScreenMirrorRuntime {
                shutdown_tx: None,
                listener_task: None,
                scrcpy_child: None,
            })),
        }
    }

    /// Build `scrcpy` CLI arguments for full-screen or single-app DeX-like virtual display mode.
    pub fn build_scrcpy_args(cfg: &ScreenMirrorConfig) -> Vec<String> {
        let width = cfg.width.clamp(320, 3840);
        let height = cfg.height.clamp(240, 2160);
        let fps = cfg.fps.clamp(15, 120);
        let bitrate = cfg.bitrate_kbps.clamp(500, 50_000);

        let mut args = vec![
            format!("--max-fps={fps}"),
            format!("--video-bit-rate={bitrate}K"),
            "--no-audio".to_string(),
        ];

        if let Some(ref pkg) = cfg.package_name {
            let clean_pkg = pkg.trim();
            if !clean_pkg.is_empty() {
                args.push(format!("--new-display={width}x{height}"));
                args.push(format!("--start-app={clean_pkg}"));
                args.push(format!("--window-title=Roasd DeX: {clean_pkg}"));
                return args;
            }
        }

        let max_dim = width.max(height);
        args.push(format!("--max-size={max_dim}"));
        args.push("--window-title=Roasd S24 FE Screen Mirror".to_string());
        args
    }

    /// Count Annex-B H.264/H.265 NAL start codes or Roasd binary video frame headers in a chunk.
    fn count_video_units(buf: &[u8]) -> u64 {
        if buf.len() >= 5 && buf[4] == FrameKind::BinaryVideoPacket as u8 {
            return 1;
        }
        let mut count = 0u64;
        let mut i = 0usize;
        while i + 3 < buf.len() {
            if buf[i] == 0x00 && buf[i + 1] == 0x00 && buf[i + 2] == 0x01 {
                count += 1;
                i += 3;
            } else if i + 4 < buf.len()
                && buf[i] == 0x00
                && buf[i + 1] == 0x00
                && buf[i + 2] == 0x00
                && buf[i + 3] == 0x01
            {
                count += 1;
                i += 4;
            } else {
                i += 1;
            }
        }
        count
    }

    async fn stop_session_internal(&self) {
        let mut rt = self.runtime.lock().await;
        if let Some(tx) = rt.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        if let Some(handle) = rt.listener_task.take() {
            handle.abort();
            let _ = handle.await;
        }
        if let Some(mut child) = rt.scrcpy_child.take() {
            let _ = child.kill().await;
            let _ = child.wait().await;
        }

        let mut st = self.state.write().await;
        st.metrics.active_peer = None;
        st.metrics.scrcpy_pid = None;
        if st.lifecycle == ModuleState::Active || st.lifecycle == ModuleState::Degraded {
            st.lifecycle = ModuleState::Ready;
        }
    }

    async fn start_session_internal(
        &self,
        cfg: ScreenMirrorConfig,
        ctx: Option<&ModuleContext>,
    ) -> ProtoResult<()> {
        self.stop_session_internal().await;

        let bind_addr = format!("0.0.0.0:{}", cfg.stream_port);
        let listener = TcpListener::bind(&bind_addr).await.map_err(|e| {
            ProtoError::Module(format!("failed to bind screen stream TCP {bind_addr}: {e}"))
        })?;

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state_ref = Arc::clone(&self.state);

        let listener_task = tokio::spawn(async move {
            info!(%bind_addr, "M06 screen mirror TCP stream listener started");
            loop {
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    accepted = listener.accept() => {
                        match accepted {
                            Ok((mut socket, peer_addr)) => {
                                info!(%peer_addr, "M06 video stream peer connected");
                                {
                                    let mut st = state_ref.write().await;
                                    st.metrics.active_peer = Some(peer_addr.to_string());
                                }
                                let mut buf = vec![0u8; 64 * 1024];
                                loop {
                                    tokio::select! {
                                        changed = shutdown_rx.changed() => {
                                            if changed.is_err() || *shutdown_rx.borrow() {
                                                break;
                                            }
                                        }
                                        read_res = socket.read(&mut buf) => {
                                            match read_res {
                                                Ok(0) => {
                                                    debug!(%peer_addr, "M06 video stream peer closed");
                                                    break;
                                                }
                                                Ok(n) => {
                                                    let units = Self::count_video_units(&buf[..n]).max(1);
                                                    let mut st = state_ref.write().await;
                                                    st.metrics.bytes_received += n as u64;
                                                    st.metrics.frames_received += units;
                                                    st.metrics.last_frame_at = Some(Utc::now());
                                                }
                                                Err(err) => {
                                                    warn!(%peer_addr, error = %err, "M06 video stream read error");
                                                    break;
                                                }
                                            }
                                        }
                                    }
                                }
                                let mut st = state_ref.write().await;
                                st.metrics.active_peer = None;
                            }
                            Err(err) => {
                                warn!(error = %err, "M06 TCP accept failed");
                                break;
                            }
                        }
                    }
                }
            }
            info!("M06 screen mirror TCP stream listener stopped");
        });

        let mut scrcpy_child = None;
        let mut scrcpy_pid = None;
        let scrcpy_available = command_in_path("scrcpy");
        if cfg.use_scrcpy_bridge && scrcpy_available {
            let args = Self::build_scrcpy_args(&cfg);
            match Command::new("scrcpy")
                .args(&args)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(child) => {
                    scrcpy_pid = child.id();
                    info!(?scrcpy_pid, ?args, "M06 spawned scrcpy bridge");
                    scrcpy_child = Some(child);
                }
                Err(err) => {
                    warn!(error = %err, "M06 failed to spawn scrcpy; continuing with TCP stream listener");
                }
            }
        }

        {
            let mut rt = self.runtime.lock().await;
            rt.shutdown_tx = Some(shutdown_tx);
            rt.listener_task = Some(listener_task);
            rt.scrcpy_child = scrcpy_child;
        }

        {
            let mut st = self.state.write().await;
            st.config = cfg.clone();
            st.lifecycle = ModuleState::Active;
            st.last_error = None;
            st.metrics.scrcpy_available = scrcpy_available;
            st.metrics.adb_available = command_in_path("adb");
            st.metrics.scrcpy_pid = scrcpy_pid;
            st.metrics.started_at = Some(Utc::now());
            st.metrics.frames_received = 0;
            st.metrics.bytes_received = 0;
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
        cfg: &ScreenMirrorConfig,
    ) -> Envelope {
        Envelope::new(
            ModuleId::M06ScreenMirror,
            ctx.local_device.device_id.clone(),
            Payload::ScreenMirrorControl {
                action: action.to_string(),
                package_name: cfg.package_name.clone(),
                width: cfg.width,
                height: cfg.height,
                fps: cfg.fps,
                bitrate_kbps: cfg.bitrate_kbps,
                stream_port: cfg.stream_port,
            },
        )
    }
}

#[async_trait]
impl RoasdModule for ScreenMirrorModule {
    fn id(&self) -> ModuleId {
        ModuleId::M06ScreenMirror
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        {
            let mut st = self.state.write().await;
            st.lifecycle = ModuleState::Ready;
            st.metrics.scrcpy_available = command_in_path("scrcpy");
            st.metrics.adb_available = command_in_path("adb");
        }
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        info!("M06 ScreenMirrorModule ready (TCP port {})", ports::SCREEN_STREAM_TCP);
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        self.stop_session_internal().await;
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
            Payload::ScreenMirrorControl {
                action,
                package_name,
                width,
                height,
                fps,
                bitrate_kbps,
                stream_port,
            } => {
                let mut cfg = self.state.read().await.config.clone();
                if *width > 0 {
                    cfg.width = (*width).clamp(320, 3840);
                }
                if *height > 0 {
                    cfg.height = (*height).clamp(240, 2160);
                }
                if *fps > 0 {
                    cfg.fps = (*fps).clamp(15, 120);
                }
                if *bitrate_kbps > 0 {
                    cfg.bitrate_kbps = (*bitrate_kbps).clamp(500, 50_000);
                }
                if *stream_port > 0 {
                    cfg.stream_port = *stream_port;
                }
                cfg.package_name = package_name.clone();

                match action.as_str() {
                    "start" | "launch_app" => {
                        self.start_session_internal(cfg.clone(), Some(ctx)).await?;
                        Ok(Some(Self::build_control_envelope(ctx, action, &cfg)))
                    }
                    "resize" => {
                        let was_active = self.state.read().await.lifecycle == ModuleState::Active;
                        if was_active {
                            self.start_session_internal(cfg.clone(), Some(ctx)).await?;
                        } else {
                            self.state.write().await.config = cfg.clone();
                        }
                        Ok(Some(Self::build_control_envelope(ctx, "resize", &cfg)))
                    }
                    "stop" => {
                        self.stop_session_internal().await;
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(Some(Self::build_control_envelope(ctx, "stop", &cfg)))
                    }
                    other => Err(ProtoError::Module(format!(
                        "unsupported screen mirror action: {other}"
                    ))),
                }
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let mode = match &st.config.package_name {
            Some(pkg) => format!("Uygulama yansıtma ({pkg})"),
            None => "Tam ekran yansıtma".to_string(),
        };
        let summary = match st.lifecycle {
            ModuleState::Active => format!(
                "{mode} • {}x{} {} fps",
                st.config.width, st.config.height, st.config.fps
            ),
            ModuleState::Ready => "Ekran yansıtma hazır".to_string(),
            ModuleState::Inactive => "Kapalı".to_string(),
            ModuleState::Degraded => st
                .last_error
                .clone()
                .unwrap_or_else(|| "Kısıtlı modda çalışıyor".to_string()),
            ModuleState::Error => st
                .last_error
                .clone()
                .unwrap_or_else(|| "Ekran yansıtma hatası".to_string()),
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
            "start" | "launch_app" | "resize" => {
                let mut cfg = self.state.read().await.config.clone();
                if let Some(w) = params.get("width").and_then(|v| v.as_u64()) {
                    cfg.width = (w as u32).clamp(320, 3840);
                }
                if let Some(h) = params.get("height").and_then(|v| v.as_u64()) {
                    cfg.height = (h as u32).clamp(240, 2160);
                }
                if let Some(fps) = params.get("fps").and_then(|v| v.as_u64()) {
                    cfg.fps = (fps as u32).clamp(15, 120);
                }
                if let Some(br) = params.get("bitrate_kbps").and_then(|v| v.as_u64()) {
                    cfg.bitrate_kbps = (br as u32).clamp(500, 50_000);
                }
                if let Some(port) = params.get("stream_port").and_then(|v| v.as_u64()) {
                    cfg.stream_port = port as u16;
                }
                if let Some(use_scrcpy) = params.get("use_scrcpy_bridge").and_then(|v| v.as_bool()) {
                    cfg.use_scrcpy_bridge = use_scrcpy;
                }
                if action == "launch_app" {
                    let pkg = params
                        .get("package_name")
                        .and_then(|v| v.as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string)
                        .ok_or_else(|| {
                            ProtoError::Module(
                                "launch_app requires non-empty `package_name`".to_string(),
                            )
                        })?;
                    cfg.package_name = Some(pkg);
                } else if let Some(pkg) = params.get("package_name") {
                    cfg.package_name = pkg
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string);
                }

                self.start_session_internal(cfg.clone(), Some(ctx)).await?;
                let env = Self::build_control_envelope(ctx, action, &cfg);
                let _ = ctx.outbound_tx.send(env);

                Ok(serde_json::json!({
                    "ok": true,
                    "action": action,
                    "config": cfg,
                    "scrcpy_args": Self::build_scrcpy_args(&cfg),
                }))
            }
            "stop" => {
                self.stop_session_internal().await;
                let cfg = self.state.read().await.config.clone();
                let _ = ctx
                    .outbound_tx
                    .send(Self::build_control_envelope(ctx, "stop", &cfg));
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(serde_json::json!({ "ok": true, "action": "stop" }))
            }
            "scrcpy_command" => {
                let st = self.state.read().await;
                Ok(serde_json::json!({
                    "binary": "scrcpy",
                    "available": st.metrics.scrcpy_available,
                    "adb_available": st.metrics.adb_available,
                    "args": Self::build_scrcpy_args(&st.config),
                }))
            }
            "status" => Ok(serde_json::to_value(self.status().await)?),
            other => Err(ProtoError::Module(format!(
                "unknown M06 screen mirror UI action: {other}"
            ))),
        }
    }
}

pub(crate) fn command_in_path(binary: &str) -> bool {
    let Some(paths) = std::env::var_os("PATH") else {
        return false;
    };
    std::env::split_paths(&paths).any(|dir| {
        let candidate = dir.join(binary);
        candidate.is_file() || Path::new(&format!("{}.exe", candidate.display())).is_file()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scrcpy_args_support_fullscreen_and_dex_single_app() {
        let full = ScreenMirrorConfig::default();
        let full_args = ScreenMirrorModule::build_scrcpy_args(&full);
        assert!(full_args.iter().any(|a| a == "--max-fps=60"));
        assert!(full_args.iter().any(|a| a == "--video-bit-rate=8000K"));
        assert!(full_args.iter().any(|a| a == "--max-size=1920"));
        assert!(!full_args.iter().any(|a| a.starts_with("--start-app=")));

        let dex = ScreenMirrorConfig {
            width: 1600,
            height: 900,
            fps: 60,
            bitrate_kbps: 10000,
            package_name: Some("com.whatsapp".to_string()),
            ..Default::default()
        };
        let dex_args = ScreenMirrorModule::build_scrcpy_args(&dex);
        assert!(dex_args.iter().any(|a| a == "--new-display=1600x900"));
        assert!(dex_args.iter().any(|a| a == "--start-app=com.whatsapp"));
    }
}
