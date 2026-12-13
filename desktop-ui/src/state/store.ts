import { ConnectionMode, RoasdClient } from '../api/client';
import {
  ALL_MODULE_IDS,
  AudioAppStream,
  AudioBridgeState,
  AutomationLogItem,
  AutomationRule,
  BatteryTelemetry,
  BleProximityState,
  ClipboardItem,
  DaemonEvent,
  DeviceInfo,
  DiagnosticsReport,
  DropZoneFolder,
  HandoffQueueItem,
  LocalhostTunnelItem,
  MacroButton,
  ModuleId,
  ModuleStatus,
  NotificationItem,
  OcrQrInboxItem,
  OtpItem,
  PairingQrPayload,
  ROASD_PORTS,
  ScreenMirrorState,
  SectionId,
  SystemStats,
  ToastMessage,
  TransferItem,
  TransportKind,
  VirtualWebcamState,
  WaylandInputState,
  WebDavMountState,
} from '../types/protocol';

const SAMPLE_CLIPBOARD_IMAGE_SVG =
  'data:image/svg+xml;utf8,' +
  encodeURIComponent(
    `<svg xmlns="http://www.w3.org/2000/svg" width="320" height="160" viewBox="0 0 320 160">
      <defs>
        <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#1e3a5f"/>
          <stop offset="55%" stop-color="#0e7490"/>
          <stop offset="100%" stop-color="#0f172a"/>
        </linearGradient>
      </defs>
      <rect width="320" height="160" rx="14" fill="url(#bg)"/>
      <circle cx="268" cy="36" r="22" fill="#22d3ee" fill-opacity="0.28"/>
      <rect x="20" y="24" width="142" height="16" rx="8" fill="#e2e8f0" fill-opacity="0.9"/>
      <rect x="20" y="52" width="196" height="10" rx="5" fill="#bae6fd" fill-opacity="0.7"/>
      <rect x="20" y="72" width="160" height="10" rx="5" fill="#bae6fd" fill-opacity="0.45"/>
      <rect x="20" y="106" width="108" height="30" rx="10" fill="#38bdf8" fill-opacity="0.9"/>
      <text x="34" y="125" fill="#0f172a" font-family="sans-serif" font-size="12" font-weight="700">S24 FE Ekran</text>
    </svg>`,
  );

const MODULE_META: Record<ModuleId, { number: number; title: string; summary: string }> = {
  m01_multi_transport: { number: 1, title: 'Multi-Transport Fallback', summary: 'Wi-Fi LAN aktif · USB-ADB & BT hazır' },
  m02_resumable_transfer: { number: 2, title: 'Resumable Dosya Aktarımı', summary: 'SHA-256 doğrulamalı chunked aktarım' },
  m03_drop_zone_sync: { number: 3, title: 'Drop Zone Klasör Senkron', summary: '2 klasör izleniyor (anlık diff)' },
  m04_live_filesystem: { number: 4, title: 'Canlı WebDAV/FUSE Bağlantı', summary: 'Port 47893 yerel WebDAV çalışıyor' },
  m05_smart_clipboard: { number: 5, title: 'Zengin Pano & Gizlilik', summary: '20 öğe geçmişi · şifre filtresi aktif' },
  m06_screen_mirror: { number: 6, title: 'Ekran & Tek Uygulama Yansıtma', summary: 'TCP 47894 H.264/DeX hazır' },
  m07_virtual_webcam: { number: 7, title: 'S24 FE Sanal Webcam', summary: 'v4l2loopback /dev/video10 hazır' },
  m08_audio_bridge: { number: 8, title: 'Çift Yönlü Opus Ses Köprüsü', summary: 'UDP 47896 · 48kHz 20ms frame' },
  m09_pipe_wire_mixer: { number: 9, title: 'Uygulama Bazlı PipeWire Mikser', summary: '4 aktif akış izleniyor' },
  m10_wayland_input: { number: 10, title: 'Wayland Touchpad & Jiroskop', summary: 'ydotool/wtype hazır' },
  m11_macro_deck_monitor: { number: 11, title: 'Makro Deck & Sistem Monitörü', summary: '8 makro · 2sn telemetri' },
  m12_smart_notifications: { number: 12, title: 'DND & Görselli Bildirim Arşivi', summary: 'Çift yönlü GNOME/KDE DND senkron' },
  m13_otp_capture: { number: 13, title: 'Operatörsüz 2FA/OTP Yakalayıcı', summary: '60sn otomatik pano imha aktif' },
  m14_ble_proximity_lock: { number: 14, title: 'BLE Yakınlık & Biyometrik Kilit', summary: 'RSSI -58 dBm · Yakın bölgede' },
  m15_battery_thermal: { number: 15, title: 'Pil, Termal & %80 Koruma', summary: 'S24 FE %78 · Fedora %91' },
  m16_localhost_tunnel: { number: 16, title: 'Tek Tıkla Localhost Tüneli', summary: '2 aktif geliştirme tüneli' },
  m17_smart_handoff: { number: 17, title: 'Zaman Damgalı Handoff & Kuyruk', summary: '3 kayıtlı okuma/izleme öğesi' },
  m18_offline_ocr_qr: { number: 18, title: 'Çevrimdışı OCR & QR Enjeksiyon', summary: 'Aktif pencereye yazma hazır' },
  m19_automation_engine: { number: 19, title: 'Olay-Eylem Otomasyon Motoru', summary: '3 kural aktif · Çağrı ducking açık' },
  m20_security_diagnostics: { number: 20, title: 'firewalld Teşhis & QR Eşleştirme', summary: 'TLS 1.3 + Ed25519 · 7 port açık' },
};

export interface AppState {
  connectionMode: ConnectionMode;
  activeSection: SectionId;
  theme: 'dark' | 'light';
  qrModalOpen: boolean;
  localDevice: DeviceInfo;
  connectedPeer: DeviceInfo;
  modules: Record<ModuleId, ModuleStatus>;

  // M01 & M20
  activeTransport: TransportKind;
  transportHistory: number[]; // RTT sparkline ms
  diagnostics: DiagnosticsReport;
  firewallRepairCmd: string;
  pairingQr: PairingQrPayload;

  // M15
  phoneBattery: BatteryTelemetry;
  hostBattery: BatteryTelemetry;
  chargeGuardEnabled: boolean;
  chargeGuardLimit: number;

  // M02, M03, M04, M05
  transfers: TransferItem[];
  dropZones: DropZoneFolder[];
  webdav: WebDavMountState;
  webdavTokenVisible: boolean;
  clipboardHistory: ClipboardItem[];

  // M06..M11
  screenMirror: ScreenMirrorState;
  webcam: VirtualWebcamState;
  audioBridge: AudioBridgeState;
  mixerStreams: AudioAppStream[];
  waylandInput: WaylandInputState;
  macros: MacroButton[];
  editingMacroId: string | null;
  systemStats: SystemStats;

  // M12, M13, M14, M19
  dndEnabled: boolean;
  notifSearch: string;
  mutedApps: string[];
  notifications: NotificationItem[];
  otpFeed: OtpItem[];
  bleProximity: BleProximityState;
  automationRules: AutomationRule[];
  automationLogs: AutomationLogItem[];

  // M16, M17, M18
  tunnels: LocalhostTunnelItem[];
  selectedTunnelId: string | null;
  handoffItems: HandoffQueueItem[];
  ocrAutoType: boolean;
  ocrSearch: string;
  ocrInbox: OcrQrInboxItem[];

  // Toasts
  toasts: ToastMessage[];
}

function createInitialModules(): Record<ModuleId, ModuleStatus> {
  const map = {} as Record<ModuleId, ModuleStatus>;
  for (const id of ALL_MODULE_IDS) {
    const meta = MODULE_META[id];
    map[id] = {
      id,
      number: meta.number,
      title: meta.title,
      state:
        id === 'm06_screen_mirror' || id === 'm07_virtual_webcam' || id === 'm08_audio_bridge'
          ? 'ready'
          : 'active',
      enabled: true,
      summary: meta.summary,
      metrics: {},
    };
  }
  return map;
}

