//! Module 11: Customizable Touch Macro Deck & Live Fedora System Monitor.
//!
//! Persists a customizable grid of [`MacroButton`] definitions as JSON in the XDG config
//! directory, validates and executes safe shortcut/media/system/application macros without shell
//! interpolation, and broadcasts live Fedora telemetry (`Payload::SystemStats`: CPU%, RAM, Disk,
//! CPU temperature, uptime) via `sysinfo` every 2 seconds while active.

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use directories::ProjectDirs;
use roasd_proto::envelope::MacroButton;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use sysinfo::{Components, Disks, System};
use tokio::process::Command;
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{info, warn};

use crate::m06_screen_mirror::command_in_path;
use crate::m10_wayland_input::{CompositeWaylandBackend, WaylandInputBackend};
use crate::{notify_desktop, run_cmd_output_timeout, run_cmd_status_timeout, spawn_detached};

/// Default polling/broadcast interval for live system stats when active.
pub const STATS_INTERVAL_SECS: u64 = 2;

/// Parsed and validated safe action for a Macro Deck button.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MacroAction {
    Shortcut(String),
    MediaControl(String),
    SystemAction(String),
    Exec { program: String, args: Vec<String> },
}

/// Snapshot of Fedora host telemetry mirrored to `Payload::SystemStats`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct SystemStatsSnapshot {
    pub cpu_percent: f32,
    pub ram_used_mb: u64,
    pub ram_total_mb: u64,
    pub disk_used_gb: f32,
    pub disk_total_gb: f32,
    pub cpu_temp_c: Option<f32>,
    #[serde(default)]
    pub gpu_temp_c: Option<f32>,
    pub uptime_secs: u64,
    pub sampled_at: Option<DateTime<Utc>>,
}

impl SystemStatsSnapshot {
    pub fn into_payload(&self) -> Payload {
        Payload::SystemStats {
            cpu_percent: self.cpu_percent,
            ram_used_mb: self.ram_used_mb,
            ram_total_mb: self.ram_total_mb,
            disk_used_gb: self.disk_used_gb,
            disk_total_gb: self.disk_total_gb,
            cpu_temp_c: self.cpu_temp_c,
            uptime_secs: self.uptime_secs,
        }
    }
}

/// Persisted on-disk Macro Deck layout format.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PersistedMacroDeck {
    pub version: u8,
    pub buttons: Vec<MacroButton>,
}

/// Default 3×2 Fedora Macro Deck layout shipped out of the box.
pub fn default_macro_buttons() -> Vec<MacroButton> {
    vec![
        MacroButton {
            id: "lock_screen".to_string(),
            label: "Lock Screen".to_string(),
            icon: "lock".to_string(),
            color: "#ef4444".to_string(),
            command: "system:lock".to_string(),
            row: 0,
            col: 0,
        },
        MacroButton {
            id: "mute_mic".to_string(),
            label: "Mute Mic".to_string(),
            icon: "mic_off".to_string(),
            color: "#f97316".to_string(),
            command: "media:mute_mic".to_string(),
            row: 0,
            col: 1,
        },
        MacroButton {
            id: "screenshot".to_string(),
            label: "Screenshot".to_string(),
            icon: "screenshot".to_string(),
            color: "#3b82f6".to_string(),
            command: "system:screenshot".to_string(),
            row: 0,
            col: 2,
        },
        MacroButton {
            id: "play_pause".to_string(),
            label: "Play / Pause".to_string(),
            icon: "play_pause".to_string(),
            color: "#10b981".to_string(),
            command: "media:play_pause".to_string(),
            row: 1,
            col: 0,
        },
        MacroButton {
            id: "terminal".to_string(),
            label: "Terminal".to_string(),
            icon: "terminal".to_string(),
            color: "#8b5cf6".to_string(),
            command: "shortcut:Ctrl+Alt+t".to_string(),
            row: 1,
            col: 1,
        },
        MacroButton {
            id: "vol_up".to_string(),
            label: "Vol +5%".to_string(),
            icon: "volume_up".to_string(),
            color: "#06b6d4".to_string(),
            command: "media:vol_up".to_string(),
            row: 1,
            col: 2,
        },
    ]
}

