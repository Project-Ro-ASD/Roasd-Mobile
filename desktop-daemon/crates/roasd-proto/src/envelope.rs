//! Strongly-typed wire envelopes and payloads covering all 20 Roasd-Mobile modules.

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::{ModuleId, TransportKind};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceInfo {
    pub device_id: String,
    pub name: String,
    pub os: String,
    pub model: String,
    pub public_key_b64: String,
    pub fingerprint: String,
    pub protocol_version: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingQrPayload {
    pub device_id: String,
    pub name: String,
    pub host_ips: Vec<String>,
    pub port: u16,
    pub public_key_b64: String,
    pub fingerprint: String,
    pub pairing_nonce: String,
    pub expires_at: DateTime<Utc>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Envelope {
    pub id: Uuid,
    pub module: ModuleId,
    pub source_device: String,
    pub target_device: Option<String>,
    pub timestamp: DateTime<Utc>,
    pub payload: Payload,
}

impl Envelope {
    pub fn new(module: ModuleId, source_device: impl Into<String>, payload: Payload) -> Self {
        Self {
            id: Uuid::new_v4(),
            module,
            source_device: source_device.into(),
            target_device: None,
            timestamp: Utc::now(),
            payload,
        }
    }
}

/// Complete union of control and data messages for modules M01..M20.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", content = "data", rename_all = "snake_case")]
pub enum Payload {
    // --- M01 & M20: Transport, Discovery, Security & Pairing ---
    Hello(DeviceInfo),
    Ping { seq: u64, sent_unix_ms: i64 },
    Pong { seq: u64, sent_unix_ms: i64, recv_unix_ms: i64 },
    TransportSwitchRequest { preferred: TransportKind, reason: String },
    PairRequest { device: DeviceInfo, nonce: String, signature_b64: String },
    PairResponse { accepted: bool, device: DeviceInfo, signature_b64: String },
    DiagnosticsReport {
        firewalld_ok: bool,
        open_ports: Vec<u16>,
        active_transport: TransportKind,
        rtt_ms: f32,
        jitter_ms: f32,
        bandwidth_mbps: f32,
    },

    // --- M02: Resumable Chunked File Transfer ---
    TransferOffer {
        transfer_id: Uuid,
        relative_path: String,
        total_bytes: u64,
        chunk_size: u32,
        sha256_hex: String,
    },
    TransferResumeAck {
        transfer_id: Uuid,
        resume_offset: u64,
        accepted: bool,
    },
    TransferChunkMeta {
        transfer_id: Uuid,
        offset: u64,
        length: u32,
        data_b64: String,
    },
    TransferComplete {
        transfer_id: Uuid,
        verified_sha256: bool,
    },

    // --- M03: Bidirectional Drop Zone Sync ---
    SyncManifest {
        zone_name: String,
        entries: Vec<SyncEntry>,
    },
    SyncFileChanged {
        zone_name: String,
        relative_path: String,
        sha256_hex: String,
        size_bytes: u64,
        deleted: bool,
    },

    // --- M04: Live Filesystem (WebDAV/FUSE) ---
    FilesystemMountInfo {
        webdav_url: String,
        auth_token: String,
        root_label: String,
        read_only: bool,
    },

    // --- M05: Smart Rich Clipboard & Privacy Filter ---
    ClipboardUpdate {
        entry_id: Uuid,
        mime_type: String,
        text: Option<String>,
        image_b64: Option<String>,
        sensitive: bool,
        source_app: Option<String>,
    },

    // --- M06: Screen & Single-App Mirroring ---
    ScreenMirrorControl {
        action: String, // start | stop | launch_app | resize
        package_name: Option<String>,
        width: u32,
        height: u32,
        fps: u32,
        bitrate_kbps: u32,
        stream_port: u16,
    },

    // --- M07: Virtual Webcam ---
    WebcamControl {
        action: String, // start | stop | switch_lens | torch
        lens: String,   // back_wide | back_ultrawide | front
        width: u32,
        height: u32,
        fps: u32,
        udp_port: u16,
    },

    // --- M08: Bidirectional Opus Audio Bridge ---
    AudioBridgeControl {
        action: String,    // start | stop
        direction: String, // phone_to_pc_mic | pc_to_phone_speaker | duplex
        sample_rate: u32,
        channels: u8,
        udp_port: u16,
    },

    // --- M09: Per-App PipeWire Mixer ---
    MixerSnapshot {
        streams: Vec<AudioAppStream>,
    },
    MixerSetStream {
        stream_id: u32,
        volume: f32, // 0.0..=1.5
        muted: bool,
    },

    // --- M10: Wayland Multi-Touch Touchpad & Gyro Pointer ---
    InputPointer {
        dx: f32,
        dy: f32,
        scroll_x: f32,
        scroll_y: f32,
        fingers: u8,
        gesture: Option<String>, // tap | right_click | workspace_left | workspace_right | pinch
    },
    InputGyroLaser {
        yaw_deg: f32,
        pitch_deg: f32,
        roll_deg: f32,
        laser_active: bool,
    },
    InputKeyboard {
        text: Option<String>,
        key_combo: Option<String>,
    },

    // --- M11: Macro Deck & Live System Monitor ---
    SystemStats {
        cpu_percent: f32,
        ram_used_mb: u64,
        ram_total_mb: u64,
        disk_used_gb: f32,
        disk_total_gb: f32,
        cpu_temp_c: Option<f32>,
        uptime_secs: u64,
    },
    MacroTrigger {
        macro_id: String,
    },
    MacroDeckLayout {
        buttons: Vec<MacroButton>,
    },

    // --- M12: DND Sync & Rich Notifications ---
    DndState {
        enabled: bool,
        until_unix_ms: Option<i64>,
    },
    NotificationEvent {
        notif_id: String,
        app_name: String,
        package_name: String,
        title: String,
        body: String,
        thumbnail_b64: Option<String>,
        dismissed: bool,
    },
    NotificationReply {
        notif_id: String,
        reply_text: String,
    },

    // --- M13: Operator-Free 2FA/OTP Capture ---
    OtpDetected {
        code: String,
        issuer: String,
        source_package: String,
        ttl_seconds: u32,
    },

    // --- M14: BLE Proximity & Biometric Lock/Unlock ---
    ProximityTelemetry {
        rssi_dbm: i16,
        smoothed_rssi: f32,
        distance_zone: String, // immediate | near | far | lost
    },
    BiometricUnlockApproval {
        challenge_nonce: String,
        approved: bool,
        signature_b64: String,
    },

    // --- M15: Battery, Thermal & 80% Charge Guard ---
    BatteryTelemetry {
        device_role: String, // phone | laptop
        percent: u8,
        charging: bool,
        current_ma: i32,
        voltage_mv: u32,
        temperature_c: f32,
        charge_limit_percent: Option<u8>,
    },

    // --- M16: Localhost Port Tunnel ---
    TunnelControl {
        action: String, // open | close | list
        local_port: u16,
        label: String,
        preview_url: Option<String>,
    },

    // --- M17: Smart Handoff & Reading Queue ---
    HandoffItem {
        item_id: Uuid,
        url: String,
        title: String,
        media_timestamp_secs: Option<u64>,
        queue_for_later: bool,
    },

    // --- M18: Offline OCR & QR Injector ---
    OcrQrResult {
        kind: String, // ocr_text | qr_code | barcode | pdf_scan
        content: String,
        inject_into_active_window: bool,
    },

    // --- M19: Local Event-Action Automation Engine ---
    AutomationRuleSync {
        rules: Vec<AutomationRule>,
    },
    AutomationTriggerFired {
        rule_id: String,
        trigger: String,
        action_summary: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncEntry {
    pub relative_path: String,
    pub sha256_hex: String,
    pub size_bytes: u64,
    pub modified_unix_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioAppStream {
    pub stream_id: u32,
    pub app_name: String,
    pub media_name: String,
    pub volume: f32,
    pub muted: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MacroButton {
    pub id: String,
    pub label: String,
    pub icon: String,
    pub color: String,
    pub command: String,
    pub row: u8,
    pub col: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AutomationRule {
    pub id: String,
    pub name: String,
    pub enabled: bool,
    pub trigger: String,
    pub action: String,
    pub params: serde_json::Value,
}