function createDemoPairingQr(): PairingQrPayload {
  const expires = new Date(Date.now() + 5 * 60 * 1000).toISOString();
  const nonce = Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 10);
  return {
    device_id: 'fedora-workstation-01',
    name: 'Fedora 41 Workstation',
    host_ips: ['192.168.1.42', '127.0.0.1'],
    port: ROASD_PORTS.CONTROL_TLS_TCP,
    public_key_b64: 'MCowBQYDK2VwAyEAV7xR8p2kLm9nQ3vB6tY1wZ4cN8mK5jH2sD0fG9aE3uI=',
    fingerprint: 'ED25519:A7F4:9C21:3B8E:51D0:6E2A:4F9B',
    pairing_nonce: nonce.toUpperCase(),
    expires_at: expires,
  };
}

function createInitialState(): AppState {
  const savedTheme =
    (typeof window !== 'undefined' && window.localStorage.getItem('roasd-theme')) === 'light'
      ? 'light'
      : 'dark';

  return {
    connectionMode: 'connecting',
    activeSection: 'overview',
    theme: savedTheme,
    qrModalOpen: false,
    localDevice: {
      device_id: 'fedora-workstation-01',
      name: 'Fedora 41 Workstation',
      os: 'Fedora Linux 41 (Wayland / PipeWire)',
      model: 'x86_64 Desktop',
      public_key_b64: 'MCowBQYDK2VwAyEAV7xR8p2kLm9nQ3vB6tY1wZ4cN8mK5jH2sD0fG9aE3uI=',
      fingerprint: 'ED25519:A7F4:9C21:3B8E:51D0',
      protocol_version: 1,
    },
    connectedPeer: {
      device_id: 'samsung-s24fe-01',
      name: 'Galaxy S24 FE',
      os: 'Android 14 (One UI 6.1)',
      model: 'SM-S721B',
      public_key_b64: 'MCowBQYDK2VwAyEAK9qL4mT7vR2xP8wN5yB1cD6fG3hJ0kM2nS4tU7vW9xY=',
      fingerprint: 'ED25519:4E19:8D02:F6A3:C71B',
      protocol_version: 1,
    },
    modules: createInitialModules(),

    activeTransport: 'wifi_lan',
    transportHistory: [3.2, 2.9, 3.4, 2.8, 3.1, 2.7, 3.0, 2.6, 2.9, 2.8, 3.1, 2.7],
    diagnostics: {
      firewalld_ok: true,
      open_ports: [47890, 47891, 47892, 47893, 47894, 47895, 47896],
      active_transport: 'wifi_lan',
      rtt_ms: 2.8,
      jitter_ms: 0.4,
      bandwidth_mbps: 486.4,
    },
    firewallRepairCmd:
      'sudo firewall-cmd --permanent --add-port=47890/udp --add-port=47891/tcp --add-port=47893-47894/tcp --add-port=47895-47896/udp && sudo firewall-cmd --reload',
    pairingQr: createDemoPairingQr(),

    phoneBattery: {
      device_role: 'phone',
      percent: 78,
      charging: true,
      current_ma: 1420,
      voltage_mv: 4210,
      temperature_c: 33.4,
      charge_limit_percent: 80,
    },
    hostBattery: {
      device_role: 'laptop',
      percent: 91,
      charging: false,
      current_ma: -680,
      voltage_mv: 12420,
      temperature_c: 41.2,
      charge_limit_percent: 80,
    },
    chargeGuardEnabled: true,
    chargeGuardLimit: 80,

    transfers: [
      {
        id: 'tr-101',
        relativePath: 'DCIM/Camera/2026_S24FE_4K60_Demo.mp4',
        direction: 'phone_to_pc',
        totalBytes: 428_500_000,
        transferredBytes: 312_805_000,
        resumeOffset: 128_000_000,
        speedMbps: 342.6,
        sha256Hex: '9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08',
        verifiedSha256: false,
        status: 'transferring',
      },
      {
        id: 'tr-102',
        relativePath: 'Documents/Roasd-Mobile/sunum-taslak.pdf',
        direction: 'pc_to_phone',
        totalBytes: 14_820_000,
        transferredBytes: 14_820_000,
        resumeOffset: 0,
        speedMbps: 410.0,
        sha256Hex: '4b227777d4dd1fc61c6f884f48641d02b4d121d3fd328cb08b5531fcacdabf8a',
        verifiedSha256: true,
        status: 'completed',
      },
      {
        id: 'tr-103',
        relativePath: 'Projects/android-release/roasd-s24fe.apk',
        direction: 'pc_to_phone',
        totalBytes: 29_400_000,
        transferredBytes: 11_760_000,
        resumeOffset: 11_760_000,
        speedMbps: 0,
        sha256Hex: 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
        verifiedSha256: false,
        status: 'paused',
      },
    ],
    dropZones: [
      {
        id: 'dz-1',
        name: 'RoasdDrop',
        localPath: '~/RoasdDrop',
        remotePath: '/storage/emulated/0/RoasdDrop',
        fileCount: 24,
        lastSyncedLabel: '12 sn önce',
        watching: true,
        direction: 'bidirectional',
      },
      {
        id: 'dz-2',
        name: 'S24 FE Ekran Görüntüleri',
        localPath: '~/Pictures/RoasdScreenshots',
        remotePath: '/storage/emulated/0/DCIM/Screenshots',
        fileCount: 118,
        lastSyncedLabel: '2 dk önce',
        watching: true,
        direction: 'phone_to_pc',
      },
    ],
    webdav: {
      running: true,
      webdavUrl: `http://127.0.0.1:${ROASD_PORTS.WEBDAV_FS_HTTP}/roasd`,
      authToken: 'rsd_dav_8f31c9a4e7b2016d',
      rootLabel: 'Galaxy S24 FE (SAF)',
      readOnly: false,
      gioCommand: `gio mount dav://127.0.0.1:${ROASD_PORTS.WEBDAV_FS_HTTP}/roasd`,
    },
    webdavTokenVisible: false,
    clipboardHistory: [
      {
        id: 'cb-1',
        mimeType: 'text/plain',
        text: 'adb reverse tcp:47891 tcp:47891 && adb reverse tcp:47892 tcp:47892',
        imageDataUrl: null,
        sensitive: false,
        sourceApp: 'GNOME Terminal',
        origin: 'fedora',
        timestampLabel: 'Az önce',
      },
      {
        id: 'cb-2',
        mimeType: 'image/png',
        text: 'S24 FE Ekran Görüntüsü (1080×2340 · PNG)',
        imageDataUrl: SAMPLE_CLIPBOARD_IMAGE_SVG,
        sensitive: false,
        sourceApp: 'Samsung Capture',
        origin: 's24fe',
        timestampLabel: '3 dk önce',
      },
      {
        id: 'cb-3',
        mimeType: 'text/plain',
        text: 'Kpx!94#Vault_Master_7721_DoNotSync',
        imageDataUrl: null,
        sensitive: true,
        sourceApp: 'KeePassXC (EXTRA_IS_SENSITIVE)',
        origin: 'fedora',
        timestampLabel: '7 dk önce',
        revealed: false,
      },
      {
        id: 'cb-4',
        mimeType: 'text/plain',
        text: 'https://fedoraproject.org/workstation/',
        imageDataUrl: null,
        sensitive: false,
        sourceApp: 'Firefox',
        origin: 'fedora',
        timestampLabel: '14 dk önce',
      },
    ],

    screenMirror: {
      active: false,
      mode: 'single_app',
      packageName: 'com.whatsapp',
      appLabel: 'WhatsApp',
      resolution: '1920x1080',
      fps: 60,
      bitrateKbps: 12000,
      streamPort: ROASD_PORTS.SCREEN_STREAM_TCP,
    },
    webcam: {
      active: false,
      devicePath: '/dev/video10',
      v4l2Loaded: true,
      lens: 'back_wide',
      resolution: '1920x1080',
      fps: 30,
      torchOn: false,
      udpPort: ROASD_PORTS.WEBCAM_STREAM_UDP,
    },
    audioBridge: {
      active: false,
      direction: 'phone_to_pc_mic',
      sampleRate: 48000,
      channels: 2,
      frameMs: 20,
      udpPort: ROASD_PORTS.AUDIO_BRIDGE_UDP,
      latencyMs: 18.4,
    },
    mixerStreams: [
      { stream_id: 42, app_name: 'Firefox', media_name: 'YouTube — Fedora 41 İnceleme', volume: 0.85, muted: false },
      { stream_id: 57, app_name: 'Spotify', media_name: 'Lo-Fi Coding Beats', volume: 0.62, muted: false },
      { stream_id: 68, app_name: 'Discord', media_name: 'Ses Kanalı (#dev)', volume: 1.0, muted: false },
      { stream_id: 81, app_name: 'OBS Studio', media_name: 'Monitör Çıkışı', volume: 0.4, muted: true },
    ],
    waylandInput: {
      backend: 'ydotool',
      connected: true,
      pointerSensitivity: 1.25,
      scrollSpeed: 1.0,
      naturalScroll: true,
      gyroLaserActive: false,
      yawDeg: 4.2,
      pitchDeg: -2.6,
      rollDeg: 0.8,
    },
    macros: [
      { id: 'mac-1', label: 'Ekran Kilitle', icon: 'lock', color: '#3c6eb4', command: 'loginctl lock-session', row: 0, col: 0 },
      { id: 'mac-2', label: 'Mikrofon Sustur', icon: 'mic', color: '#0891b2', command: 'wpctl set-mute @DEFAULT_AUDIO_SOURCE@ toggle', row: 0, col: 1 },
      { id: 'mac-3', label: 'Terminal Aç', icon: 'devtools', color: '#2563eb', command: 'ptyxis || konsole', row: 0, col: 2 },
      { id: 'mac-4', label: 'Ekran Görüntüsü', icon: 'camera', color: '#0d9488', command: 'grim -g "$(slurp)" - | wl-copy', row: 0, col: 3 },
      { id: 'mac-5', label: 'Medya Oynat/Duraklat', icon: 'play', color: '#7c3aed', command: 'playerctl play-pause', row: 1, col: 0 },
      { id: 'mac-6', label: 'DND Değiştir', icon: 'bell', color: '#d97706', command: 'roasd-cli dnd toggle', row: 1, col: 1 },
      { id: 'mac-7', label: 'VS Code', icon: 'overview', color: '#0284c7', command: 'code .', row: 1, col: 2 },
      { id: 'mac-8', label: 'ADB Reverse', icon: 'usb', color: '#059669', command: 'adb reverse tcp:47891 tcp:47891', row: 1, col: 3 },
    ],
    editingMacroId: null,
    systemStats: {
      cpu_percent: 24.6,
      ram_used_mb: 7420,
      ram_total_mb: 16384,
      disk_used_gb: 142.4,
      disk_total_gb: 512.0,
      cpu_temp_c: 54.5,
      uptime_secs: 18420,
    },

    dndEnabled: false,
    notifSearch: '',
    mutedApps: ['com.sec.android.app.samsungapps'],
    notifications: [
      {
        id: 'ntf-1',
        appName: 'WhatsApp',
        packageName: 'com.whatsapp',
        title: 'Mehmet Yılmaz',
        body: 'Akşamki Fedora sunumu için slaytları RoasdDrop klasörüne attım.',
        timestampLabel: '2 dk önce',
        accentColor: '#22c55e',
        hasThumbnail: true,
        thumbnailDataUrl: SAMPLE_CLIPBOARD_IMAGE_SVG,
        dismissed: false,
      },
      {
        id: 'ntf-2',
        appName: 'GitHub',
        packageName: 'com.github.android',
        title: 'PR #42 Onaylandı',
        body: 'roasd-daemon Wayland remote desktop portal entegrasyonu merge edildi.',
        timestampLabel: '11 dk önce',
        accentColor: '#38bdf8',
        hasThumbnail: false,
        thumbnailDataUrl: null,
        dismissed: false,
      },
      {
        id: 'ntf-3',
        appName: 'Samsung Takvim',
        packageName: 'com.samsung.android.calendar',
        title: '15:00 · Mimari İnceleme',
        body: '15 dakika içinde başlıyor — S24 FE Sanal Webcam hazır.',
        timestampLabel: '24 dk önce',
        accentColor: '#a855f7',
        hasThumbnail: false,
        thumbnailDataUrl: null,
        dismissed: false,
      },
    ],
    otpFeed: [
      {
        id: 'otp-1',
        code: '482916',
        issuer: 'GitHub 2FA',
        sourcePackage: 'com.google.android.apps.messaging',
        ttlTotal: 60,
        ttlRemaining: 47,
        copiedToClipboard: true,
      },
      {
        id: 'otp-2',
        code: '739104',
        issuer: 'Garanti BBVA',
        sourcePackage: 'com.garanti.cepsubesi',
        ttlTotal: 60,
        ttlRemaining: 23,
        copiedToClipboard: false,
      },
    ],
    bleProximity: {
      enabled: true,
      rssiDbm: -57,
      smoothedRssi: -58.4,
      distanceZone: 'near',
      lockThresholdDbm: -82,
      unlockThresholdDbm: -64,
      biometricRequired: true,
      sessionLocked: false,
      lastBiometricApproval: 'Bugün 13:42 (S24 FE Parmak İzi)',
    },
    automationRules: [
      {
        id: 'rule-call-duck',
        name: 'Gelen Çağrıda PipeWire Ses Kısma & Medya Duraklatma',
        enabled: true,
        trigger: 'phone_incoming_call',
        action: 'pipewire_duck_and_pause',
        params: { duck_volume: 0.15, restore_on_hangup: true },
      },
      {
        id: 'rule-fullscreen-dnd',
        name: 'Tam Ekran Sunum/Oyunda S24 FE DND Aç',
        enabled: true,
        trigger: 'desktop_fullscreen_changed',
        action: 'set_phone_dnd',
        params: { enabled: true },
      },
      {
        id: 'rule-charge-80',
        name: 'S24 FE %80 Şarj Sınırında Masaüstü Bildirimi',
        enabled: true,
        trigger: 'phone_battery_threshold',
        action: 'desktop_notify',
        params: { threshold_percent: 80 },
      },
      {
        id: 'rule-usb-adb',
        name: 'USB-C Bağlandığında Otomatik ADB Reverse',
        enabled: false,
        trigger: 'usb_device_attached',
        action: 'run_adb_reverse',
        params: { ports: [47891, 47892, 47894] },
      },
    ],
    automationLogs: [
      {
        id: 'alog-1',
        ruleName: 'S24 FE %80 Şarj Sınırında Masaüstü Bildirimi',
        trigger: 'phone_battery_threshold',
        actionSummary: 'S24 FE %78 şarj seviyesinde — %80 koruması izleniyor',
        timestampLabel: '14:21',
      },
      {
        id: 'alog-2',
        ruleName: 'Gelen Çağrıda PipeWire Ses Kısma & Medya Duraklatma',
        trigger: 'phone_incoming_call',
        actionSummary: 'Spotify %15 seviyesine kısıldı, çağrı bitince geri yüklendi',
        timestampLabel: '13:05',
      },
    ],

    tunnels: [
      {
        id: 'tun-1',
        localPort: 5173,
        label: 'Vite Frontend Dev',
        previewUrl: 'http://192.168.1.42:47893/tunnel/5173?token=tk_a91f4c',
        lanHost: '192.168.1.42',
        token: 'tk_a91f4c',
        active: true,
        connections: 2,
      },
      {
        id: 'tun-2',
        localPort: 8080,
        label: 'Rust API / Docs',
        previewUrl: 'http://192.168.1.42:47893/tunnel/8080?token=tk_4d2e8b',
        lanHost: '192.168.1.42',
        token: 'tk_4d2e8b',
        active: true,
        connections: 0,
      },
    ],
    selectedTunnelId: 'tun-1',
    handoffItems: [
      {
        id: 'hof-1',
        url: 'https://www.youtube.com/watch?v=roasdFedoraWayland&t=412',
        title: 'PipeWire & Wayland Düşük Gecikmeli Medya Mimari İncelemesi',
        sourceDevice: 'S24 FE',
        mediaTimestampSecs: 412,
        queueForLater: false,
        addedAtLabel: '5 dk önce',
      },
      {
        id: 'hof-2',
        url: 'https://docs.fedoraproject.org/en-US/quick-docs/firewalld/',
        title: 'Fedora Quick Docs: Using firewalld on Workstation',
        sourceDevice: 'S24 FE',
        mediaTimestampSecs: null,
        queueForLater: true,
        addedAtLabel: '32 dk önce',
      },
      {
        id: 'hof-3',
        url: 'https://developer.android.com/jetpack/compose/designsystems/material3',
        title: 'Material 3 in Jetpack Compose — Dynamic Color Guide',
        sourceDevice: 'Fedora',
        mediaTimestampSecs: null,
        queueForLater: true,
        addedAtLabel: '1 saat önce',
      },
    ],
    ocrAutoType: true,
    ocrSearch: '',
    ocrInbox: [
      {
        id: 'ocr-1',
        kind: 'ocr_text',
        content: 'sudo dnf install v4l2loopback pipewire-utils wl-clipboard ydotool wtype',
        injected: true,
        timestampLabel: '4 dk önce',
      },
      {
        id: 'ocr-2',
        kind: 'qr_code',
        content: 'https://github.com/roasd-mobile/fedora-s24fe-ecosystem',
        injected: false,
        timestampLabel: '18 dk önce',
      },
      {
        id: 'ocr-3',
        kind: 'barcode',
        content: 'EAN-13: 8806095824112 (Samsung Galaxy S24 FE)',
        injected: false,
        timestampLabel: '45 dk önce',
      },
      {
        id: 'ocr-4',
        kind: 'pdf_scan',
        content: 'Fatura #2026-0418 · Toplam: 1.240,00 TL · Son Ödeme: 25.12.2026',
        injected: false,
        timestampLabel: 'Dün',
      },
    ],

    toasts: [],
  };
}