/// Validate and parse a Macro Deck button command string, rejecting shell injection patterns.
pub fn parse_safe_macro_command(command: &str) -> Result<MacroAction, String> {
    let trimmed = command.trim();
    if trimmed.is_empty() {
        return Err("macro command cannot be empty".to_string());
    }
    if trimmed.len() > 512 {
        return Err("macro command exceeds 512 character limit".to_string());
    }

    const FORBIDDEN_CHARS: [char; 10] = [';', '&', '|', '`', '$', '>', '<', '\n', '\r', '\0'];
    if trimmed.chars().any(|c| FORBIDDEN_CHARS.contains(&c)) {
        return Err("macro command contains forbidden shell metacharacters".to_string());
    }

    if let Some(combo) = trimmed.strip_prefix("shortcut:") {
        let c = combo.trim();
        if c.is_empty() {
            return Err("shortcut macro requires a key combo".to_string());
        }
        return Ok(MacroAction::Shortcut(c.to_string()));
    }

    if let Some(media) = trimmed.strip_prefix("media:") {
        let m = media.trim().to_ascii_lowercase();
        match m.as_str() {
            "play_pause" | "next" | "prev" | "mute_mic" | "mute_audio" | "vol_up" | "vol_down" => {
                return Ok(MacroAction::MediaControl(m));
            }
            _ => return Err(format!("unsupported media macro: {m}")),
        }
    }

    if let Some(sys_act) = trimmed.strip_prefix("system:") {
        let s = sys_act.trim().to_ascii_lowercase();
        match s.as_str() {
            "lock" | "screenshot" | "suspend" | "terminal" | "files" => {
                return Ok(MacroAction::SystemAction(s))
            }
            _ => return Err(format!("unsupported system macro: {s}")),
        }
    }

    let raw_exec = trimmed.strip_prefix("app:").unwrap_or(trimmed).trim();
    let mut parts = raw_exec.split_whitespace();
    let program = parts
        .next()
        .ok_or_else(|| "missing program name".to_string())?;

    let base_name = Path::new(program)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(program)
        .to_ascii_lowercase();

    const BLOCKED_BINARIES: [&str; 12] = [
        "sh", "bash", "zsh", "fish", "dash", "ksh", "csh", "rm", "dd", "mkfs", "sudo", "su",
    ];
    if BLOCKED_BINARIES.contains(&base_name.as_str()) {
        return Err(format!("program `{program}` is blocked for macro safety"));
    }

    let args: Vec<String> = parts.map(ToString::to_string).collect();
    Ok(MacroAction::Exec {
        program: program.to_string(),
        args,
    })
}

/// Collect a live Fedora host snapshot using `sysinfo` 0.32 APIs.
pub fn collect_system_stats(
    sys: &mut System,
    disks: &mut Disks,
    components: &mut Components,
) -> SystemStatsSnapshot {
    sys.refresh_cpu_usage();
    sys.refresh_memory();
    disks.refresh();
    components.refresh();

    let cpu_percent = sys.global_cpu_usage();
    let ram_used_mb = sys.used_memory() / (1024 * 1024);
    let ram_total_mb = sys.total_memory() / (1024 * 1024);
    let uptime_secs = System::uptime();

    // Deduplicate by block device name so Fedora Btrfs subvolumes (/, /home) aren't double-counted.
    let mut seen_devices = HashSet::new();
    let mut total_disk_bytes = 0u64;
    let mut used_disk_bytes = 0u64;

    for disk in disks.list() {
        let dev_key = disk.name().to_os_string();
        if !seen_devices.insert(dev_key) {
            continue;
        }
        let total = disk.total_space();
        let avail = disk.available_space();
        total_disk_bytes = total_disk_bytes.saturating_add(total);
        used_disk_bytes = used_disk_bytes.saturating_add(total.saturating_sub(avail));
    }

    let gb = 1024.0_f64 * 1024.0 * 1024.0;
    let disk_total_gb = (total_disk_bytes as f64 / gb) as f32;
    let disk_used_gb = (used_disk_bytes as f64 / gb) as f32;

    let cpu_temp_c = select_cpu_temperature(components);
    let gpu_temp_c = select_gpu_temperature(components);

    SystemStatsSnapshot {
        cpu_percent,
        ram_used_mb,
        ram_total_mb,
        disk_used_gb,
        disk_total_gb,
        cpu_temp_c,
        gpu_temp_c,
        uptime_secs,
        sampled_at: Some(Utc::now()),
    }
}

