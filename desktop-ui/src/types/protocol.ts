/**
 * Protocol mirror of `desktop-daemon/crates/roasd-proto`.
 * Keeps internal wire names (`m01_multi_transport`..`m20_security_diagnostics`)
 * intact while exposing clean, user-friendly view models for the UI.
 */

export const ROASD_PORTS = {
  DISCOVERY_UDP: 47890,
  CONTROL_TLS_TCP: 47891,
  DESKTOP_UI_HTTP: 47892,
  WEBDAV_FS_HTTP: 47893,
  SCREEN_STREAM_TCP: 47894,
  WEBCAM_STREAM_UDP: 47895,
  AUDIO_BRIDGE_UDP: 47896,
} as const;

export type ModuleId =
  | 'm01_multi_transport'
  | 'm02_resumable_transfer'
  | 'm03_drop_zone_sync'
  | 'm04_live_filesystem'
  | 'm05_smart_clipboard'
  | 'm06_screen_mirror'
  | 'm07_virtual_webcam'
  | 'm08_audio_bridge'
  | 'm09_pipe_wire_mixer'
  | 'm10_wayland_input'
  | 'm11_macro_deck_monitor'
  | 'm12_smart_notifications'
  | 'm13_otp_capture'
  | 'm14_ble_proximity_lock'
  | 'm15_battery_thermal'
  | 'm16_localhost_tunnel'
  | 'm17_smart_handoff'
  | 'm18_offline_ocr_qr'
  | 'm19_automation_engine'
  | 'm20_security_diagnostics';

export const ALL_MODULE_IDS: readonly ModuleId[] = [
  'm01_multi_transport',
  'm02_resumable_transfer',
  'm03_drop_zone_sync',
  'm04_live_filesystem',
  'm05_smart_clipboard',
  'm06_screen_mirror',
  'm07_virtual_webcam',
  'm08_audio_bridge',
  'm09_pipe_wire_mixer',
  'm10_wayland_input',
  'm11_macro_deck_monitor',
  'm12_smart_notifications',
  'm13_otp_capture',
  'm14_ble_proximity_lock',
  'm15_battery_thermal',
  'm16_localhost_tunnel',
  'm17_smart_handoff',
  'm18_offline_ocr_qr',
  'm19_automation_engine',
  'm20_security_diagnostics',
] as const;

export type TransportKind =
  | 'wifi_lan'
  | 'bluetooth_rfcomm'
  | 'bluetooth_ble'
  | 'usb_adb';

export type ModuleState =
  | 'inactive'
  | 'ready'
  | 'active'
  | 'degraded'
  | 'error';

export interface ModuleStatus {
  id: ModuleId;
  number: number;
  title: string;
  state: ModuleState;
  enabled: boolean;
  summary: string;
  metrics: Record<string, unknown>;
}

export interface DeviceInfo {
  device_id: string;
  name: string;
  os: string;
  model: string;
  public_key_b64: string;
  fingerprint: string;
  protocol_version: number;
}

export interface PairingQrPayload {
  device_id: string;
  name: string;
  host_ips: string[];
  port: number;
  public_key_b64: string;
  fingerprint: string;
  pairing_nonce: string;
  expires_at: string;
}

export interface AudioAppStream {
  stream_id: number;
  app_name: string;
  media_name: string;
  volume: number;
  muted: boolean;
}

export interface MacroButton {
  id: string;
  label: string;
  icon: string;
  color: string;
  command: string;
  row: number;
  col: number;
}

export interface AutomationRule {
  id: string;
  name: string;
  enabled: boolean;
  trigger: string;
  action: string;
  params: Record<string, unknown>;
}

export interface SystemStats {
  cpu_percent: number;
  ram_used_mb: number;
  ram_total_mb: number;
  disk_used_gb: number;
  disk_total_gb: number;
  cpu_temp_c: number | null;
  uptime_secs: number;
}

export interface BatteryTelemetry {
  device_role: 'phone' | 'laptop';
  percent: number;
  charging: boolean;
  current_ma: number;
  voltage_mv: number;
  temperature_c: number;
  charge_limit_percent: number | null;
}