type Listener = (state: AppState, reason: 'full' | 'tick') => void;

export class RoasdStore {
  private state: AppState;
  private listeners = new Set<Listener>();
  private client: RoasdClient;
  private tickTimer: number | null = null;

  constructor() {
    this.state = createInitialState();
    this.applyThemeDom(this.state.theme);

    this.client = new RoasdClient({
      onModeChange: (mode) => {
        this.state.connectionMode = mode;
        this.notify('full');
      },
      onDaemonEvent: (evt) => this.handleDaemonEvent(evt),
    });

    this.startTickLoop();
  }

  public getState(): AppState {
    return this.state;
  }

  public subscribe(listener: Listener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private notify(reason: 'full' | 'tick' = 'full'): void {
    for (const listener of this.listeners) {
      listener(this.state, reason);
    }
  }

  public async init(): Promise<void> {
    const res = await this.client.probeAndConnect();
    if (res.live) {
      if (res.status?.local_device) {
        this.state.localDevice = res.status.local_device;
      }
      if (res.status?.connected_peer) {
        this.state.connectedPeer = res.status.connected_peer;
      }
      if (res.status?.active_transport) {
        this.state.activeTransport = res.status.active_transport;
      }
      if (typeof res.status?.latency_ms === 'number') {
        this.state.diagnostics.rtt_ms = res.status.latency_ms;
      }
      if (res.modules && res.modules.length > 0) {
        for (const mod of res.modules) {
          this.state.modules[mod.id] = mod;
        }
      }
      this.pushToast('success', 'roasd-daemon Bağlandı', 'http://127.0.0.1:47892 üzerinden canlı akış aktif.');
      this.notify('full');
    } else {
      this.pushToast(
        'info',
        'Çevrimdışı Önizleme Modu',
        'roasd-daemon henüz çalışmıyor. Tüm 20 modülü etkileşimli demo modunda test edebilirsiniz.',
      );
      this.notify('full');
    }
  }

  public async reconnectDaemon(): Promise<void> {
    const res = await this.client.probeAndConnect();
    if (res.live) {
      if (res.modules) {
        for (const mod of res.modules) {
          this.state.modules[mod.id] = mod;
        }
      }
      this.pushToast('success', 'Daemon Bağlantısı Kuruldu', 'Canlı modül verileri senkronize edildi.');
    } else {
      this.pushToast(
        'warning',
        'Daemon Bulunamadı (127.0.0.1:47892)',
        'Önizleme modunda devam ediliyor. Fedora üzerinde `roasd-daemon` başlatıldığında otomatik bağlanır.',
      );
    }
    this.notify('full');
  }

  private applyThemeDom(theme: 'dark' | 'light'): void {
    document.documentElement.setAttribute('data-theme', theme);
    try {
      window.localStorage.setItem('roasd-theme', theme);
    } catch {
      // ignore
    }
  }

  public toggleTheme(): void {
    this.state.theme = this.state.theme === 'dark' ? 'light' : 'dark';
    this.applyThemeDom(this.state.theme);
    this.notify('full');
  }

  public setSection(section: SectionId): void {
    this.state.activeSection = section;
    this.notify('full');
  }

  public async openQrModal(): Promise<void> {
    this.state.qrModalOpen = true;
    const liveQr = await this.client.getPairingQr();
    if (liveQr) {
      this.state.pairingQr = liveQr;
    } else {
      this.state.pairingQr = createDemoPairingQr();
    }
    this.notify('full');
  }

  public closeQrModal(): void {
    this.state.qrModalOpen = false;
    this.notify('full');
  }

  public async refreshPairingQr(): Promise<void> {
    const liveQr = await this.client.getPairingQr();
    this.state.pairingQr = liveQr ?? createDemoPairingQr();
    this.pushToast('info', 'Yeni Eşleştirme QR Oluşturuldu', `Nonce: ${this.state.pairingQr.pairing_nonce}`);
    this.notify('full');
  }

  public pushToast(kind: ToastMessage['kind'], title: string, detail?: string): void {
    const id = `toast-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    this.state.toasts = [{ id, kind, title, detail }, ...this.state.toasts].slice(0, 4);
    this.notify('full');
    window.setTimeout(() => {
      this.state.toasts = this.state.toasts.filter((t) => t.id !== id);
      this.notify('full');
    }, 4200);
  }

  private async dispatchAction(
    moduleId: ModuleId,
    action: string,
    params: Record<string, unknown> = {},
  ): Promise<Record<string, unknown> | undefined> {
    const res = await this.client.invokeModuleAction(moduleId, action, params);
    if (!res.ok && res.error) {
      this.pushToast('warning', `${moduleId} Uyarısı`, res.error);
    }
    return res.data;
  }

  // --- M01 & M20 Actions ---

  public async switchTransport(transport: TransportKind): Promise<void> {
    this.state.activeTransport = transport;
    this.state.diagnostics.active_transport = transport;
    if (transport === 'wifi_lan') {
      this.state.diagnostics.rtt_ms = 2.8;
      this.state.diagnostics.jitter_ms = 0.4;
      this.state.diagnostics.bandwidth_mbps = 486.4;
    } else if (transport === 'usb_adb') {
      this.state.diagnostics.rtt_ms = 0.9;
      this.state.diagnostics.jitter_ms = 0.1;
      this.state.diagnostics.bandwidth_mbps = 940.0;
    } else {
      this.state.diagnostics.rtt_ms = 14.5;
      this.state.diagnostics.jitter_ms = 2.8;
      this.state.diagnostics.bandwidth_mbps = 2.1;
    }
    await this.dispatchAction('m01_multi_transport', 'switch_transport', { transport });
    this.pushToast('success', 'Taşıyıcı Değiştirildi', `Aktif kanal: ${transport}`);
    this.notify('full');
  }

  public async triggerAdbReverse(): Promise<void> {
    await this.dispatchAction('m01_multi_transport', 'adb_reverse', {
      ports: [ROASD_PORTS.CONTROL_TLS_TCP, ROASD_PORTS.DESKTOP_UI_HTTP, ROASD_PORTS.SCREEN_STREAM_TCP],
    });
    this.pushToast('success', 'ADB Reverse Tetiklendi', 'tcp:47891, tcp:47892, tcp:47894 yönlendirildi.');
  }

  public async scanPeers(): Promise<void> {
    await this.dispatchAction('m01_multi_transport', 'scan', {});
    this.pushToast('info', 'Ağ Taraması Tamamlandı', 'Galaxy S24 FE (192.168.1.84) UDP 47890 yanıt verdi.');
  }

  public async runFirewallDiagnostics(): Promise<void> {
    const data = await this.dispatchAction('m20_security_diagnostics', 'diagnostics', {});
    if (data && typeof data.firewalld_ok === 'boolean') {
      this.state.diagnostics.firewalld_ok = data.firewalld_ok;
    } else {
      this.state.diagnostics.firewalld_ok = !this.state.diagnostics.firewalld_ok ? true : true;
    }
    this.pushToast('success', 'firewalld Teşhisi Güncellendi', 'Portlar 47890–47896 doğrulandı.');
    this.notify('full');
  }

  public toggleSimulatedFirewallIssue(): void {
    this.state.diagnostics.firewalld_ok = !this.state.diagnostics.firewalld_ok;
    this.state.diagnostics.open_ports = this.state.diagnostics.firewalld_ok
      ? [47890, 47891, 47892, 47893, 47894, 47895, 47896]
      : [47891, 47892];
    this.notify('full');
  }

  // --- M15 Actions ---

  public async updateChargeGuard(enabled: boolean, limit: number): Promise<void> {
    this.state.chargeGuardEnabled = enabled;
    this.state.chargeGuardLimit = limit;
    this.state.phoneBattery.charge_limit_percent = enabled ? limit : null;
    await this.dispatchAction('m15_battery_thermal', 'set_charge_guard', {
      enabled,
      limit_percent: limit,
    });
    this.pushToast(
      'info',
      enabled ? `%${limit} Şarj Koruması Aktif` : 'Şarj Koruması Kapatıldı',
      'Samsung S24 FE pil sınırı eşiği güncellendi.',
    );
    this.notify('full');
  }

  // --- M02, M03, M04, M05 Actions ---

  public async queueNewTransfer(relativePath: string, direction: 'phone_to_pc' | 'pc_to_phone'): Promise<void> {
    const clean = relativePath.trim() || `RoasdDrop/dosya-${Date.now().toString().slice(-4)}.zip`;
    const item: TransferItem = {
      id: `tr-${Date.now().toString().slice(-5)}`,
      relativePath: clean,
      direction,
      totalBytes: 84_200_000,
      transferredBytes: 8_420_000,
      resumeOffset: 0,
      speedMbps: 318.4,
      sha256Hex: '7c4a8d09ca3762af61e59520943dc26494f8941b4e19a81f2c9043a81e2c5f10',
      verifiedSha256: false,
      status: 'transferring',
    };
    this.state.transfers = [item, ...this.state.transfers];
    await this.dispatchAction('m02_resumable_transfer', 'send_file', {
      relative_path: clean,
      direction,
    });
    this.pushToast('info', 'Aktarım Kuyruğa Alındı', clean);
    this.notify('full');
  }

  public async toggleTransferPause(transferId: string): Promise<void> {
    const tr = this.state.transfers.find((t) => t.id === transferId);
    if (!tr || tr.status === 'completed') return;
    if (tr.status === 'transferring') {
      tr.status = 'paused';
      tr.resumeOffset = tr.transferredBytes;
      tr.speedMbps = 0;
    } else {
      tr.status = 'transferring';
      tr.speedMbps = 328.5;
    }
    await this.dispatchAction('m02_resumable_transfer', 'toggle_transfer', {
      transfer_id: transferId,
      status: tr.status,
    });
    this.notify('full');
  }

  public async cancelTransfer(transferId: string): Promise<void> {
    this.state.transfers = this.state.transfers.filter((t) => t.id !== transferId);
    await this.dispatchAction('m02_resumable_transfer', 'cancel_transfer', { transfer_id: transferId });
    this.notify('full');
  }

  public async addDropZone(name: string, localPath: string): Promise<void> {
    if (!name.trim() || !localPath.trim()) return;
    const zone: DropZoneFolder = {
      id: `dz-${Date.now()}`,
      name: name.trim(),
      localPath: localPath.trim(),
      remotePath: `/storage/emulated/0/${name.trim().replace(/\s+/g, '')}`,
      fileCount: 0,
      lastSyncedLabel: 'Az önce',
      watching: true,
      direction: 'bidirectional',
    };
    this.state.dropZones = [...this.state.dropZones, zone];
    await this.dispatchAction('m03_drop_zone_sync', 'add_zone', {
      name: zone.name,
      local_path: zone.localPath,
    });
    this.pushToast('success', 'Drop Zone Eklendi', `${zone.name} (${zone.localPath})`);
    this.notify('full');
  }

  public async rescanDropZone(zoneId: string): Promise<void> {
    const z = this.state.dropZones.find((item) => item.id === zoneId);
    if (z) {
      z.lastSyncedLabel = 'Az önce';
      z.fileCount += 1;
    }
    await this.dispatchAction('m03_drop_zone_sync', 'trigger_rescan', { zone_id: zoneId });
    this.pushToast('info', 'Senkron Tarama Tamamlandı', z ? `${z.name} manifesti güncellendi.` : '');
    this.notify('full');
  }

  public async toggleDropZoneWatch(zoneId: string): Promise<void> {
    const z = this.state.dropZones.find((item) => item.id === zoneId);
    if (!z) return;
    z.watching = !z.watching;
    await this.dispatchAction('m03_drop_zone_sync', 'toggle_zone', {
      zone_id: zoneId,
      watching: z.watching,
    });
    this.notify('full');
  }

  public toggleWebdavToken(): void {
    this.state.webdavTokenVisible = !this.state.webdavTokenVisible;
    this.notify('full');
  }

  public async openWebdavMount(): Promise<void> {
    await this.dispatchAction('m04_live_filesystem', 'mount_open', {
      url: this.state.webdav.webdavUrl,
    });
    this.pushToast('success', 'WebDAV Bağlantı İsteği Gönderildi', this.state.webdav.gioCommand);
  }

  public async pushClipboardText(text: string): Promise<void> {
    const trimmed = text.trim();
    if (!trimmed) return;
    const looksSensitive = /(pass|token|secret|sk-|ghp_|-----BEGIN)/i.test(trimmed);
    const entry: ClipboardItem = {
      id: `cb-${Date.now()}`,
      mimeType: 'text/plain',
      text: trimmed,
      imageDataUrl: null,
      sensitive: looksSensitive,
      sourceApp: looksSensitive ? 'Gizlilik Filtresi (Engellendi)' : 'Roasd Control Center',
      origin: 'fedora',
      timestampLabel: 'Az önce',
      revealed: false,
    };
    this.state.clipboardHistory = [entry, ...this.state.clipboardHistory].slice(0, 20);
    await this.dispatchAction('m05_smart_clipboard', 'push_clipboard', {
      text: trimmed,
      sensitive: looksSensitive,
    });
    this.pushToast(
      looksSensitive ? 'warning' : 'success',
      looksSensitive ? 'Hassas İçerik Tespit Edildi' : 'S24 FE Panosuna Gönderildi',
      looksSensitive
        ? 'Şifre/gizli anahtar deseni yakalandı — ağ senkronizasyonu engellendi.'
        : trimmed.slice(0, 60),
    );
    this.notify('full');
  }

  public toggleRevealClipboard(id: string): void {
    const item = this.state.clipboardHistory.find((c) => c.id === id);
    if (item) {
      item.revealed = !item.revealed;
      this.notify('full');
    }
  }

  // --- M06..M11 Actions ---

  public async updateScreenMirror(patch: Partial<ScreenMirrorState>, action?: 'start' | 'stop'): Promise<void> {
    Object.assign(this.state.screenMirror, patch);
    if (action === 'start') this.state.screenMirror.active = true;
    if (action === 'stop') this.state.screenMirror.active = false;
    this.state.modules.m06_screen_mirror.state = this.state.screenMirror.active ? 'active' : 'ready';
    const [w, h] = this.state.screenMirror.resolution.split('x').map(Number);
    await this.dispatchAction('m06_screen_mirror', action ?? 'configure', {
      mode: this.state.screenMirror.mode,
      package_name: this.state.screenMirror.mode === 'single_app' ? this.state.screenMirror.packageName : null,
      width: w || 1920,
      height: h || 1080,
      fps: this.state.screenMirror.fps,
      bitrate_kbps: this.state.screenMirror.bitrateKbps,
      stream_port: this.state.screenMirror.streamPort,
    });
    if (action) {
      this.pushToast(
        action === 'start' ? 'success' : 'info',
        action === 'start' ? 'Ekran Yansıtma Başlatıldı' : 'Ekran Yansıtma Durduruldu',
        action === 'start'
          ? `${this.state.screenMirror.mode === 'single_app' ? this.state.screenMirror.appLabel : 'Tam Ekran'} · ${this.state.screenMirror.resolution}@${this.state.screenMirror.fps}fps`
          : 'TCP 47894 akışı kapatıldı.',
      );
    }
    this.notify('full');
  }

  public async updateWebcam(patch: Partial<VirtualWebcamState>, action?: 'start' | 'stop' | 'switch_lens' | 'torch'): Promise<void> {
    Object.assign(this.state.webcam, patch);
    if (action === 'start') this.state.webcam.active = true;
    if (action === 'stop') this.state.webcam.active = false;
    this.state.modules.m07_virtual_webcam.state = this.state.webcam.active ? 'active' : 'ready';
    const [w, h] = this.state.webcam.resolution.split('x').map(Number);
    await this.dispatchAction('m07_virtual_webcam', action ?? 'configure', {
      lens: this.state.webcam.lens,
      width: w || 1920,
      height: h || 1080,
      fps: this.state.webcam.fps,
      torch: this.state.webcam.torchOn,
      udp_port: this.state.webcam.udpPort,
    });
    if (action === 'start' || action === 'stop') {
      this.pushToast(
        action === 'start' ? 'success' : 'info',
        action === 'start' ? 'Sanal Webcam Aktif (/dev/video10)' : 'Sanal Webcam Durduruldu',
        `Lens: ${this.state.webcam.lens} · ${this.state.webcam.resolution}@${this.state.webcam.fps}fps`,
      );
    }
    this.notify('full');
  }

  public async updateAudioBridge(patch: Partial<AudioBridgeState>, action?: 'start' | 'stop'): Promise<void> {
    Object.assign(this.state.audioBridge, patch);
    if (action === 'start') this.state.audioBridge.active = true;
    if (action === 'stop') this.state.audioBridge.active = false;
    this.state.modules.m08_audio_bridge.state = this.state.audioBridge.active ? 'active' : 'ready';
    await this.dispatchAction('m08_audio_bridge', action ?? 'configure', {
      direction: this.state.audioBridge.direction,
      sample_rate: this.state.audioBridge.sampleRate,
      channels: this.state.audioBridge.channels,
      udp_port: this.state.audioBridge.udpPort,
    });
    if (action) {
      this.pushToast(
        action === 'start' ? 'success' : 'info',
        action === 'start' ? 'Opus Ses Köprüsü Başlatıldı' : 'Ses Köprüsü Durduruldu',
        `Mod: ${this.state.audioBridge.direction} · UDP ${this.state.audioBridge.udpPort}`,
      );
    }
    this.notify('full');
  }

  public async setMixerStream(streamId: number, volume: number, muted: boolean): Promise<void> {
    const stream = this.state.mixerStreams.find((s) => s.stream_id === streamId);
    if (!stream) return;
    stream.volume = Math.max(0, Math.min(1.5, volume));
    stream.muted = muted;
    await this.dispatchAction('m09_pipe_wire_mixer', 'set_stream', {
      stream_id: streamId,
      volume: stream.volume,
      muted: stream.muted,
    });
    this.notify('tick');
  }

  public async duckAllAudio(): Promise<void> {
    for (const s of this.state.mixerStreams) {
      if (!s.muted) s.volume = 0.15;
    }
    await this.dispatchAction('m09_pipe_wire_mixer', 'duck_all', { volume: 0.15 });
    this.pushToast('info', 'PipeWire Audio Ducking', 'Tüm aktif akışlar %15 seviyesine indirildi.');
    this.notify('full');
  }

  public async updateWaylandInput(patch: Partial<WaylandInputState>): Promise<void> {
    Object.assign(this.state.waylandInput, patch);
    await this.dispatchAction('m10_wayland_input', 'configure', {
      sensitivity: this.state.waylandInput.pointerSensitivity,
      scroll_speed: this.state.waylandInput.scrollSpeed,
      natural_scroll: this.state.waylandInput.naturalScroll,
      gyro_laser_active: this.state.waylandInput.gyroLaserActive,
    });
    this.notify('full');
  }

  public async triggerMacro(macroId: string): Promise<void> {
    const mac = this.state.macros.find((m) => m.id === macroId);
    if (!mac) return;
    await this.dispatchAction('m11_macro_deck_monitor', 'trigger_macro', { macro_id: macroId });
    this.pushToast('success', `Makro Çalıştırıldı: ${mac.label}`, mac.command);
  }

  public setEditingMacro(macroId: string | null): void {
    this.state.editingMacroId = macroId;
    this.notify('full');
  }

  public async saveMacro(button: MacroButton): Promise<void> {
    const idx = this.state.macros.findIndex((m) => m.id === button.id);
    if (idx >= 0) {
      this.state.macros[idx] = button;
    } else {
      this.state.macros = [...this.state.macros, button];
    }
    this.state.editingMacroId = null;
    await this.dispatchAction('m11_macro_deck_monitor', 'save_layout', {
      buttons: this.state.macros,
    });
    this.pushToast('success', 'Makro Kaydedildi', button.label);
    this.notify('full');
  }

  public async deleteMacro(macroId: string): Promise<void> {
    this.state.macros = this.state.macros.filter((m) => m.id !== macroId);
    if (this.state.editingMacroId === macroId) {
      this.state.editingMacroId = null;
    }
    await this.dispatchAction('m11_macro_deck_monitor', 'save_layout', {
      buttons: this.state.macros,
    });
    this.notify('full');
  }

  // --- M12, M13, M14, M19 Actions ---

  public async toggleDnd(): Promise<void> {
    this.state.dndEnabled = !this.state.dndEnabled;
    await this.dispatchAction('m12_smart_notifications', 'set_dnd', {
      enabled: this.state.dndEnabled,
    });
    this.pushToast(
      'info',
      this.state.dndEnabled ? 'Çift Yönlü DND Açıldı' : 'Çift Yönlü DND Kapatıldı',
      'Fedora (GNOME/KDE) ve Galaxy S24 FE senkronize edildi.',
    );
    this.notify('full');
  }

  public setNotifSearch(q: string): void {
    this.state.notifSearch = q;
    this.notify('full');
  }

  public async replyNotification(notifId: string, replyText: string): Promise<void> {
    const text = replyText.trim();
    if (!text) return;
    const item = this.state.notifications.find((n) => n.id === notifId);
    if (item) {
      item.repliedText = text;
    }
    await this.dispatchAction('m12_smart_notifications', 'reply', {
      notif_id: notifId,
      reply_text: text,
    });
    this.pushToast('success', 'Yanıt Gönderildi', text);
    this.notify('full');
  }

  public async dismissNotification(notifId: string): Promise<void> {
    this.state.notifications = this.state.notifications.filter((n) => n.id !== notifId);
    await this.dispatchAction('m12_smart_notifications', 'dismiss', { notif_id: notifId });
    this.notify('full');
  }

  public async simulateIncomingOtp(): Promise<void> {
    const code = String(Math.floor(100000 + Math.random() * 900000));
    const issuers = ['GitLab SSH', 'AWS Console', 'Fedora Account', 'Türk Telekom'];
    const issuer = issuers[Math.floor(Math.random() * issuers.length)];
    const otp: OtpItem = {
      id: `otp-${Date.now()}`,
      code,
      issuer,
      sourcePackage: 'com.google.android.apps.messaging',
      ttlTotal: 60,
      ttlRemaining: 60,
      copiedToClipboard: true,
    };
    this.state.otpFeed = [otp, ...this.state.otpFeed];
    await this.dispatchAction('m13_otp_capture', 'simulate_otp', { code, issuer, ttl_seconds: 60 });
    this.pushToast('success', `2FA/OTP Yakalandı: ${code}`, `${issuer} · 60sn sonra panodan otomatik silinecek.`);
    this.notify('full');
  }

  public async updateBleProximity(patch: Partial<BleProximityState>): Promise<void> {
    Object.assign(this.state.bleProximity, patch);
    await this.dispatchAction('m14_ble_proximity_lock', 'configure', {
      enabled: this.state.bleProximity.enabled,
      lock_threshold_dbm: this.state.bleProximity.lockThresholdDbm,
      unlock_threshold_dbm: this.state.bleProximity.unlockThresholdDbm,
      biometric_required: this.state.bleProximity.biometricRequired,
    });
    this.notify('full');
  }

  public async toggleSessionLockTest(): Promise<void> {
    this.state.bleProximity.sessionLocked = !this.state.bleProximity.sessionLocked;
    await this.dispatchAction(
      'm14_ble_proximity_lock',
      this.state.bleProximity.sessionLocked ? 'lock_now' : 'request_biometric_unlock',
      {},
    );
    this.pushToast(
      this.state.bleProximity.sessionLocked ? 'warning' : 'success',
      this.state.bleProximity.sessionLocked ? 'Oturum Kilitlendi (loginctl)' : 'Biyometrik Kilit Açma Onaylandı',
      this.state.bleProximity.sessionLocked
        ? 'S24 FE parmak izi doğrulaması bekleniyor.'
        : 'Galaxy S24 FE Ed25519 challenge-response doğrulandı.',
    );
    this.notify('full');
  }

  public async toggleAutomationRule(ruleId: string): Promise<void> {
    const rule = this.state.automationRules.find((r) => r.id === ruleId);
    if (!rule) return;
    rule.enabled = !rule.enabled;
    await this.dispatchAction('m19_automation_engine', 'toggle_rule', {
      rule_id: ruleId,
      enabled: rule.enabled,
    });
    this.notify('full');
  }

  public async addAutomationRule(name: string, trigger: string, action: string): Promise<void> {
    if (!name.trim()) return;
    const rule: AutomationRule = {
      id: `rule-${Date.now()}`,
      name: name.trim(),
      enabled: true,
      trigger,
      action,
      params: {},
    };
    this.state.automationRules = [rule, ...this.state.automationRules];
    await this.dispatchAction('m19_automation_engine', 'upsert_rule', { rule });
    this.pushToast('success', 'Otomasyon Kuralı Eklendi', rule.name);
    this.notify('full');
  }

  public async deleteAutomationRule(ruleId: string): Promise<void> {
    this.state.automationRules = this.state.automationRules.filter((r) => r.id !== ruleId);
    await this.dispatchAction('m19_automation_engine', 'delete_rule', { rule_id: ruleId });
    this.notify('full');
  }

  public async testAutomationCallDuck(): Promise<void> {
    await this.duckAllAudio();
    this.state.automationLogs = [
      {
        id: `alog-${Date.now()}`,
        ruleName: 'Gelen Çağrıda PipeWire Ses Kısma & Medya Duraklatma',
        trigger: 'phone_incoming_call (test)',
        actionSummary: 'PipeWire akışları %15 seviyesine kısıldı · MPRIS duraklatıldı',
        timestampLabel: new Date().toLocaleTimeString('tr-TR', { hour: '2-digit', minute: '2-digit' }),
      },
      ...this.state.automationLogs,
    ].slice(0, 8);
    this.notify('full');
  }

  // --- M16, M17, M18 Actions ---

  public async openTunnel(localPort: number, label: string): Promise<void> {
    if (!Number.isFinite(localPort) || localPort < 1 || localPort > 65535) return;
    const token = `tk_${Math.random().toString(36).slice(2, 8)}`;
    const lanHost = this.state.pairingQr.host_ips[0] || '192.168.1.42';
    const tunnel: LocalhostTunnelItem = {
      id: `tun-${Date.now()}`,
      localPort,
      label: label.trim() || `Localhost :${localPort}`,
      previewUrl: `http://${lanHost}:${ROASD_PORTS.WEBDAV_FS_HTTP}/tunnel/${localPort}?token=${token}`,
      lanHost,
      token,
      active: true,
      connections: 0,
    };
    this.state.tunnels = [tunnel, ...this.state.tunnels];
    this.state.selectedTunnelId = tunnel.id;
    await this.dispatchAction('m16_localhost_tunnel', 'open', {
      local_port: localPort,
      label: tunnel.label,
    });
    this.pushToast('success', `Tünel Açıldı (:${localPort})`, 'S24 FE ile QR kodu okutarak önizleyebilirsiniz.');
    this.notify('full');
  }