fn select_gpu_temperature(components: &Components) -> Option<f32> {
    for comp in components.list() {
        let temp = comp.temperature();
        if !temp.is_finite() || temp <= 0.0 || temp >= 150.0 {
            continue;
        }
        let label = comp.label().to_ascii_lowercase();
        if label.contains("gpu")
            || label.contains("amdgpu")
            || label.contains("nvidia")
            || label.contains("radeon")
            || label.contains("edge")
            || label.contains("junction")
        {
            return Some(temp);
        }
    }
    None
}

fn select_cpu_temperature(components: &Components) -> Option<f32> {
    let mut fallback: Option<f32> = None;

    for comp in components.list() {
        let temp = comp.temperature();
        if !temp.is_finite() || temp <= 0.0 || temp >= 150.0 {
            continue;
        }
        let label = comp.label().to_ascii_lowercase();
        if label.contains("tctl")
            || label.contains("package")
            || label.contains("coretemp")
            || label.contains("k10temp")
            || label.contains("cpu")
        {
            return Some(temp);
        }
        if fallback.is_none() {
            fallback = Some(temp);
        }
    }

    fallback
}

/// Serialize a Macro Deck button layout to pretty JSON.
pub fn serialize_macro_layout(buttons: &[MacroButton]) -> ProtoResult<String> {
    let persisted = PersistedMacroDeck {
        version: 1,
        buttons: buttons.to_vec(),
    };
    Ok(serde_json::to_string_pretty(&persisted)?)
}

/// Deserialize a Macro Deck button layout from JSON.
pub fn deserialize_macro_layout(json: &str) -> ProtoResult<Vec<MacroButton>> {
    let persisted: PersistedMacroDeck = serde_json::from_str(json)?;
    Ok(persisted.buttons)
}

struct MacroDeckState {
    enabled: bool,
    lifecycle: ModuleState,
    layout_path: PathBuf,
    buttons: Vec<MacroButton>,
    monitor_enabled: bool,
    latest_stats: SystemStatsSnapshot,
    macros_executed: u64,
    last_triggered_macro: Option<String>,
}

struct MacroDeckRuntime {
    shutdown_tx: Option<watch::Sender<bool>>,
    monitor_task: Option<JoinHandle<()>>,
}

/// Module M11: Customizable Macro Deck & Live Fedora System Monitor (`MacroDeckMonitorModule`).
pub struct MacroDeckMonitorModule {
    state: Arc<RwLock<MacroDeckState>>,
    runtime: Arc<Mutex<MacroDeckRuntime>>,
}

impl Default for MacroDeckMonitorModule {
    fn default() -> Self {
        Self::new()
    }
}

impl MacroDeckMonitorModule {
    pub fn new() -> Self {
        let layout_path = ProjectDirs::from("io", "roasd", "roasd-mobile")
            .map(|dirs| dirs.config_dir().join("macro_deck.json"))
            .unwrap_or_else(|| PathBuf::from("macro_deck.json"));
        Self::with_layout_path(layout_path)
    }

