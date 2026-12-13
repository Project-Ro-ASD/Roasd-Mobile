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
use std::sync::Arc;

use roasd_proto::RoasdModule;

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