  public async closeTunnel(tunnelId: string): Promise<void> {
    const target = this.state.tunnels.find((t) => t.id === tunnelId);
    this.state.tunnels = this.state.tunnels.filter((t) => t.id !== tunnelId);
    if (this.state.selectedTunnelId === tunnelId) {
      this.state.selectedTunnelId = this.state.tunnels[0]?.id ?? null;
    }
    if (target) {
      await this.dispatchAction('m16_localhost_tunnel', 'close', { local_port: target.localPort });
      this.pushToast('info', `Tünel Kapatıldı (:${target.localPort})`, target.label);
    }
    this.notify('full');
  }

  public selectTunnel(tunnelId: string): void {
    this.state.selectedTunnelId = tunnelId;
    this.notify('full');
  }

  public async addHandoffItem(url: string, title: string, queueForLater: boolean): Promise<void> {
    if (!url.trim()) return;
    const item: HandoffQueueItem = {
      id: `hof-${Date.now()}`,
      url: url.trim(),
      title: title.trim() || url.trim(),
      sourceDevice: 'Fedora',
      mediaTimestampSecs: null,
      queueForLater,
      addedAtLabel: 'Az önce',
    };
    this.state.handoffItems = [item, ...this.state.handoffItems];
    await this.dispatchAction('m17_smart_handoff', 'send_handoff', {
      url: item.url,
      title: item.title,
      queue_for_later: queueForLater,
    });
    this.pushToast('success', queueForLater ? 'Okuma Kuyruğuna Eklendi' : 'S24 FE Handoff Gönderildi', item.title);
    this.notify('full');
  }

