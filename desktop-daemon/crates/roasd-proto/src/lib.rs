//! Core wire protocol, Ed25519/TLS identity, framing, and module contracts for Roasd-Mobile.

pub mod crypto;
pub mod envelope;
pub mod framing;

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tokio::sync::broadcast;

pub use crypto::{DeviceIdentity, IdentityError};
pub use envelope::{DeviceInfo, Envelope, PairingQrPayload, Payload};
pub use framing::{Frame, FrameError, FrameKind};

/// Fixed local port assignments shared between Fedora daemon and S24 FE Android app.
pub mod ports {
    pub const DISCOVERY_UDP: u16 = 47890;
    pub const CONTROL_TLS_TCP: u16 = 47891;
    pub const DESKTOP_UI_HTTP: u16 = 47892;
    pub const WEBDAV_FS_HTTP: u16 = 47893;
    pub const SCREEN_STREAM_TCP: u16 = 47894;
    pub const WEBCAM_STREAM_UDP: u16 = 47895;
    pub const AUDIO_BRIDGE_UDP: u16 = 47896;
}

/// Unique identifier for each of the 20 Roasd-Mobile integration modules.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ModuleId {
    M01MultiTransport,
    M02ResumableTransfer,
    M03DropZoneSync,
    M04LiveFilesystem,
    M05SmartClipboard,
    M06ScreenMirror,
    M07VirtualWebcam,
    M08AudioBridge,
    M09PipeWireMixer,
    M10WaylandInput,
    M11MacroDeckMonitor,
    M12SmartNotifications,
    M13OtpCapture,
    M14BleProximityLock,
    M15BatteryThermal,
    M16LocalhostTunnel,
    M17SmartHandoff,
    M18OfflineOcrQr,
    M19AutomationEngine,
    M20SecurityDiagnostics,
}

impl ModuleId {
    pub const ALL: [ModuleId; 20] = [
        Self::M01MultiTransport,
        Self::M02ResumableTransfer,
        Self::M03DropZoneSync,
        Self::M04LiveFilesystem,
        Self::M05SmartClipboard,
        Self::M06ScreenMirror,
        Self::M07VirtualWebcam,
        Self::M08AudioBridge,
        Self::M09PipeWireMixer,
        Self::M10WaylandInput,
        Self::M11MacroDeckMonitor,
        Self::M12SmartNotifications,
        Self::M13OtpCapture,
        Self::M14BleProximityLock,
        Self::M15BatteryThermal,
        Self::M16LocalhostTunnel,
        Self::M17SmartHandoff,
        Self::M18OfflineOcrQr,
        Self::M19AutomationEngine,
        Self::M20SecurityDiagnostics,
    ];

    pub fn number(&self) -> u8 {
        match self {
            Self::M01MultiTransport => 1,
            Self::M02ResumableTransfer => 2,
            Self::M03DropZoneSync => 3,
            Self::M04LiveFilesystem => 4,
            Self::M05SmartClipboard => 5,
            Self::M06ScreenMirror => 6,
            Self::M07VirtualWebcam => 7,
            Self::M08AudioBridge => 8,
            Self::M09PipeWireMixer => 9,
            Self::M10WaylandInput => 10,
            Self::M11MacroDeckMonitor => 11,
            Self::M12SmartNotifications => 12,
            Self::M13OtpCapture => 13,
            Self::M14BleProximityLock => 14,
            Self::M15BatteryThermal => 15,
            Self::M16LocalhostTunnel => 16,
            Self::M17SmartHandoff => 17,
            Self::M18OfflineOcrQr => 18,
            Self::M19AutomationEngine => 19,
            Self::M20SecurityDiagnostics => 20,
        }
    }