    pub fn with_layout_path(layout_path: PathBuf) -> Self {
        let buttons = Self::load_layout_sync(&layout_path).unwrap_or_else(default_macro_buttons);
        Self {
            state: Arc::new(RwLock::new(MacroDeckState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                layout_path,
                buttons,
                monitor_enabled: true,
                latest_stats: SystemStatsSnapshot::default(),
                macros_executed: 0,
                last_triggered_macro: None,
            })),
            runtime: Arc::new(Mutex::new(MacroDeckRuntime {
                shutdown_tx: None,
                monitor_task: None,
            })),
        }
    }

    fn load_layout_sync(path: &Path) -> Option<Vec<MacroButton>> {
        let raw = std::fs::read_to_string(path).ok()?;
        deserialize_macro_layout(&raw).ok()
    }

    async fn persist_layout(&self) -> ProtoResult<()> {
        let (path, buttons) = {
            let st = self.state.read().await;
            (st.layout_path.clone(), st.buttons.clone())
        };
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                tokio::fs::create_dir_all(parent).await?;
            }
        }
        let json = serialize_macro_layout(&buttons)?;
        tokio::fs::write(&path, json).await?;
        Ok(())
    }

    fn normalize_macro_id(macro_id: &str) -> &str {
        match macro_id.trim() {
            "media_toggle" => "play_pause",
            "lock_pc" => "lock_screen",
            other => other,
        }
    }

    async fn execute_macro_by_id(&self, macro_id: &str) -> ProtoResult<Option<String>> {
        let normalized = Self::normalize_macro_id(macro_id);
        let button_opt = {
            let st = self.state.read().await;
            st.buttons
                .iter()
                .find(|b| b.id == macro_id || b.id == normalized)
                .cloned()
        };

        let (resolved_id, action) = match button_opt {
            Some(button) => {
                let act = parse_safe_macro_command(&button.command).map_err(ProtoError::Module)?;
                (button.id, act)
            }
            None => match normalized {
                "files" => ("files".to_string(), MacroAction::SystemAction("files".to_string())),
                "terminal" => (
                    "terminal".to_string(),
                    MacroAction::SystemAction("terminal".to_string()),
                ),
                "play_pause" => (
                    "play_pause".to_string(),
                    MacroAction::MediaControl("play_pause".to_string()),
                ),
                "lock_screen" => (
                    "lock_screen".to_string(),
                    MacroAction::SystemAction("lock".to_string()),
                ),
                "screenshot" => (
                    "screenshot".to_string(),
                    MacroAction::SystemAction("screenshot".to_string()),
                ),
                "mute_mic" => (
                    "mute_mic".to_string(),
                    MacroAction::MediaControl("mute_mic".to_string()),
                ),
                "vol_up" => (
                    "vol_up".to_string(),
                    MacroAction::MediaControl("vol_up".to_string()),
                ),
                "vol_down" => (
                    "vol_down".to_string(),
                    MacroAction::MediaControl("vol_down".to_string()),
                ),
                _ => return Ok(None),
            },
        };

        let summary = Self::run_macro_action(&action).await?;

        {
            let mut st = self.state.write().await;
            st.macros_executed += 1;
            st.last_triggered_macro = Some(resolved_id.clone());
        }

        info!(macro_id = %resolved_id, summary = %summary, "M11 macro executed");
        Ok(Some(summary))
    }

    async fn mpris_dbus_command(method: &str) -> bool {
        // Discover active org.mpris.MediaPlayer2.* services via busctl --user --list or qdbus6.
        let mut services: Vec<String> = Vec::new();
        if let Some(out) = run_cmd_output_timeout("busctl", ["--user", "--list"], 2000).await {
            if out.status.success() {
                for line in String::from_utf8_lossy(&out.stdout).lines() {
                    if let Some(name) = line.split_whitespace().next() {
                        if name.starts_with("org.mpris.MediaPlayer2.") {
                            services.push(name.to_string());
                        }
                    }
                }
            }
        }
        if services.is_empty() {
            for qdbus in ["qdbus6", "qdbus-qt6", "qdbus"] {
                if let Some(out) = run_cmd_output_timeout(qdbus, Vec::<&str>::new(), 2000).await {
                    if out.status.success() {
                        for line in String::from_utf8_lossy(&out.stdout).lines() {
                            let name = line.trim();
                            if name.starts_with("org.mpris.MediaPlayer2.") {
                                services.push(name.to_string());
                            }
                        }
                        break;
                    }
                }
            }
        }
        let mut any_ok = false;
        for svc in services {
            if run_cmd_status_timeout(
                "busctl",
                [
                    "--user",
                    "call",
                    svc.as_str(),
                    "/org/mpris/MediaPlayer2",
                    "org.mpris.MediaPlayer2.Player",
                    method,
                ],
                2000,
            )
            .await
            {
                any_ok = true;
            } else {
                for qdbus in ["qdbus6", "qdbus-qt6", "qdbus"] {
                    if run_cmd_status_timeout(
                        qdbus,
                        [
                            svc.as_str(),
                            "/org/mpris/MediaPlayer2",
                            &format!("org.mpris.MediaPlayer2.Player.{method}"),
                        ],
                        2000,
                    )
                    .await
                    {
                        any_ok = true;
                        break;
                    }
                }
            }
        }
        any_ok
    }

    fn launch_terminal() -> Option<&'static str> {
        for bin in ["konsole", "ptyxis", "gnome-terminal", "alacritty"] {
            if command_in_path(bin) && spawn_detached(bin, Vec::<&str>::new()) {
                return Some(bin);
            }
        }
        None
    }

    fn launch_files() -> bool {
        let home = std::env::var("HOME").unwrap_or_else(|_| ".".to_string());
        if command_in_path("dolphin") && spawn_detached("dolphin", [home.as_str()]) {
            return true;
        }
        spawn_detached("xdg-open", [home.as_str()])
    }

    async fn run_macro_action(action: &MacroAction) -> ProtoResult<String> {
        match action {
            MacroAction::Shortcut(combo) => {
                if combo.eq_ignore_ascii_case("ctrl+alt+t") {
                    if let Some(term) = Self::launch_terminal() {
                        return Ok(format!("Terminal başlatıldı ({term})"));
                    }
                }
                if command_in_path("wtype") {
                    let args = CompositeWaylandBackend::combo_to_wtype_args(combo);
                    let _ = run_cmd_status_timeout("wtype", &args, 2000).await;
                } else {
                    let backend = CompositeWaylandBackend::detect();
                    let _ = backend.key_combo(combo).await;
                }
                Ok(format!("Kısayol gönderildi: {combo}"))
            }
            MacroAction::MediaControl(kind) => {
                match kind.as_str() {
                    "play_pause" => {
                        let ok = if command_in_path("playerctl") {
                            run_cmd_status_timeout("playerctl", ["play-pause"], 2000).await
                        } else {
                            false
                        };
                        if !ok {
                            let _ = Self::mpris_dbus_command("PlayPause").await;
                        }
                    }
                    "next" => {
                        let ok = if command_in_path("playerctl") {
                            run_cmd_status_timeout("playerctl", ["next"], 2000).await
                        } else {
                            false
                        };
                        if !ok {
                            let _ = Self::mpris_dbus_command("Next").await;
                        }
                    }
                    "prev" => {
                        let ok = if command_in_path("playerctl") {
                            run_cmd_status_timeout("playerctl", ["previous"], 2000).await
                        } else {
                            false
                        };
                        if !ok {
                            let _ = Self::mpris_dbus_command("Previous").await;
                        }
                    }
                    "mute_mic" => {
                        if command_in_path("wpctl") {
                            let _ = run_cmd_status_timeout(
                                "wpctl",
                                ["set-mute", "@DEFAULT_AUDIO_SOURCE@", "toggle"],
                                2000,
                            )
                            .await;
                        }
                        notify_desktop("Mikrofon", "Mikrofon sessize alma değiştirildi");
                    }
                    "mute_audio" => {
                        if command_in_path("wpctl") {
                            let _ = run_cmd_status_timeout(
                                "wpctl",
                                ["set-mute", "@DEFAULT_AUDIO_SINK@", "toggle"],
                                2000,
                            )
                            .await;
                        }
                        notify_desktop("Ses", "Hoparlör sessize alma değiştirildi");
                    }
                    "vol_up" => {
                        if command_in_path("wpctl") {
                            let _ = run_cmd_status_timeout(
                                "wpctl",
                                ["set-volume", "-l", "1.5", "@DEFAULT_AUDIO_SINK@", "5%+"],
                                2000,
                            )
                            .await;
                        }
                        notify_desktop("Ses Seviyesi", "Ses +%5 artırıldı");
                    }
                    "vol_down" => {
                        if command_in_path("wpctl") {
                            let _ = run_cmd_status_timeout(
                                "wpctl",
                                ["set-volume", "@DEFAULT_AUDIO_SINK@", "5%-"],
                                2000,
                            )
                            .await;
                        }
                        notify_desktop("Ses Seviyesi", "Ses -%5 azaltıldı");
                    }
                    _ => {}
                }
                Ok(format!("Medya komutu çalıştırıldı: {kind}"))
            }
            MacroAction::SystemAction(kind) => {
                match kind.as_str() {
                    "lock" => {
                        if command_in_path("loginctl") {
                            if let Ok(sid) = std::env::var("XDG_SESSION_ID") {
                                if !sid.trim().is_empty() {
                                    let _ = run_cmd_status_timeout(
                                        "loginctl",
                                        ["lock-session", sid.trim()],
                                        3000,
                                    )
                                    .await;
                                } else {
                                    let _ =
                                        run_cmd_status_timeout("loginctl", ["lock-session"], 3000)
                                            .await;
                                }
                            } else {
                                let _ = run_cmd_status_timeout("loginctl", ["lock-session"], 3000)
                                    .await;
                            }
                        }
                    }
                    "screenshot" => {
                        let launched = if command_in_path("spectacle") {
                            spawn_detached("spectacle", ["-b", "-n"])
                        } else if command_in_path("gnome-screenshot") {
                            spawn_detached("gnome-screenshot", ["-i"])
                        } else if command_in_path("grim") {
                            spawn_detached("grim", Vec::<&str>::new())
                        } else {
                            false
                        };
                        if launched {
                            notify_desktop("Ekran Görüntüsü", "Ekran görüntüsü alındı");
                        }
                    }
                    "terminal" => {
                        let _ = Self::launch_terminal();
                    }
                    "files" => {
                        let _ = Self::launch_files();
                    }
                    "suspend" => {
                        if command_in_path("systemctl") {
                            let _ = run_cmd_status_timeout("systemctl", ["suspend"], 3000).await;
                        }
                    }
                    _ => {}
                }
                Ok(format!("Sistem komutu çalıştırıldı: {kind}"))
            }
            MacroAction::Exec { program, args } => {
                if !command_in_path(program) && !Path::new(program).is_file() {
                    warn!(program, "M11 macro program not found on PATH");
                    return Ok(format!("Program bulunamadı: {program}"));
                }
                Command::new(program)
                    .args(args)
                    .stdin(Stdio::null())
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .spawn()?;
                Ok(format!("Başlatıldı: {program}"))
            }
        }
    }

    fn build_status(st: &MacroDeckState) -> ModuleStatus {
        let summary = match st.lifecycle {
            ModuleState::Active => format!(
                "{} kısayol • CPU {:.0}% • RAM {}/{} MB",
                st.buttons.len(),
                st.latest_stats.cpu_percent,
                st.latest_stats.ram_used_mb,
                st.latest_stats.ram_total_mb
            ),
            ModuleState::Ready => format!("{} kısayol hazır", st.buttons.len()),
            ModuleState::Inactive => "Kapalı".to_string(),
            ModuleState::Degraded => "Kısıtlı modda".to_string(),
            ModuleState::Error => "Kısayol hatası".to_string(),
        };

        ModuleStatus {
            id: ModuleId::M11MacroDeckMonitor,
            number: ModuleId::M11MacroDeckMonitor.number(),
            title: ModuleId::M11MacroDeckMonitor.title().to_string(),
            state: st.lifecycle,
            enabled: st.enabled,
            summary,
            metrics: serde_json::json!({
                "button_count": st.buttons.len(),
                "monitor_enabled": st.monitor_enabled,
                "macros_executed": st.macros_executed,
                "last_triggered_macro": st.last_triggered_macro,
                "cpu_percent": st.latest_stats.cpu_percent,
                "ram_used_mb": st.latest_stats.ram_used_mb,
                "ram_total_mb": st.latest_stats.ram_total_mb,
                "cpu_temp_c": st.latest_stats.cpu_temp_c,
                "gpu_temp_c": st.latest_stats.gpu_temp_c,
                "stats": st.latest_stats,
            }),
        }
    }
}