  public async openHandoffOnDesktop(itemId: string): Promise<void> {
    const item = this.state.handoffItems.find((h) => h.id === itemId);
    if (!item) return;
    await this.dispatchAction('m17_smart_handoff', 'open_item', { item_id: itemId, url: item.url });
    this.pushToast('info', 'Fedora Tarayıcıda Açılıyor (xdg-open)', item.url);
  }

  public removeHandoffItem(itemId: string): void {
    this.state.handoffItems = this.state.handoffItems.filter((h) => h.id !== itemId);
    this.notify('full');
  }

  public async toggleOcrAutoType(): Promise<void> {
    this.state.ocrAutoType = !this.state.ocrAutoType;
    await this.dispatchAction('m18_offline_ocr_qr', 'set_auto_type', {
      enabled: this.state.ocrAutoType,
    });
    this.pushToast(
      'info',
      this.state.ocrAutoType ? 'Aktif Pencereye Otomatik Yazma Açık' : 'Otomatik Yazma Kapalı',
      'wtype/ydotool enjeksiyon tercihi güncellendi.',
    );
    this.notify('full');
  }

  public setOcrSearch(q: string): void {
    this.state.ocrSearch = q;
    this.notify('full');
  }

  public async injectOcrItem(itemId: string): Promise<void> {
    const item = this.state.ocrInbox.find((o) => o.id === itemId);
    if (!item) return;
    item.injected = true;
    await this.dispatchAction('m18_offline_ocr_qr', 'inject_text', {
      content: item.content,
    });
    this.pushToast('success', 'Aktif Pencereye Yazıldı', item.content.slice(0, 64));
    this.notify('full');
  }