    pub fn title(&self) -> &'static str {
        match self {
            Self::M01MultiTransport => "Multi-Transport Fallback (Wi-Fi / BT / USB-ADB)",
            Self::M02ResumableTransfer => "Resumable Chunked File Transfer",
            Self::M03DropZoneSync => "Bidirectional Drop Zone Folder Sync",
            Self::M04LiveFilesystem => "Live Filesystem Mount (WebDAV/FUSE)",
            Self::M05SmartClipboard => "Smart Rich Clipboard & Privacy Filter",
            Self::M06ScreenMirror => "Low-Latency Screen & App Mirror (DeX-like)",
            Self::M07VirtualWebcam => "S24 FE Virtual Webcam (v4l2loopback)",
            Self::M08AudioBridge => "Bidirectional Opus Audio Bridge",
            Self::M09PipeWireMixer => "Per-App PipeWire Audio Mixer",
            Self::M10WaylandInput => "Wayland Multi-Touch Touchpad & Gyro Pointer",
            Self::M11MacroDeckMonitor => "Touch Macro Deck & System Monitor",
            Self::M12SmartNotifications => "DND Sync & Rich Notification Archive",
            Self::M13OtpCapture => "Operator-Free 2FA/OTP Capture",
            Self::M14BleProximityLock => "BLE Proximity & Biometric Lock/Unlock",
            Self::M15BatteryThermal => "Battery, Thermal & 80% Charge Guard",
            Self::M16LocalhostTunnel => "One-Click Localhost Port Tunnel",
            Self::M17SmartHandoff => "Timestamped Handoff & Reading Queue",
            Self::M18OfflineOcrQr => "Offline On-Device OCR & QR Injector",
            Self::M19AutomationEngine => "Local Event-Action Automation Engine",
            Self::M20SecurityDiagnostics => "firewalld Diagnostics & QR TLS/Ed25519 Pairing",
        }
    }
}

/// Active transport channel between Fedora host and Android device.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransportKind {
    WifiLan,
    BluetoothRfcomm,
    BluetoothBle,
    UsbAdb,
}

/// Lifecycle state reported by each module to the daemon & desktop UI.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ModuleState {
    Inactive,
    Ready,
    Active,
    Degraded,
    Error,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ModuleStatus {
    pub id: ModuleId,
    pub number: u8,
    pub title: String,
    pub state: ModuleState,
    pub enabled: bool,
    pub summary: String,
    pub metrics: serde_json::Value,
}

#[derive(Debug, Error)]
pub enum ProtoError {
    #[error("serialization failed: {0}")]
    Serde(#[from] serde_json::Error),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("module error: {0}")]
    Module(String),
    #[error("unsupported payload for module {0:?}")]
    UnsupportedPayload(ModuleId),
}

pub type ProtoResult<T> = Result<T, ProtoError>;

/// Shared context injected into every module by `roasd-daemon`.
#[derive(Clone)]
pub struct ModuleContext {
    pub local_device: DeviceInfo,
    pub outbound_tx: broadcast::Sender<Envelope>,
    pub event_tx: broadcast::Sender<DaemonEvent>,
}

/// Internal daemon events forwarded to WebSocket UI clients and the M19 Automation Engine.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "event", content = "data", rename_all = "snake_case")]
pub enum DaemonEvent {
    TransportChanged {
        transport: TransportKind,
        peer_id: Option<String>,
        latency_ms: f32,
    },
    ModuleStatusUpdated(ModuleStatus),
    IncomingEnvelope(Envelope),
    SystemAlert {
        severity: String,
        title: String,
        message: String,
    },
    CallStateChanged {
        in_call: bool,
        caller: Option<String>,
    },
    FullscreenAppChanged {
        fullscreen: bool,
        app_name: Option<String>,
    },
}

/// Unified asynchronous trait implemented by all 20 Rust modules.
#[async_trait]
pub trait RoasdModule: Send + Sync {
    fn id(&self) -> ModuleId;
    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()>;
    async fn stop(&self) -> ProtoResult<()>;
    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>>;
    async fn status(&self) -> ModuleStatus;
    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value>;
}