#[async_trait]
impl RoasdModule for MacroDeckMonitorModule {
    fn id(&self) -> ModuleId {
        ModuleId::M11MacroDeckMonitor
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        let _ = self.persist_layout().await;

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state_ref = Arc::clone(&self.state);
        let local_device_id = ctx.local_device.device_id.clone();
        let outbound_tx = ctx.outbound_tx.clone();
        let event_tx = ctx.event_tx.clone();

        let monitor_task = tokio::spawn(async move {
            let mut sys = System::new_all();
            let mut disks = Disks::new_with_refreshed_list();
            let mut components = Components::new_with_refreshed_list();
            let mut ticker = tokio::time::interval(Duration::from_secs(STATS_INTERVAL_SECS));
            let mut tick_count: u64 = 0;

            info!(interval_secs = STATS_INTERVAL_SECS, "M11 Fedora system monitor loop started");
            loop {
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = ticker.tick() => {
                        let enabled = state_ref.read().await.monitor_enabled;
                        if !enabled {
                            continue;
                        }
                        tick_count = tick_count.wrapping_add(1);
                        let snap = collect_system_stats(&mut sys, &mut disks, &mut components);
                        let status_snapshot = {
                            let mut st = state_ref.write().await;
                            st.latest_stats = snap.clone();
                            Self::build_status(&st)
                        };
                        // Keep Desktop UI fresh every 2s, but throttle phone TCP telemetry
                        // to every 10s so the mobile Wi-Fi radio stays cool and low-power.
                        if tick_count % 5 == 1 {
                            let env = Envelope::new(
                                ModuleId::M11MacroDeckMonitor,
                                local_device_id.clone(),
                                snap.into_payload(),
                            );
                            let _ = outbound_tx.send(env);
                        }
                        let _ = event_tx.send(DaemonEvent::ModuleStatusUpdated(status_snapshot));
                    }
                }
            }
            info!("M11 Fedora system monitor loop stopped");
        });