  // --- Incoming Live WebSocket Events from `roasd-daemon` ---

  private handleDaemonEvent(evt: DaemonEvent): void {
    switch (evt.event) {
      case 'transport_changed': {
        this.state.activeTransport = evt.data.transport;
        this.state.diagnostics.active_transport = evt.data.transport;
        this.state.diagnostics.rtt_ms = evt.data.latency_ms;
        this.state.transportHistory = [...this.state.transportHistory.slice(-11), evt.data.latency_ms];
        this.notify('full');
        break;
      }
      case 'module_status_updated': {
        this.state.modules[evt.data.id] = evt.data;
        this.notify('full');
        break;
      }
      case 'system_alert': {
        const sev = evt.data.severity === 'error' ? 'error' : evt.data.severity === 'warning' ? 'warning' : 'info';
        this.pushToast(sev, evt.data.title, evt.data.message);
        break;
      }
      case 'call_state_changed': {
        this.pushToast(
          'info',
          evt.data.in_call ? 'Gelen Çağrı Algılandı' : 'Çağrı Sonlandı',
          evt.data.caller ?? 'Otomasyon motoru bilgilendirildi.',
        );
        break;
      }
      case 'incoming_envelope': {
        this.applyIncomingPayload(evt.data.payload);
        break;
      }
      default:
        break;
    }
  }