export interface DiagnosticsReport {
  firewalld_ok: boolean;
  open_ports: number[];
  active_transport: TransportKind;
  rtt_ms: number;
  jitter_ms: number;
  bandwidth_mbps: number;
}

export type Payload =
  | { type: 'hello'; data: DeviceInfo }
  | { type: 'ping'; data: { seq: number; sent_unix_ms: number } }
  | { type: 'pong'; data: { seq: number; sent_unix_ms: number; recv_unix_ms: number } }
  | { type: 'transport_switch_request'; data: { preferred: TransportKind; reason: string } }
  | { type: 'diagnostics_report'; data: DiagnosticsReport }
  | {
      type: 'transfer_offer';
      data: {
        transfer_id: string;
        relative_path: string;
        total_bytes: number;
        chunk_size: number;
        sha256_hex: string;
      };
    }
  | {
      type: 'transfer_complete';
      data: { transfer_id: string; verified_sha256: boolean };
    }
  | {
      type: 'sync_file_changed';
      data: {
        zone_name: string;
        relative_path: string;
        sha256_hex: string;
        size_bytes: number;
        deleted: boolean;
      };
    }
  | {
      type: 'filesystem_mount_info';
      data: {
        webdav_url: string;
        auth_token: string;
        root_label: string;
        read_only: boolean;
      };
    }
  | {
      type: 'clipboard_update';
      data: {
        entry_id: string;
        mime_type: string;
        text: string | null;
        image_b64: string | null;
        sensitive: boolean;
        source_app: string | null;
      };
    }
  | {
      type: 'screen_mirror_control';
      data: {
        action: string;
        package_name: string | null;
        width: number;
        height: number;
        fps: number;
        bitrate_kbps: number;
        stream_port: number;
      };
    }
  | {
      type: 'webcam_control';
      data: {
        action: string;
        lens: string;
        width: number;
        height: number;
        fps: number;
        udp_port: number;
      };
    }
  | {
      type: 'audio_bridge_control';
      data: {
        action: string;
        direction: string;
        sample_rate: number;
        channels: number;
        udp_port: number;
      };
    }
  | { type: 'mixer_snapshot'; data: { streams: AudioAppStream[] } }
  | {
      type: 'mixer_set_stream';
      data: { stream_id: number; volume: number; muted: boolean };
    }
  | {
      type: 'input_gyro_laser';
      data: {
        yaw_deg: number;
        pitch_deg: number;
        roll_deg: number;
        laser_active: boolean;
      };
    }
  | { type: 'system_stats'; data: SystemStats }
  | { type: 'macro_deck_layout'; data: { buttons: MacroButton[] } }
  | { type: 'dnd_state'; data: { enabled: boolean; until_unix_ms: number | null } }
  | {
      type: 'notification_event';
      data: {
        notif_id: string;
        app_name: string;
        package_name: string;
        title: string;
        body: string;
        thumbnail_b64: string | null;
        dismissed: boolean;
      };
    }
  | {
      type: 'otp_detected';
      data: {
        code: string;
        issuer: string;
        source_package: string;
        ttl_seconds: number;
      };
    }
  | {
      type: 'proximity_telemetry';
      data: {
        rssi_dbm: number;
        smoothed_rssi: number;
        distance_zone: 'immediate' | 'near' | 'far' | 'lost';
      };
    }
  | { type: 'battery_telemetry'; data: BatteryTelemetry }
  | {
      type: 'tunnel_control';
      data: {
        action: string;
        local_port: number;
        label: string;
        preview_url: string | null;
      };
    }
  | {
      type: 'handoff_item';
      data: {
        item_id: string;
        url: string;
        title: string;
        media_timestamp_secs: number | null;
        queue_for_later: boolean;
      };
    }
  | {
      type: 'ocr_qr_result';
      data: {
        kind: 'ocr_text' | 'qr_code' | 'barcode' | 'pdf_scan';
        content: string;
        inject_into_active_window: boolean;
      };
    }
  | { type: 'automation_rule_sync'; data: { rules: AutomationRule[] } }
  | {
      type: 'automation_trigger_fired';
      data: { rule_id: string; trigger: string; action_summary: string };
    };

