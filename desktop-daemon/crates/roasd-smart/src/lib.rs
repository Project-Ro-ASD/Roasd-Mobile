//! Smart ecosystem modules (M12–M19) for the Roasd-Mobile Fedora daemon.
//!
//! Exports all 8 [`roasd_proto::RoasdModule`] implementations:
//! - [`SmartNotificationsModule`] (M12): Bidirectional DND sync & rich notification archive
//! - [`OtpCaptureModule`] (M13): Operator-free 2FA/OTP capture & 60s clipboard auto-wipe
//! - [`BleProximityLockModule`] (M14): BLE RSSI hysteresis proximity lock & Ed25519 biometric unlock
//! - [`BatteryThermalModule`] (M15): Host & phone battery/thermal telemetry & 80% charge guard
//! - [`LocalhostTunnelModule`] (M16): One-click async TCP localhost-to-LAN port proxy
//! - [`SmartHandoffModule`] (M17): Timestamp-preserving media handoff & persistent reading queue
//! - [`OfflineOcrQrModule`] (M18): On-device OCR/QR active-window injector & searchable history
//! - [`AutomationEngineModule`] (M19): Local Event-Action automation engine with JSON persistence

pub mod m12_notifications;
pub mod m13_otp;
pub mod m14_ble_lock;
pub mod m15_battery;
pub mod m16_tunnel;
pub mod m17_handoff;
pub mod m18_ocr_qr;
pub mod m19_automation;

pub use m12_notifications::SmartNotificationsModule;
pub use m13_otp::OtpCaptureModule;
pub use m14_ble_lock::BleProximityLockModule;
pub use m15_battery::BatteryThermalModule;
pub use m16_tunnel::LocalhostTunnelModule;
pub use m17_handoff::SmartHandoffModule;
pub use m18_ocr_qr::OfflineOcrQrModule;
pub use m19_automation::AutomationEngineModule;

use std::path::PathBuf;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use roasd_proto::RoasdModule;
use tokio::process::Command;

/// Runs a CLI command with a strict timeout, null stdin, and `kill_on_drop(true)`; returns exit success.
pub(crate) async fn run_status_timeout<I, S>(bin: &str, args: I, timeout_ms: u64) -> bool
where
    I: IntoIterator<Item = S>,
    S: AsRef<std::ffi::OsStr>,
{
    let mut cmd = Command::new(bin);
    cmd.env("LC_ALL", "C")
        .env("LANG", "C")
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    matches!(
        tokio::time::timeout(Duration::from_millis(timeout_ms), cmd.status()).await,
        Ok(Ok(s)) if s.success()
    )
}

/// Runs a CLI command with a strict timeout and captures stdout/stderr.
pub(crate) async fn run_output_timeout<I, S>(
    bin: &str,
    args: I,
    timeout_ms: u64,
) -> Option<std::process::Output>
where
    I: IntoIterator<Item = S>,
    S: AsRef<std::ffi::OsStr>,
{
    let mut cmd = Command::new(bin);
    cmd.env("LC_ALL", "C")
        .env("LANG", "C")
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    match tokio::time::timeout(Duration::from_millis(timeout_ms), cmd.output()).await {
        Ok(Ok(out)) => Some(out),
        _ => None,
    }
}

/// Non-blocking desktop notification via `notify-send` (3s timeout, silent on missing tool).
pub(crate) async fn desktop_notify(urgency: &str, title: &str, body: &str) {
    let urgency_arg = format!("--urgency={urgency}");
    let _ = run_status_timeout(
        "notify-send",
        ["-a", "Roasd-Mobile", urgency_arg.as_str(), title, body],
        3000,
    )
    .await;
}

/// Pipes `data` into a detached clipboard CLI (`wl-copy` / `xclip`) without killing the selection
/// owner on drop (Wayland `wl-copy` must stay alive in background to serve paste requests).
async fn pipe_to_clipboard_cmd(bin: &str, args: &[&str], data: &[u8]) -> bool {
    use tokio::io::AsyncWriteExt;

    let mut child = match Command::new(bin)
        .args(args)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(false)
        .spawn()
    {
        Ok(c) => c,
        Err(_) => return false,
    };

    let write_fut = async {
        if let Some(mut stdin) = child.stdin.take() {
            stdin.write_all(data).await?;
            stdin.shutdown().await?;
        }
        Ok::<(), std::io::Error>(())
    };

    match tokio::time::timeout(Duration::from_millis(2000), write_fut).await {
        Ok(Ok(())) => true,
        _ => {
            let _ = child.kill().await;
            let _ = child.wait().await;
            false
        }
    }
}

/// Copies text into the Wayland (`wl-copy`) or X11 (`xclip`) clipboard without blocking the runtime.
pub(crate) async fn copy_text_to_clipboard(text: &str) -> std::io::Result<()> {
    if pipe_to_clipboard_cmd("wl-copy", &[], text.as_bytes()).await {
        return Ok(());
    }
    if pipe_to_clipboard_cmd("xclip", &["-selection", "clipboard"], text.as_bytes()).await {
        return Ok(());
    }
    Err(std::io::Error::new(
        std::io::ErrorKind::NotFound,
        "pano aracı (wl-copy/xclip) kullanılamıyor",
    ))
}

/// Reads clipboard text via `wl-paste` / `xclip` with a short timeout.
pub(crate) async fn read_clipboard_text() -> Option<String> {
    if let Some(out) = run_output_timeout("wl-paste", ["--no-newline"], 2000).await {
        if out.status.success() {
            return Some(String::from_utf8_lossy(&out.stdout).to_string());
        }
    }
    if let Some(out) =
        run_output_timeout("xclip", ["-o", "-selection", "clipboard"], 2000).await
    {
        if out.status.success() {
            return Some(String::from_utf8_lossy(&out.stdout).to_string());
        }
    }
    None
}

/// Convenience constructor returning all M12–M19 modules ready for daemon registration.
pub fn all_smart_modules() -> Vec<Arc<dyn RoasdModule>> {
    vec![
        Arc::new(SmartNotificationsModule::new()),
        Arc::new(OtpCaptureModule::new()),
        Arc::new(BleProximityLockModule::new()),
        Arc::new(BatteryThermalModule::new()),
        Arc::new(LocalhostTunnelModule::new()),
        Arc::new(SmartHandoffModule::new()),
        Arc::new(OfflineOcrQrModule::new()),
        Arc::new(AutomationEngineModule::new()),
    ]
}

/// Resolves the persistent data directory for `roasd-smart` state files.
pub(crate) fn roasd_data_dir() -> PathBuf {
    if let Some(proj) = directories::ProjectDirs::from("com", "roasd", "roasd-mobile") {
        proj.data_local_dir().to_path_buf()
    } else {
        std::env::temp_dir().join("roasd-mobile")
    }
}