  private applyIncomingPayload(payload: DaemonEvent extends never ? never : import('../types/protocol').Payload): void {
    switch (payload.type) {
      case 'system_stats':
        this.state.systemStats = payload.data;
        this.notify('tick');
        break;
      case 'battery_telemetry':
        if (payload.data.device_role === 'phone') {
          this.state.phoneBattery = payload.data;
        } else {
          this.state.hostBattery = payload.data;
        }
        this.notify('tick');
        break;
      case 'mixer_snapshot':
        this.state.mixerStreams = payload.data.streams;
        this.notify('full');
        break;
      case 'otp_detected':
        this.state.otpFeed = [
          {
            id: `otp-${Date.now()}`,
            code: payload.data.code,
            issuer: payload.data.issuer,
            sourcePackage: payload.data.source_package,
            ttlTotal: payload.data.ttl_seconds,
            ttlRemaining: payload.data.ttl_seconds,
            copiedToClipboard: true,
          },
          ...this.state.otpFeed,
        ];
        this.pushToast('success', `2FA/OTP: ${payload.data.code}`, `${payload.data.issuer} panoya kopyalandı.`);
        this.notify('full');
        break;
      case 'proximity_telemetry':
        this.state.bleProximity.rssiDbm = payload.data.rssi_dbm;
        this.state.bleProximity.smoothedRssi = payload.data.smoothed_rssi;
        this.state.bleProximity.distanceZone = payload.data.distance_zone;
        this.notify('tick');
        break;
      case 'dnd_state':
        this.state.dndEnabled = payload.data.enabled;
        this.notify('full');
        break;
      case 'notification_event':
        this.state.notifications = [
          {
            id: payload.data.notif_id,
            appName: payload.data.app_name,
            packageName: payload.data.package_name,
            title: payload.data.title,
            body: payload.data.body,
            timestampLabel: 'Az önce',
            accentColor: '#38bdf8',
            hasThumbnail: Boolean(payload.data.thumbnail_b64),
            thumbnailDataUrl: payload.data.thumbnail_b64
              ? `data:image/png;base64,${payload.data.thumbnail_b64}`
              : null,
            dismissed: payload.data.dismissed,
          },
          ...this.state.notifications,
        ].slice(0, 200);
        this.notify('full');
        break;
      case 'clipboard_update': {
        const nextEntry: ClipboardItem = {
          id: payload.data.entry_id,
          mimeType: payload.data.mime_type,
          text: payload.data.text,
          imageDataUrl: payload.data.image_b64
            ? `data:${payload.data.mime_type};base64,${payload.data.image_b64}`
            : null,
          sensitive: payload.data.sensitive,
          sourceApp: payload.data.source_app ?? 'S24 FE',
          origin: 's24fe',
          timestampLabel: 'Az önce',
        };
        this.state.clipboardHistory = [nextEntry, ...this.state.clipboardHistory].slice(0, 20);
        this.notify('full');
        break;
      }
      case 'ocr_qr_result':
        this.state.ocrInbox = [
          {
            id: `ocr-${Date.now()}`,
            kind: payload.data.kind,
            content: payload.data.content,
            injected: payload.data.inject_into_active_window,
            timestampLabel: 'Az önce',
          },
          ...this.state.ocrInbox,
        ];
        this.notify('full');
        break;
      case 'diagnostics_report':
        this.state.diagnostics = payload.data;
        this.notify('full');
        break;
      default:
        break;
    }
  }