        {
            let mut rt = self.runtime.lock().await;
            if let Some(old_tx) = rt.shutdown_tx.take() {
                let _ = old_tx.send(true);
            }
            if let Some(old_task) = rt.monitor_task.take() {
                old_task.abort();
            }
            rt.shutdown_tx = Some(shutdown_tx);
            rt.monitor_task = Some(monitor_task);
        }

        {
            let mut st = self.state.write().await;
            st.lifecycle = ModuleState::Active;
        }

        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut rt = self.runtime.lock().await;
        if let Some(tx) = rt.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        if let Some(h) = rt.monitor_task.take() {
            h.abort();
        }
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
            Payload::MacroTrigger { macro_id } => {
                let _ = self.execute_macro_by_id(macro_id).await?;
                let stats = self.state.read().await.latest_stats.clone();
                Ok(Some(Envelope::new(
                    ModuleId::M11MacroDeckMonitor,
                    ctx.local_device.device_id.clone(),
                    stats.into_payload(),
                )))
            }
            Payload::MacroDeckLayout { buttons } => {
                if !buttons.is_empty() {
                    for btn in buttons {
                        parse_safe_macro_command(&btn.command).map_err(ProtoError::Module)?;
                    }
                    self.state.write().await.buttons = buttons.clone();
                    self.persist_layout().await?;
                }
                let current = self.state.read().await.buttons.clone();
                Ok(Some(Envelope::new(
                    ModuleId::M11MacroDeckMonitor,
                    ctx.local_device.device_id.clone(),
                    Payload::MacroDeckLayout { buttons: current },
                )))
            }
            Payload::SystemStats { .. } => {
                let stats = self.state.read().await.latest_stats.clone();
                Ok(Some(Envelope::new(
                    ModuleId::M11MacroDeckMonitor,
                    ctx.local_device.device_id.clone(),
                    stats.into_payload(),
                )))
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        Self::build_status(&st)
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "get_layout" => {
                let buttons = self.state.read().await.buttons.clone();
                Ok(serde_json::json!({ "buttons": buttons }))
            }
            "set_layout" => {
                let buttons_val = params.get("buttons").cloned().ok_or_else(|| {
                    ProtoError::Module("set_layout requires `buttons` array".to_string())
                })?;
                let buttons: Vec<MacroButton> = serde_json::from_value(buttons_val)?;
                for btn in &buttons {
                    parse_safe_macro_command(&btn.command).map_err(ProtoError::Module)?;
                }
                self.state.write().await.buttons = buttons.clone();
                self.persist_layout().await?;
                let _ = ctx.outbound_tx.send(Envelope::new(
                    ModuleId::M11MacroDeckMonitor,
                    ctx.local_device.device_id.clone(),
                    Payload::MacroDeckLayout {
                        buttons: buttons.clone(),
                    },
                ));
                Ok(serde_json::json!({ "ok": true, "buttons": buttons }))
            }
            "upsert_button" => {
                let raw_btn = params.get("button").cloned().unwrap_or(params);
                let button: MacroButton = serde_json::from_value(raw_btn)?;
                parse_safe_macro_command(&button.command).map_err(ProtoError::Module)?;
                let buttons = {
                    let mut st = self.state.write().await;
                    if let Some(existing) = st.buttons.iter_mut().find(|b| b.id == button.id) {
                        *existing = button;
                    } else {
                        st.buttons.push(button);
                    }
                    st.buttons.clone()
                };
                self.persist_layout().await?;
                let _ = ctx.outbound_tx.send(Envelope::new(
                    ModuleId::M11MacroDeckMonitor,
                    ctx.local_device.device_id.clone(),
                    Payload::MacroDeckLayout {
                        buttons: buttons.clone(),
                    },
                ));
                Ok(serde_json::json!({ "ok": true, "buttons": buttons }))
            }
            "delete_button" => {
                let Some(id) = params
                    .get("id")
                    .or_else(|| params.get("button_id"))
                    .and_then(|v| v.as_str())
                else {
                    return Ok(serde_json::json!({ "ok": false, "error": "missing_id" }));
                };
                let buttons = {
                    let mut st = self.state.write().await;
                    st.buttons.retain(|b| b.id != id);
                    st.buttons.clone()
                };
                self.persist_layout().await?;
                let _ = ctx.outbound_tx.send(Envelope::new(
                    ModuleId::M11MacroDeckMonitor,
                    ctx.local_device.device_id.clone(),
                    Payload::MacroDeckLayout {
                        buttons: buttons.clone(),
                    },
                ));
                Ok(serde_json::json!({ "ok": true, "buttons": buttons }))
            }
            "trigger_macro" => {
                let Some(macro_id) = params
                    .get("macro_id")
                    .or_else(|| params.get("id"))
                    .or_else(|| params.get("button_id"))
                    .and_then(|v| v.as_str())
                else {
                    return Ok(serde_json::json!({ "ok": false, "error": "missing_macro_id" }));
                };
                match self.execute_macro_by_id(macro_id).await? {
                    Some(summary) => Ok(serde_json::json!({
                        "ok": true,
                        "macro_id": macro_id,
                        "summary": summary
                    })),
                    None => Ok(serde_json::json!({
                        "ok": false,
                        "error": "macro_not_found",
                        "macro_id": macro_id
                    })),
                }
            }
            "get_stats" => {
                let stats = self.state.read().await.latest_stats.clone();
                Ok(serde_json::to_value(stats)?)
            }
            "set_monitor_enabled" => {
                let enabled = params
                    .get("enabled")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(true);
                self.state.write().await.monitor_enabled = enabled;
                Ok(serde_json::json!({ "ok": true, "monitor_enabled": enabled }))
            }
            "status" => Ok(serde_json::to_value(self.status().await)?),
            other => Err(ProtoError::Module(format!(
                "unknown M11 macro deck UI action: {other}"
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn macro_layout_json_roundtrip_preserves_grid_metadata() {
        let defaults = default_macro_buttons();
        assert_eq!(defaults.len(), 6);

        let json = serialize_macro_layout(&defaults).expect("serialize macro layout");
        let parsed = deserialize_macro_layout(&json).expect("deserialize macro layout");

        assert_eq!(parsed.len(), defaults.len());
        for (orig, loaded) in defaults.iter().zip(parsed.iter()) {
            assert_eq!(orig.id, loaded.id);
            assert_eq!(orig.label, loaded.label);
            assert_eq!(orig.icon, loaded.icon);
            assert_eq!(orig.color, loaded.color);
            assert_eq!(orig.command, loaded.command);
            assert_eq!(orig.row, loaded.row);
            assert_eq!(orig.col, loaded.col);
        }
    }

    #[test]
    fn safe_macro_command_parser_blocks_shell_injection_and_shells() {
        assert_eq!(
            parse_safe_macro_command("shortcut:Ctrl+Alt+t").unwrap(),
            MacroAction::Shortcut("Ctrl+Alt+t".to_string())
        );
        assert_eq!(
            parse_safe_macro_command("media:mute_mic").unwrap(),
            MacroAction::MediaControl("mute_mic".to_string())
        );
        assert_eq!(
            parse_safe_macro_command("system:lock").unwrap(),
            MacroAction::SystemAction("lock".to_string())
        );
        assert_eq!(
            parse_safe_macro_command("app:firefox --new-window").unwrap(),
            MacroAction::Exec {
                program: "firefox".to_string(),
                args: vec!["--new-window".to_string()],
            }
        );

        assert!(parse_safe_macro_command("app:firefox; rm -rf /").is_err());
        assert!(parse_safe_macro_command("app:bash -c whoami").is_err());
        assert!(parse_safe_macro_command("app:sh -c id").is_err());
        assert!(parse_safe_macro_command("app:echo $(cat /etc/passwd)").is_err());
        assert!(parse_safe_macro_command("   ").is_err());
    }
}
