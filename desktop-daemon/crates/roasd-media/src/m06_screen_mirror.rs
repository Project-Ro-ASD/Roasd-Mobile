//! Module 06: Low-Latency Screen & Single-App Mirroring (DeX-like virtual display).
//!
//! Orchestrates full-screen and single-app virtual display mirroring from Samsung Galaxy S24 FE
//! over TCP port 47894 (`ports::SCREEN_STREAM_TCP`). The Android companion
//! (`ScreenMirrorController.kt`) streams a hardware-encoded H.264/H.265 elementary stream using
//! the Roasd `RSM1` framing:
//!
//! - 9-byte session header: `b"RSM1"` + `width: u16 BE` + `height: u16 BE` + `codec_id: u8`
//!   (`0` = H.264, `1` = H.265)
//! - Repeated frames: `len: u32 BE` + `pts_us: u64 BE` + `flags: u8` + `nal_bytes[len]`
//!
//! The daemon strips the framing and pipes the raw Annex-B NAL bytes straight into a low-latency
//! `ffplay` window on the Fedora desktop. An ADB `scrcpy` bridge is only used when `scrcpy` is
//! installed AND an ADB device is actually online.

use std::net::SocketAddr;
use std::path::Path;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    ports, DaemonEvent, Envelope, FrameKind, ModuleContext, ModuleId, ModuleState, ModuleStatus,
    Payload, ProtoError, ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::process::{Child, ChildStdin, Command};
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

use crate::run_cmd_output_timeout;

/// Magic prefix of the Android `RSM1` screen stream session header.
pub const RSM1_MAGIC: &[u8; 4] = b"RSM1";
/// Size of the `RSM1` session header (magic + width + height + codec).
pub const RSM1_SESSION_HEADER_LEN: usize = 9;
/// Size of each per-frame header (`len` + `pts_us` + `flags`).
pub const RSM1_FRAME_HEADER_LEN: usize = 13;
/// Upper bound for a single encoded access unit (protects against corrupted framing).
const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;
/// Native `ffplay` viewer window title.
pub const MIRROR_WINDOW_TITLE: &str = "Roasd Ekran Yansıtma";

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

/// Parsed `RSM1` session header.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Rsm1SessionHeader {
    pub width: u16,
    pub height: u16,
    pub codec_id: u8,
}

impl Rsm1SessionHeader {
    /// Parse the 9-byte `RSM1` header; returns `None` when the magic does not match.
    pub fn parse(buf: &[u8]) -> Option<Self> {
        if buf.len() < RSM1_SESSION_HEADER_LEN || &buf[..4] != RSM1_MAGIC {
            return None;
        }
        Some(Self {
            width: u16::from_be_bytes([buf[4], buf[5]]),
            height: u16::from_be_bytes([buf[6], buf[7]]),
            codec_id: buf[8],
        })
    }

    /// `ffplay -f` demuxer name for this session's codec.
    pub fn ffplay_format(&self) -> &'static str {
        if self.codec_id == 1 {
            "hevc"
        } else {
            "h264"
        }
    }
}

/// Parsed `RSM1` per-frame header.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Rsm1FrameHeader {
    pub len: u32,
    pub pts_us: u64,
    pub flags: u8,
}