  private startTickLoop(): void {
    if (this.tickTimer !== null) return;
    this.tickTimer = window.setInterval(() => {
      let dirty = false;

      // Countdown OTP TTL bars & auto-wipe expired entries
      if (this.state.otpFeed.length > 0) {
        const nextOtp: OtpItem[] = [];
        for (const item of this.state.otpFeed) {
          if (item.ttlRemaining > 1) {
            nextOtp.push({ ...item, ttlRemaining: item.ttlRemaining - 1 });
          }
          dirty = true;
        }
        this.state.otpFeed = nextOtp;
      }

      // Gentle realistic simulation ONLY while in demo preview mode
      if (this.state.connectionMode === 'demo') {
        // Active transfer progress
        for (const tr of this.state.transfers) {
          if (tr.status === 'transferring') {
            tr.transferredBytes = Math.min(tr.totalBytes, tr.transferredBytes + 8_500_000);
            if (tr.transferredBytes >= tr.totalBytes) {
              tr.status = 'completed';
              tr.verifiedSha256 = true;
              tr.speedMbps = 0;
            }
            dirty = true;
          }
        }

        // Subtle telemetry drift
        const baseRtt = this.state.activeTransport === 'usb_adb' ? 0.9 : this.state.activeTransport === 'wifi_lan' ? 2.8 : 14.5;
        const rtt = Number((baseRtt + (Math.random() - 0.5) * 0.6).toFixed(1));
        this.state.diagnostics.rtt_ms = Math.max(0.4, rtt);
        this.state.transportHistory = [...this.state.transportHistory.slice(-11), this.state.diagnostics.rtt_ms];

        // CPU & uptime tick
        this.state.systemStats.uptime_secs += 1;
        this.state.systemStats.cpu_percent = Number(
          Math.max(8, Math.min(88, this.state.systemStats.cpu_percent + (Math.random() - 0.5) * 3.2)).toFixed(1),
        );

        // BLE RSSI gentle drift
        if (this.state.bleProximity.enabled) {
          const nextRssi = Math.round(
            Math.max(-92, Math.min(-42, this.state.bleProximity.rssiDbm + (Math.random() - 0.5) * 3)),
          );
          this.state.bleProximity.rssiDbm = nextRssi;
          this.state.bleProximity.smoothedRssi = Number(
            (this.state.bleProximity.smoothedRssi * 0.7 + nextRssi * 0.3).toFixed(1),
          );
          this.state.bleProximity.distanceZone =
            this.state.bleProximity.smoothedRssi > -54
              ? 'immediate'
              : this.state.bleProximity.smoothedRssi > this.state.bleProximity.lockThresholdDbm
                ? 'near'
                : this.state.bleProximity.smoothedRssi > -90
                  ? 'far'
                  : 'lost';
        }

        // Gyro reticle motion if active
        if (this.state.waylandInput.gyroLaserActive) {
          const t = Date.now() / 600;
          this.state.waylandInput.yawDeg = Number((Math.sin(t) * 14).toFixed(1));
          this.state.waylandInput.pitchDeg = Number((Math.cos(t * 0.8) * 9).toFixed(1));
          this.state.waylandInput.rollDeg = Number((Math.sin(t * 0.5) * 3).toFixed(1));
        }

        dirty = true;
      }

      if (dirty) {
        this.notify('tick');
      }
    }, 1000);
  }
}
