//! Roasd-Mobile Media, Audio, Wayland Input, and Macro Deck crate (Modules M06–M11).
//!
//! Exports six `RoasdModule` implementations tailored for Fedora Linux (Wayland / PipeWire /
//! v4l2loopback) paired with a Samsung Galaxy S24 FE companion app:
//!
//! - [`ScreenMirrorModule`] (`M06ScreenMirror`): Full-screen & single-app DeX-like mirroring
//! - [`VirtualWebcamModule`] (`M07VirtualWebcam`): UDP MJPEG/H.264 -> `v4l2loopback` virtual camera
//! - [`AudioBridgeModule`] (`M08AudioBridge`): Bidirectional UDP Opus <-> PipeWire audio bridge
//! - [`PipeWireMixerModule`] (`M09PipeWireMixer`): Live per-app PipeWire volume/mute mixer & ducking
//! - [`WaylandInputModule`] (`M10WaylandInput`): Multi-touch touchpad, gyro laser & keyboard injection
//! - [`MacroDeckMonitorModule`] (`M11MacroDeckMonitor`): Customizable Macro Deck & live system monitor

pub mod m06_screen_mirror;
pub mod m07_webcam;
pub mod m08_audio_bridge;
pub mod m09_pipewire_mixer;
pub mod m10_wayland_input;
pub mod m11_macro_deck;

pub use m06_screen_mirror::{ScreenMirrorConfig, ScreenMirrorModule};
pub use m07_webcam::{
    latest_webcam_jpeg, V4l2Diagnostics, VirtualWebcamModule, WebcamConfig, WebcamLens,
};
pub use m08_audio_bridge::{AudioBridgeConfig, AudioBridgeModule, AudioDirection};
pub use m09_pipewire_mixer::{
    parse_pactl_sink_inputs, parse_wpctl_streams, PipeWireMixerModule,
};
pub use m10_wayland_input::{
    CompositeWaylandBackend, GyroPoint, GyroSmoother, PointerButton, WaylandBackendKind,
    WaylandInputBackend, WaylandInputModule,
};
pub use m11_macro_deck::{
    default_macro_buttons, deserialize_macro_layout, parse_safe_macro_command,
    serialize_macro_layout, MacroAction, MacroDeckMonitorModule, PersistedMacroDeck,
    SystemStatsSnapshot,
};

use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use roasd_proto::RoasdModule;
use tokio::process::Command;

/// Builds a `tokio::process::Command` with a forced C locale (`LC_ALL=C`, `LANG=C`) so that
/// localized Fedora sessions (e.g. `tr_TR.UTF-8`) never break `pactl` / `wpctl` output parsing.
pub(crate) fn c_locale_command(bin: &str) -> Command {
    let mut cmd = Command::new(bin);
    cmd.env("LC_ALL", "C").env("LANG", "C").env("LANGUAGE", "C");
    cmd
}

/// Spawns a fully detached helper process (null stdio, NOT killed on drop).
pub(crate) fn spawn_detached<I, S>(bin: &str, args: I) -> bool
where
    I: IntoIterator<Item = S>,
    S: AsRef<std::ffi::OsStr>,
{
    Command::new(bin)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(false)
        .spawn()
        .is_ok()
}

/// Non-blocking `notify-send -a Roasd-Mobile` desktop notification (detached).
pub(crate) fn notify_desktop(title: &str, body: &str) {
    let _ = spawn_detached(
        "notify-send",
        ["-a", "Roasd-Mobile", "-t", "2500", title, body],
    );
}

/// Runs a CLI command with a strict timeout, null stdin, C locale, and `kill_on_drop(true)`.
pub(crate) async fn run_cmd_output_timeout<I, S>(
    bin: &str,
    args: I,
    timeout_ms: u64,
) -> Option<std::process::Output>
where
    I: IntoIterator<Item = S>,
    S: AsRef<std::ffi::OsStr>,
{
    let mut cmd = c_locale_command(bin);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    match tokio::time::timeout(Duration::from_millis(timeout_ms), cmd.output()).await {
        Ok(Ok(out)) => Some(out),
        _ => None,
    }
}

/// Runs a CLI command expecting only exit status, with strict timeout and `kill_on_drop(true)`.
pub(crate) async fn run_cmd_status_timeout<I, S>(bin: &str, args: I, timeout_ms: u64) -> bool
where
    I: IntoIterator<Item = S>,
    S: AsRef<std::ffi::OsStr>,
{
    let mut cmd = c_locale_command(bin);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    matches!(
        tokio::time::timeout(Duration::from_millis(timeout_ms), cmd.status()).await,
        Ok(Ok(s)) if s.success()
    )
}

/// Construct all six media modules (`M06`..=`M11`) with default Fedora-friendly configurations.
pub fn create_media_modules() -> Vec<Arc<dyn RoasdModule>> {
    vec![
        Arc::new(ScreenMirrorModule::new()),
        Arc::new(VirtualWebcamModule::new()),
        Arc::new(AudioBridgeModule::new()),
        Arc::new(PipeWireMixerModule::new()),
        Arc::new(WaylandInputModule::new()),
        Arc::new(MacroDeckMonitorModule::new()),
    ]
}