export interface Envelope {
  id: string;
  module: ModuleId;
  source_device: string;
  target_device: string | null;
  timestamp: string;
  payload: Payload;
}

export type DaemonEvent =
  | {
      event: 'transport_changed';
      data: {
        transport: TransportKind;
        peer_id: string | null;
        latency_ms: number;
      };
    }
  | { event: 'module_status_updated'; data: ModuleStatus }
  | { event: 'incoming_envelope'; data: Envelope }
  | {
      event: 'system_alert';
      data: { severity: string; title: string; message: string };
    }
  | {
      event: 'call_state_changed';
      data: { in_call: boolean; caller: string | null };
    }
  | {
      event: 'fullscreen_app_changed';
      data: { fullscreen: boolean; app_name: string | null };
    };

export interface DaemonStatusResponse {
  daemon_version?: string;
  local_device?: DeviceInfo;
  connected_peer?: DeviceInfo | null;
  active_transport?: TransportKind;
  latency_ms?: number;
  uptime_secs?: number;
  modules_count?: number;
  [key: string]: unknown;
}

// --- Clean 4-Tab View Models ---

export type SectionId = 'overview' | 'files' | 'media' | 'smart';

export interface TransferItem {
  id: string;
  relativePath: string;
  localPath?: string;
  direction: 'phone_to_pc' | 'pc_to_phone';
  totalBytes: number;
  transferredBytes: number;
  status: 'transferring' | 'paused' | 'completed' | 'failed';
}

export interface DropZoneFolder {
  id: string;
  name: string;
  localPath: string;
  fileCount: number;
  lastSyncedLabel: string;
  watching: boolean;
}

export interface WebDavMountState {
  running: boolean;
  webdavUrl: string;
  rootLabel: string;
}

export interface ClipboardItem {
  id: string;
  mimeType: string;
  text: string | null;
  imageDataUrl: string | null;
  sensitive: boolean;
  sourceApp: string;
  origin: 'pc' | 'phone';
  timestampLabel: string;
  revealed?: boolean;
}

export interface ScreenMirrorState {
  active: boolean;
  mode: 'full_screen' | 'single_app';
  packageName: string;
  appLabel: string;
  resolution: string;
  fps: number;
  bitrateKbps: number;
  streamPort: number;
}

export interface VirtualWebcamState {
  active: boolean;
  lens: 'back_wide' | 'back_ultrawide' | 'front';
  resolution: string;
  fps: number;
  torchOn: boolean;
  udpPort: number;
}

export interface AudioBridgeState {
  active: boolean;
  direction: 'phone_to_pc_mic' | 'pc_to_phone_speaker' | 'duplex';
  sampleRate: number;
  channels: number;
  udpPort: number;
}

export interface WaylandInputState {
  pointerSensitivity: number;
  naturalScroll: boolean;
  gyroLaserActive: boolean;
}

export interface NotificationItem {
  id: string;
  appName: string;
  packageName: string;
  title: string;
  body: string;
  timestampLabel: string;
  dismissed: boolean;
  repliedText?: string;
}

export interface OtpItem {
  id: string;
  code: string;
  issuer: string;
  ttlTotal: number;
  ttlRemaining: number;
}

export interface BleProximityState {
  enabled: boolean;
  distanceZone: 'immediate' | 'near' | 'far' | 'lost';
  biometricRequired: boolean;
  sessionLocked: boolean;
}

export interface LocalhostTunnelItem {
  id: string;
  localPort: number;
  label: string;
  previewUrl: string;
  active: boolean;
}

export interface HandoffQueueItem {
  id: string;
  url: string;
  title: string;
  sourceDevice: string;
  mediaTimestampSecs: number | null;
  queueForLater: boolean;
  addedAtLabel: string;
}

export interface OcrQrInboxItem {
  id: string;
  kind: 'ocr_text' | 'qr_code' | 'barcode' | 'pdf_scan';
  content: string;
  injected: boolean;
  timestampLabel: string;
}

export interface ToastMessage {
  id: string;
  kind: 'info' | 'success' | 'warning' | 'error';
  title: string;
  detail?: string;
}