impl Rsm1FrameHeader {
    pub fn parse(buf: &[u8; RSM1_FRAME_HEADER_LEN]) -> Self {
        Self {
            len: u32::from_be_bytes([buf[0], buf[1], buf[2], buf[3]]),
            pts_us: u64::from_be_bytes([
                buf[4], buf[5], buf[6], buf[7], buf[8], buf[9], buf[10], buf[11],
            ]),
            flags: buf[12],
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct ScreenMirrorMetrics {
    frames_received: u64,
    bytes_received: u64,
    active_peer: Option<String>,
    scrcpy_pid: Option<u32>,
    scrcpy_active: bool,
    scrcpy_available: bool,
    adb_available: bool,
    adb_device_online: bool,
    ffplay_available: bool,
    ffplay_pid: Option<u32>,
    viewer_active: bool,
    stream_framing: Option<String>,
    stream_codec: Option<String>,
    stream_width: Option<u16>,
    stream_height: Option<u16>,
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

/// Aborts the wrapped task when dropped (used so per-connection viewer tasks never outlive the
/// listener task, which guarantees the `ffplay` child gets killed via `kill_on_drop`).
struct AbortOnDrop(JoinHandle<()>);

impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        self.0.abort();
    }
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
        let ffplay_available = command_in_path("ffplay");
        Self {
            state: Arc::new(RwLock::new(ScreenMirrorState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                config: ScreenMirrorConfig::default(),
                metrics: ScreenMirrorMetrics {
                    scrcpy_available,
                    adb_available,
                    ffplay_available,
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

    /// Build low-latency `ffplay` arguments for a raw Annex-B elementary stream on stdin.
    pub fn build_ffplay_args(format: &str) -> Vec<String> {
        let fmt = if format == "hevc" { "hevc" } else { "h264" };
        [
            "-hide_banner",
            "-loglevel",
            "error",
            "-fflags",
            "nobuffer",
            "-flags",
            "low_delay",
            "-framedrop",
            "-sync",
            "ext",
            "-window_title",
            MIRROR_WINDOW_TITLE,
            "-f",
            fmt,
            "-i",
            "pipe:0",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect()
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
        drop(rt);

        let mut st = self.state.write().await;
        st.metrics.active_peer = None;
        st.metrics.scrcpy_pid = None;
        st.metrics.scrcpy_active = false;
        st.metrics.ffplay_pid = None;
        st.metrics.viewer_active = false;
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

        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let state_ref = Arc::clone(&self.state);

        let listener_task = tokio::spawn(async move {
            info!(%bind_addr, "M06 screen mirror TCP stream listener started");
            let mut accept_shutdown = shutdown_rx.clone();
            let mut current_conn: Option<AbortOnDrop> = None;
            loop {
                tokio::select! {
                    changed = accept_shutdown.changed() => {
                        if changed.is_err() || *accept_shutdown.borrow() {
                            break;
                        }
                    }
                    accepted = listener.accept() => {
                        match accepted {
                            Ok((socket, peer_addr)) => {
                                info!(%peer_addr, "M06 video stream peer connected");
                                // Single-viewer policy: drop any previous connection task
                                // (dropping the guard aborts the task and kills its ffplay).
                                drop(current_conn.take());
                                let conn_state = Arc::clone(&state_ref);
                                let conn_shutdown = shutdown_rx.clone();
                                let handle = tokio::spawn(handle_stream_connection(
                                    socket,
                                    peer_addr,
                                    conn_state,
                                    conn_shutdown,
                                ));
                                current_conn = Some(AbortOnDrop(handle));
                            }
                            Err(err) => {
                                warn!(error = %err, "M06 TCP accept failed");
                                tokio::time::sleep(Duration::from_millis(200)).await;
                            }
                        }
                    }
                }
            }
            drop(current_conn);
            info!("M06 screen mirror TCP stream listener stopped");
        });

        let scrcpy_available = command_in_path("scrcpy");
        let adb_available = command_in_path("adb");
        let adb_device_online = if adb_available {
            adb_device_online().await
        } else {
            false
        };

        let mut scrcpy_child = None;
        let mut scrcpy_pid = None;
        if cfg.use_scrcpy_bridge && scrcpy_available && adb_device_online {
            let args = Self::build_scrcpy_args(&cfg);
            match Command::new("scrcpy")
                .args(&args)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(mut child) => {
                    // Verify scrcpy did not exit immediately (no device auth, etc.) before
                    // reporting it as active.
                    tokio::time::sleep(Duration::from_millis(400)).await;
                    match child.try_wait() {
                        Ok(None) => {
                            scrcpy_pid = child.id();
                            info!(?scrcpy_pid, ?args, "M06 spawned scrcpy ADB bridge");
                            scrcpy_child = Some(child);
                        }
                        Ok(Some(status)) => {
                            warn!(%status, "M06 scrcpy exited immediately; using native TCP + ffplay");
                        }
                        Err(err) => {
                            warn!(error = %err, "M06 scrcpy state unknown; using native TCP + ffplay");
                        }
                    }
                }
                Err(err) => {
                    warn!(error = %err, "M06 failed to spawn scrcpy; using native TCP + ffplay");
                }
            }
        } else if cfg.use_scrcpy_bridge {
            debug!(
                scrcpy_available,
                adb_device_online,
                "M06 scrcpy bridge skipped; native TCP :{} + ffplay preferred",
                cfg.stream_port
            );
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
            st.metrics.adb_available = adb_available;
            st.metrics.adb_device_online = adb_device_online;
            st.metrics.ffplay_available = command_in_path("ffplay");
            st.metrics.scrcpy_pid = scrcpy_pid;
            st.metrics.scrcpy_active = scrcpy_pid.is_some();
            st.metrics.started_at = Some(Utc::now());
            st.metrics.frames_received = 0;
            st.metrics.bytes_received = 0;
            st.metrics.stream_framing = None;
            st.metrics.stream_codec = None;
            st.metrics.stream_width = None;
            st.metrics.stream_height = None;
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

    fn apply_ui_params(cfg: &mut ScreenMirrorConfig, params: &serde_json::Value) {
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
            if (1024..=65535).contains(&port) {
                cfg.stream_port = port as u16;
            }
        }
        if let Some(use_scrcpy) = params.get("use_scrcpy_bridge").and_then(|v| v.as_bool()) {
            cfg.use_scrcpy_bridge = use_scrcpy;
        }
        if let Some(mode) = params.get("mode").and_then(|v| v.as_str()) {
            if matches!(
                mode.trim().to_ascii_lowercase().as_str(),
                "fullscreen" | "full" | "full_screen" | "screen"
            ) {
                cfg.package_name = None;
            }
        }
        if let Some(pkg) = params.get("package_name") {
            cfg.package_name = pkg
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string);
        }
    }
}

/// Wait until the shutdown flag flips to `true` (or the sender is dropped).
async fn wait_for_shutdown(rx: &mut watch::Receiver<bool>) {
    loop {
        if *rx.borrow() {
            return;
        }
        if rx.changed().await.is_err() {
            return;
        }
    }
}

/// Returns `true` when `adb devices` lists at least one device in the `device` state.
async fn adb_device_online() -> bool {
    match run_cmd_output_timeout("adb", ["devices"], 2500).await {
        Some(out) if out.status.success() => {
            parse_adb_devices_online(&String::from_utf8_lossy(&out.stdout))
        }
        _ => false,
    }
}

/// Pure parser for `adb devices` output.
pub fn parse_adb_devices_online(output: &str) -> bool {
    output
        .lines()
        .skip_while(|l| !l.starts_with("List of devices"))
        .skip(1)
        .any(|line| {
            let mut parts = line.split_whitespace();
            matches!((parts.next(), parts.next()), (Some(_), Some("device")))
        })
}

/// Spawn the native low-latency `ffplay` viewer reading an Annex-B stream from stdin.
async fn spawn_ffplay_viewer(
    format: &str,
    state_ref: &Arc<RwLock<ScreenMirrorState>>,
) -> (Option<Child>, Option<ChildStdin>) {
    if !command_in_path("ffplay") {
        warn!("M06 ffplay not found on PATH; stream will be received without a desktop window");
        let mut st = state_ref.write().await;
        st.metrics.ffplay_available = false;
        st.last_error = Some("ffplay bulunamadı (sudo dnf install ffmpeg)".to_string());
        return (None, None);
    }
    let args = ScreenMirrorModule::build_ffplay_args(format);
    match Command::new("ffplay")
        .args(&args)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
    {
        Ok(mut child) => {
            let stdin = child.stdin.take();
            let pid = child.id();
            info!(?pid, format, "M06 spawned native ffplay mirror window");
            let mut st = state_ref.write().await;
            st.metrics.ffplay_available = true;
            st.metrics.ffplay_pid = pid;
            st.metrics.viewer_active = stdin.is_some();
            (Some(child), stdin)
        }
        Err(err) => {
            warn!(error = %err, "M06 failed to spawn ffplay viewer");
            let mut st = state_ref.write().await;
            st.last_error = Some(format!("ffplay başlatılamadı: {err}"));
            (None, None)
        }
    }
}

/// Write bytes to the viewer; on broken pipe (window closed) detach the viewer and keep draining.
async fn write_to_viewer(
    stdin: &mut Option<ChildStdin>,
    data: &[u8],
    state_ref: &Arc<RwLock<ScreenMirrorState>>,
) {
    if data.is_empty() {
        return;
    }
    if let Some(pipe) = stdin.as_mut() {
        if let Err(err) = pipe.write_all(data).await {
            debug!(error = %err, "M06 ffplay stdin closed (viewer window closed?)");
            *stdin = None;
            let mut st = state_ref.write().await;
            st.metrics.viewer_active = false;
            st.metrics.ffplay_pid = None;
        }
    }
}

async fn pump_stream(
    socket: &mut TcpStream,
    state_ref: &Arc<RwLock<ScreenMirrorState>>,
    player: &mut Option<Child>,
    stdin: &mut Option<ChildStdin>,
) -> std::io::Result<()> {
    let mut magic = [0u8; 4];
    socket.read_exact(&mut magic).await?;

    if &magic == RSM1_MAGIC {
        let mut rest = [0u8; RSM1_SESSION_HEADER_LEN - 4];
        socket.read_exact(&mut rest).await?;
        let mut full = [0u8; RSM1_SESSION_HEADER_LEN];
        full[..4].copy_from_slice(&magic);
        full[4..].copy_from_slice(&rest);
        let header = Rsm1SessionHeader::parse(&full).ok_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::InvalidData, "invalid RSM1 header")
        })?;
        let format = header.ffplay_format();
        info!(
            width = header.width,
            height = header.height,
            codec = format,
            "M06 RSM1 screen stream session started"
        );
        {
            let mut st = state_ref.write().await;
            st.metrics.stream_framing = Some("rsm1".to_string());
            st.metrics.stream_codec = Some(format.to_string());
            st.metrics.stream_width = Some(header.width);
            st.metrics.stream_height = Some(header.height);
            st.metrics.bytes_received += RSM1_SESSION_HEADER_LEN as u64;
        }
        let (child, pipe) = spawn_ffplay_viewer(format, state_ref).await;
        *player = child;
        *stdin = pipe;

        let mut frame_hdr = [0u8; RSM1_FRAME_HEADER_LEN];
        let mut payload: Vec<u8> = Vec::with_capacity(256 * 1024);
        loop {
            match socket.read_exact(&mut frame_hdr).await {
                Ok(_) => {}
                Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(()),
                Err(e) => return Err(e),
            }
            let fh = Rsm1FrameHeader::parse(&frame_hdr);
            let len = fh.len as usize;
            if len > MAX_FRAME_BYTES {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    format!("RSM1 frame too large: {len} bytes"),
                ));
            }
            payload.resize(len, 0);
            socket.read_exact(&mut payload).await?;
            write_to_viewer(stdin, &payload, state_ref).await;

            let mut st = state_ref.write().await;
            st.metrics.frames_received += 1;
            st.metrics.bytes_received += (RSM1_FRAME_HEADER_LEN + len) as u64;
            st.metrics.last_frame_at = Some(Utc::now());
        }
    } else {
        // Legacy / raw Annex-B stream: pipe bytes straight through.
        info!("M06 stream has no RSM1 header; piping raw H.264 Annex-B bytes");
        {
            let mut st = state_ref.write().await;
            st.metrics.stream_framing = Some("raw".to_string());
            st.metrics.stream_codec = Some("h264".to_string());
        }
        let (child, pipe) = spawn_ffplay_viewer("h264", state_ref).await;
        *player = child;
        *stdin = pipe;
        write_to_viewer(stdin, &magic, state_ref).await;

        let mut buf = vec![0u8; 64 * 1024];
        loop {
            let n = socket.read(&mut buf).await?;
            if n == 0 {
                return Ok(());
            }
            write_to_viewer(stdin, &buf[..n], state_ref).await;
            let units = ScreenMirrorModule::count_video_units(&buf[..n]).max(1);
            let mut st = state_ref.write().await;
            st.metrics.bytes_received += n as u64;
            st.metrics.frames_received += units;
            st.metrics.last_frame_at = Some(Utc::now());
        }
    }
}

async fn handle_stream_connection(
    mut socket: TcpStream,
    peer_addr: SocketAddr,
    state_ref: Arc<RwLock<ScreenMirrorState>>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let _ = socket.set_nodelay(true);
    {
        let mut st = state_ref.write().await;
        st.metrics.active_peer = Some(peer_addr.to_string());
    }

    let mut player: Option<Child> = None;
    let mut stdin: Option<ChildStdin> = None;

    let outcome = tokio::select! {
        _ = wait_for_shutdown(&mut shutdown_rx) => Ok(()),
        res = pump_stream(&mut socket, &state_ref, &mut player, &mut stdin) => res,
    };
    match outcome {
        Ok(()) => debug!(%peer_addr, "M06 video stream peer closed"),
        Err(err) => warn!(%peer_addr, error = %err, "M06 video stream ended with error"),
    }

    // Close the viewer cleanly: drop stdin first, then kill ffplay.
    drop(stdin);
    if let Some(mut child) = player.take() {
        let _ = child.kill().await;
        let _ = child.wait().await;
    }

    let mut st = state_ref.write().await;
    st.metrics.active_peer = None;
    st.metrics.ffplay_pid = None;
    st.metrics.viewer_active = false;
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
            st.metrics.ffplay_available = command_in_path("ffplay");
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
                let (mut cfg, lifecycle) = {
                    let st = self.state.read().await;
                    (st.config.clone(), st.lifecycle)
                };
                let current_port = cfg.stream_port;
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

                // Envelopes here originate from the phone: never echo them back (Android
                // re-handles `launch_app`/`stop` and would loop), and never tear down an
                // already-active listener (that would kill the running TCP stream).
                match action.as_str() {
                    "start" | "launch_app" => {
                        let already_listening =
                            lifecycle == ModuleState::Active && current_port == cfg.stream_port;
                        if already_listening {
                            self.state.write().await.config = cfg;
                        } else {
                            self.start_session_internal(cfg, Some(ctx)).await?;
                        }
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(None)
                    }
                    "resize" => {
                        self.state.write().await.config = cfg;
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(None)
                    }
                    "stop" => {
                        self.stop_session_internal().await;
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(None)
                    }
                    other => {
                        debug!(action = other, "M06 ignoring unknown screen mirror action from phone");
                        Ok(None)
                    }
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
            ModuleState::Active => {
                if st.metrics.viewer_active {
                    let (w, h) = (
                        st.metrics.stream_width.map(u32::from).unwrap_or(st.config.width),
                        st.metrics.stream_height.map(u32::from).unwrap_or(st.config.height),
                    );
                    format!("{mode} • canlı {w}x{h} {} fps", st.config.fps)
                } else if st.metrics.scrcpy_active {
                    format!("{mode} • scrcpy (ADB) etkin")
                } else {
                    format!("{mode} • telefon bağlantısı bekleniyor")
                }
            }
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
                "last_error": st.last_error,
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
            "start" | "launch_app" | "resize" | "set_mode" => {
                let (current, lifecycle) = {
                    let st = self.state.read().await;
                    (st.config.clone(), st.lifecycle)
                };
                let mut cfg = current.clone();
                Self::apply_ui_params(&mut cfg, &params);
                let is_active = lifecycle == ModuleState::Active;

                if action == "launch_app" && cfg.package_name.is_none() {
                    return Ok(serde_json::json!({
                        "ok": false,
                        "action": action,
                        "error": "package_name_required",
                    }));
                }

                match action {
                    "resize" | "set_mode" if !is_active => {
                        // Mirroring is off: only persist the preferred config.
                        self.state.write().await.config = cfg.clone();
                        Ok(serde_json::json!({
                            "ok": true,
                            "action": action,
                            "applied": false,
                            "saved": true,
                            "config": cfg,
                        }))
                    }
                    "resize" | "set_mode" => {
                        // Active: only rebind the listener when the port actually changed;
                        // otherwise keep the live TCP stream and ask the phone to re-encode.
                        if cfg.stream_port != current.stream_port {
                            self.start_session_internal(cfg.clone(), Some(ctx)).await?;
                        } else {
                            self.state.write().await.config = cfg.clone();
                        }
                        let wire_action = if action == "set_mode" && cfg.package_name.is_some() {
                            "launch_app"
                        } else {
                            "resize"
                        };
                        let _ = ctx
                            .outbound_tx
                            .send(Self::build_control_envelope(ctx, wire_action, &cfg));
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        Ok(serde_json::json!({
                            "ok": true,
                            "action": action,
                            "applied": true,
                            "config": cfg,
                        }))
                    }
                    _ => {
                        let already_listening =
                            is_active && cfg.stream_port == current.stream_port;
                        if already_listening {
                            self.state.write().await.config = cfg.clone();
                        } else {
                            self.start_session_internal(cfg.clone(), Some(ctx)).await?;
                        }
                        let env = Self::build_control_envelope(ctx, action, &cfg);
                        let _ = ctx.outbound_tx.send(env);
                        let _ = ctx
                            .event_tx
                            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                        let st = self.state.read().await;
                        Ok(serde_json::json!({
                            "ok": true,
                            "action": action,
                            "config": cfg,
                            "transport": if st.metrics.scrcpy_active { "scrcpy" } else { "native_tcp_ffplay" },
                            "scrcpy_active": st.metrics.scrcpy_active,
                            "ffplay_available": st.metrics.ffplay_available,
                            "scrcpy_args": Self::build_scrcpy_args(&cfg),
                        }))
                    }
                }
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
                    "adb_device_online": st.metrics.adb_device_online,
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

    #[test]
    fn parses_rsm1_session_and_frame_headers() {
        let mut hdr = Vec::new();
        hdr.extend_from_slice(b"RSM1");
        hdr.extend_from_slice(&1080u16.to_be_bytes());
        hdr.extend_from_slice(&2340u16.to_be_bytes());
        hdr.push(1);
        let parsed = Rsm1SessionHeader::parse(&hdr).expect("valid RSM1 header");
        assert_eq!(parsed.width, 1080);
        assert_eq!(parsed.height, 2340);
        assert_eq!(parsed.ffplay_format(), "hevc");
        assert!(Rsm1SessionHeader::parse(b"\x00\x00\x00\x01gxxxx").is_none());

        let mut fh = [0u8; RSM1_FRAME_HEADER_LEN];
        fh[..4].copy_from_slice(&4096u32.to_be_bytes());
        fh[4..12].copy_from_slice(&123_456u64.to_be_bytes());
        fh[12] = 1;
        let frame = Rsm1FrameHeader::parse(&fh);
        assert_eq!(frame.len, 4096);
        assert_eq!(frame.pts_us, 123_456);
        assert_eq!(frame.flags, 1);

        let args = ScreenMirrorModule::build_ffplay_args("h264");
        assert!(args.windows(2).any(|w| w[0] == "-f" && w[1] == "h264"));
        assert!(args.iter().any(|a| a == MIRROR_WINDOW_TITLE));
    }

    #[test]
    fn adb_devices_parser_requires_online_device() {
        assert!(!parse_adb_devices_online("List of devices attached\n\n"));
        assert!(!parse_adb_devices_online(
            "List of devices attached\nR5CX123\tunauthorized\n"
        ));
        assert!(parse_adb_devices_online(
            "* daemon started *\nList of devices attached\nR5CX123\tdevice\n"
        ));
    }

    #[tokio::test]
    async fn rsm1_stream_pump_strips_framing() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let sender = tokio::spawn(async move {
            let mut s = TcpStream::connect(addr).await.unwrap();
            let mut data = Vec::new();
            data.extend_from_slice(b"RSM1");
            data.extend_from_slice(&720u16.to_be_bytes());
            data.extend_from_slice(&1280u16.to_be_bytes());
            data.push(0);
            for i in 0..3u8 {
                let nal = [0u8, 0, 0, 1, 0x65, i];
                data.extend_from_slice(&(nal.len() as u32).to_be_bytes());
                data.extend_from_slice(&(i as u64 * 16_000).to_be_bytes());
                data.push(0);
                data.extend_from_slice(&nal);
            }
            s.write_all(&data).await.unwrap();
        });
        let (mut sock, _) = listener.accept().await.unwrap();
        let module = ScreenMirrorModule::new();
        let state = Arc::clone(&module.state);
        let mut player = None;
        let mut stdin = None;
        // ffplay may or may not exist on the test host; framing must be consumed either way.
        let res = pump_stream(&mut sock, &state, &mut player, &mut stdin).await;
        assert!(res.is_ok());
        if let Some(mut c) = player {
            let _ = c.kill().await;
        }
        sender.await.unwrap();
        let st = state.read().await;
        assert_eq!(st.metrics.frames_received, 3);
        assert_eq!(st.metrics.stream_width, Some(720));
        assert_eq!(st.metrics.stream_codec.as_deref(), Some("h264"));
    }
}
