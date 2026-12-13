import { ConnectionMode, RoasdClient } from '../api/client';
import {
  ALL_MODULE_IDS,
  AudioAppStream,
  AudioBridgeState,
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
  Payload,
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
import { copyToClipboard, transportLabel } from '../ui/format';

export interface AppState {
  connectionMode: ConnectionMode;
  activeSection: SectionId;
  theme: 'dark' | 'light';
  qrModalOpen: boolean;
  localDevice: DeviceInfo;
  connectedPeer: DeviceInfo | null;
  modules: Record<ModuleId, ModuleStatus>;

  // Bağlantı ve Ağ
  activeTransport: TransportKind;
  diagnostics: DiagnosticsReport;
  firewallRepairCmd: string;
  pairingQr: PairingQrPayload;

  // Pil
  phoneBattery: BatteryTelemetry;
  hostBattery: BatteryTelemetry;
  chargeGuardEnabled: boolean;
  chargeGuardLimit: number;

  // Dosya ve Pano
  transfers: TransferItem[];
  dropZones: DropZoneFolder[];
  webdav: WebDavMountState;
  clipboardPrivacyFilter: boolean;
  clipboardHistory: ClipboardItem[];

  // Ekran ve Ses
  screenMirror: ScreenMirrorState;
  webcam: VirtualWebcamState;
  audioBridge: AudioBridgeState;
  mixerStreams: AudioAppStream[];
  waylandInput: WaylandInputState;
  macros: MacroButton[];
  systemStats: SystemStats;

  // Akıllı Araçlar
  dndEnabled: boolean;
  notifications: NotificationItem[];
  otpFeed: OtpItem[];
  bleProximity: BleProximityState;
  tunnels: LocalhostTunnelItem[];
  selectedTunnelId: string | null;
  handoffItems: HandoffQueueItem[];
  ocrAutoType: boolean;
  ocrInbox: OcrQrInboxItem[];
  automationRules: AutomationRule[];

  // Fallback toasts
  toasts: ToastMessage[];
}

function createInitialModules(): Record<ModuleId, ModuleStatus> {
  const map = {} as Record<ModuleId, ModuleStatus>;
  ALL_MODULE_IDS.forEach((id, idx) => {
    map[id] = {
      id,
      number: idx + 1,
      title: '',
      state: 'ready',
      enabled: true,
      summary: '',
      metrics: {},
    };
  });
  return map;
}

function createFallbackPairingQr(): PairingQrPayload {
  const expires = new Date(Date.now() + 5 * 60 * 1000).toISOString();
  const nonce = (Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 10)).toUpperCase();
  return {
    device_id: 'desktop-local',
    name: 'Masaüstü Bilgisayar',
    host_ips: ['127.0.0.1'],
    port: ROASD_PORTS.CONTROL_TLS_TCP,
    public_key_b64: '',
    fingerprint: '',
    pairing_nonce: nonce,
    expires_at: expires,
  };
}

function createInitialState(): AppState {
  const savedTheme =
    typeof window !== 'undefined' && window.localStorage.getItem('roasd-theme') === 'dark'
      ? 'dark'
      : 'light';

  return {
    connectionMode: 'connecting',
    activeSection: 'overview',
    theme: savedTheme,
    qrModalOpen: false,
    localDevice: {
      device_id: 'desktop-local',
      name: 'Bilgisayarım',
      os: 'Linux Masaüstü',
      model: 'Masaüstü',
      public_key_b64: '',
      fingerprint: '',
      protocol_version: 1,
    },
    connectedPeer: null,
    modules: createInitialModules(),

    activeTransport: 'wifi_lan',
    diagnostics: {
      firewalld_ok: true,
      open_ports: [47890, 47891, 47892, 47893, 47894, 47895, 47896],
      active_transport: 'wifi_lan',
      rtt_ms: 0,
      jitter_ms: 0,
      bandwidth_mbps: 0,
    },
    firewallRepairCmd:
      'sudo firewall-cmd --permanent --add-port=47890/udp --add-port=47891/tcp --add-port=47893-47894/tcp --add-port=47895-47896/udp && sudo firewall-cmd --reload',
    pairingQr: createFallbackPairingQr(),

    phoneBattery: {
      device_role: 'phone',
      percent: 0,
      charging: false,
      current_ma: 0,
      voltage_mv: 0,
      temperature_c: 0,
      charge_limit_percent: 80,
    },
    hostBattery: {
      device_role: 'laptop',
      percent: 88,
      charging: false,
      current_ma: 0,
      voltage_mv: 0,
      temperature_c: 0,
      charge_limit_percent: null,
    },
    chargeGuardEnabled: true,
    chargeGuardLimit: 80,

    transfers: [],
    dropZones: [
      {
        id: 'dz-1',
        name: 'RoasdDrop',
        localPath: '~/RoasdDrop',
        fileCount: 0,
        lastSyncedLabel: 'Hazır',
        watching: true,
      },
      {
        id: 'dz-2',
        name: 'Ekran Görüntüleri',
        localPath: '~/Pictures/RoasdScreenshots',
        fileCount: 0,
        lastSyncedLabel: 'Hazır',
        watching: true,
      },
    ],
    webdav: {
      running: true,
      webdavUrl: `http://127.0.0.1:${ROASD_PORTS.WEBDAV_FS_HTTP}/roasd`,
      rootLabel: 'Telefon Dosyaları',
    },
    clipboardPrivacyFilter: true,
    clipboardHistory: [],

    screenMirror: {
      active: false,
      mode: 'full_screen',
      packageName: 'com.whatsapp',
      appLabel: 'WhatsApp',
      resolution: '1920x1080',
      fps: 60,
      bitrateKbps: 12000,
      streamPort: ROASD_PORTS.SCREEN_STREAM_TCP,
    },
    webcam: {
      active: false,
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
      udpPort: ROASD_PORTS.AUDIO_BRIDGE_UDP,
    },
    mixerStreams: [
      { stream_id: 42, app_name: 'Tarayıcı', media_name: 'Medya Oynatıcı', volume: 0.85, muted: false },
      { stream_id: 57, app_name: 'Müzik', media_name: 'Arka Plan Sesi', volume: 0.65, muted: false },
      { stream_id: 68, app_name: 'İletişim', media_name: 'Sesli Görüşme', volume: 1.0, muted: false },
    ],
    waylandInput: {
      pointerSensitivity: 1.2,
      naturalScroll: true,
      gyroLaserActive: false,
    },
    macros: [
      { id: 'mac-1', label: 'Ekranı Kilitle', icon: 'lock', color: '#2563eb', command: 'loginctl lock-session', row: 0, col: 0 },
      { id: 'mac-2', label: 'Mikrofon Sustur', icon: 'mic', color: '#0891b2', command: 'wpctl set-mute @DEFAULT_AUDIO_SOURCE@ toggle', row: 0, col: 1 },
      { id: 'mac-3', label: 'Terminal Aç', icon: 'cpu', color: '#334155', command: 'ptyxis || konsole', row: 0, col: 2 },
      { id: 'mac-4', label: 'Ekran Görüntüsü', icon: 'camera', color: '#0d9488', command: 'grim -g "$(slurp)" - | wl-copy', row: 0, col: 3 },
      { id: 'mac-5', label: 'Oynat / Duraklat', icon: 'play', color: '#7c3aed', command: 'playerctl play-pause', row: 1, col: 0 },
      { id: 'mac-6', label: 'Rahatsız Etme', icon: 'bell', color: '#d97706', command: 'roasd-cli dnd toggle', row: 1, col: 1 },
    ],
    systemStats: {
      cpu_percent: 18.0,
      ram_used_mb: 6144,
      ram_total_mb: 16384,
      disk_used_gb: 120,
      disk_total_gb: 512,
      cpu_temp_c: null,
      uptime_secs: 3600,
    },

    dndEnabled: false,
    notifications: [],
    otpFeed: [],
    bleProximity: {
      enabled: false,
      distanceZone: 'near',
      biometricRequired: true,
      sessionLocked: false,
    },
    tunnels: [],
    selectedTunnelId: null,
    handoffItems: [],
    ocrAutoType: true,
    ocrInbox: [],
    automationRules: [
      {
        id: 'rule-call-duck',
        name: 'Gelen aramada bilgisayar sesini kıs',
        enabled: true,
        trigger: 'phone_incoming_call',
        action: 'pipewire_duck_and_pause',
        params: { duck_volume: 0.15, restore_on_hangup: true },
      },
      {
        id: 'rule-fullscreen-dnd',
        name: 'Tam ekran sunumda telefonu sessize al',
        enabled: true,
        trigger: 'desktop_fullscreen_changed',
        action: 'set_phone_dnd',
        params: { enabled: true },
      },
      {
        id: 'rule-charge-80',
        name: 'Pil %80 olunca bildirim gönder',
        enabled: true,
        trigger: 'phone_battery_threshold',
        action: 'desktop_notify',
        params: { threshold_percent: 80 },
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
      this.applyStatusSnapshot(res.status, res.modules);
      await this.hydrateLiveModules();
      this.notify('full');
    } else {
      this.notify('full');
    }
  }

  public async reconnectDaemon(): Promise<void> {
    const res = await this.client.probeAndConnect();
    if (res.live) {
      this.applyStatusSnapshot(res.status, res.modules);
      await this.hydrateLiveModules();
      this.pushToast('success', 'Bağlantı kuruldu', 'Servis verileri güncellendi.');
    } else {
      this.pushToast('warning', 'Servis yanıt vermiyor', 'Arka plan servisi çalıştırıldığında otomatik bağlanır.');
    }
    this.notify('full');
  }

  private applyStatusSnapshot(
    status?: import('../types/protocol').DaemonStatusResponse,
    modules?: ModuleStatus[],
  ): void {
    if (status?.local_device) {
      this.state.localDevice = status.local_device;
    }
    if ('connected_peer' in (status ?? {})) {
      this.state.connectedPeer = status?.connected_peer ?? null;
    }
    if (status?.active_transport) {
      this.state.activeTransport = status.active_transport;
      this.state.diagnostics.active_transport = status.active_transport;
    }
    if (typeof status?.latency_ms === 'number') {
      this.state.diagnostics.rtt_ms = status.latency_ms;
    }
    if (modules && modules.length > 0) {
      for (const mod of modules) {
        this.state.modules[mod.id] = mod;
      }
    }
  }

  private async hydrateLiveModules(): Promise<void> {
    const [diag, batt, mixer, stats, tunnels, clip, zones, rules, handoff, ocr, notif] = await Promise.all([
      this.client.invokeModuleAction('m20_security_diagnostics', 'diagnostics', {}),
      this.client.invokeModuleAction('m15_battery_thermal', 'get_telemetry', {}),
      this.client.invokeModuleAction('m09_pipe_wire_mixer', 'list_streams', {}),
      this.client.invokeModuleAction('m11_macro_deck_monitor', 'get_stats', {}),
      this.client.invokeModuleAction('m16_localhost_tunnel', 'list_tunnels', {}),
      this.client.invokeModuleAction('m05_smart_clipboard', 'list_history', {}),
      this.client.invokeModuleAction('m03_drop_zone_sync', 'list_zones', {}),
      this.client.invokeModuleAction('m19_automation_engine', 'list_rules', {}),
      this.client.invokeModuleAction('m17_smart_handoff', 'list_queue', {}),
      this.client.invokeModuleAction('m18_offline_ocr_qr', 'list_history', {}),
      this.client.invokeModuleAction('m12_smart_notifications', 'get_archive', {}),
    ]);

    if (diag.ok && diag.data && typeof diag.data.firewalld_ok === 'boolean') {
      this.state.diagnostics.firewalld_ok = diag.data.firewalld_ok;
    }

    if (batt.ok && batt.data) {
      const phone = batt.data.phone as BatteryTelemetry | undefined;
      const laptop = batt.data.laptop as BatteryTelemetry | undefined;
      if (phone && typeof phone.percent === 'number') this.state.phoneBattery = phone;
      if (laptop && typeof laptop.percent === 'number') this.state.hostBattery = laptop;
      const cfg = batt.data.config as { charge_limit_percent?: number | null } | undefined;
      if (cfg && typeof cfg.charge_limit_percent === 'number') {
        this.state.chargeGuardEnabled = cfg.charge_limit_percent > 0 && cfg.charge_limit_percent < 100;
        this.state.chargeGuardLimit = cfg.charge_limit_percent;
      }
    }

    if (mixer.ok && mixer.data && Array.isArray(mixer.data.streams)) {
      this.state.mixerStreams = mixer.data.streams as AudioAppStream[];
    }

    if (stats.ok && stats.data) {
      const s = (stats.data.stats ?? stats.data) as Partial<SystemStats>;
      if (typeof s.cpu_percent === 'number') {
        this.state.systemStats = { ...this.state.systemStats, ...s };
      }
    }

    if (tunnels.ok && tunnels.data && Array.isArray(tunnels.data.tunnels)) {
      const list = tunnels.data.tunnels as Array<Record<string, unknown>>;
      this.state.tunnels = list.map((t, i) => ({
        id: String(t.id ?? `tun-${i}`),
        localPort: Number(t.local_port ?? 3000),
        label: String(t.label ?? `Port ${t.local_port ?? ''}`),
        previewUrl: String(t.preview_url ?? ''),
        active: true,
      }));
      this.state.selectedTunnelId = this.state.tunnels[0]?.id ?? null;
    }

    if (clip.ok && clip.data) {
      if (typeof clip.data.privacy_filter_enabled === 'boolean') {
        this.state.clipboardPrivacyFilter = clip.data.privacy_filter_enabled;
      }
      if (Array.isArray(clip.data.entries)) {
        const entries = clip.data.entries as Array<Record<string, unknown>>;
        this.state.clipboardHistory = entries.slice(0, 20).map((e, i) => ({
          id: String(e.entry_id ?? e.id ?? `cb-${i}`),
          mimeType: String(e.mime_type ?? 'text/plain'),
          text: typeof e.text === 'string' ? e.text : null,
          imageDataUrl: typeof e.image_b64 === 'string' ? `data:${String(e.mime_type ?? 'image/png')};base64,${e.image_b64}` : null,
          sensitive: Boolean(e.sensitive),
          sourceApp: String(e.source_app ?? 'Pano'),
          origin: e.origin === 'phone' ? 'phone' : 'pc',
          timestampLabel: 'Yakın zamanda',
          revealed: false,
        }));
      }
    }

    if (zones.ok && zones.data && Array.isArray(zones.data.zones) && zones.data.zones.length > 0) {
      const list = zones.data.zones as Array<Record<string, unknown>>;
      this.state.dropZones = list.map((z, i) => ({
        id: String(z.id ?? z.name ?? `dz-${i}`),
        name: String(z.name ?? 'Klasör'),
        localPath: String(z.local_path ?? z.path ?? '~/RoasdDrop'),
        fileCount: Number(z.file_count ?? 0),
        lastSyncedLabel: 'Hazır',
        watching: z.watching !== false,
      }));
    }

    if (rules.ok && rules.data && Array.isArray(rules.data.rules) && rules.data.rules.length > 0) {
      this.state.automationRules = rules.data.rules as AutomationRule[];
    }

    if (handoff.ok && handoff.data && Array.isArray(handoff.data.items)) {
      const items = handoff.data.items as Array<Record<string, unknown>>;
      this.state.handoffItems = items.map((h, i) => ({
        id: String(h.item_id ?? h.id ?? `hof-${i}`),
        url: String(h.url ?? ''),
        title: String(h.title ?? h.url ?? 'Bağlantı'),
        sourceDevice: String(h.source_device ?? 'Telefon'),
        mediaTimestampSecs: typeof h.media_timestamp_secs === 'number' ? h.media_timestamp_secs : null,
        queueForLater: Boolean(h.queue_for_later),
        addedAtLabel: 'Kaydedildi',
      }));
    }

    if (ocr.ok && ocr.data && Array.isArray(ocr.data.items)) {
      const items = ocr.data.items as Array<Record<string, unknown>>;
      this.state.ocrInbox = items.map((o, i) => ({
        id: String(o.id ?? `ocr-${i}`),
        kind: (o.kind as OcrQrInboxItem['kind']) ?? 'ocr_text',
        content: String(o.content ?? ''),
        injected: Boolean(o.injected),
        timestampLabel: 'Tarandı',
      }));
    }

    if (notif.ok && notif.data) {
      if (typeof notif.data.dnd_enabled === 'boolean') {
        this.state.dndEnabled = notif.data.dnd_enabled;
      }
      if (Array.isArray(notif.data.notifications)) {
        const items = notif.data.notifications as Array<Record<string, unknown>>;
        this.state.notifications = items.slice(0, 20).map((n, i) => ({
          id: String(n.notif_id ?? n.id ?? `ntf-${i}`),
          appName: String(n.app_name ?? 'Uygulama'),
          packageName: String(n.package_name ?? ''),
          title: String(n.title ?? ''),
          body: String(n.body ?? ''),
          timestampLabel: 'Yakın zamanda',
          dismissed: Boolean(n.dismissed),
        }));
      }
    }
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
    this.state.pairingQr = liveQr ?? createFallbackPairingQr();
    this.notify('full');
  }

  public closeQrModal(): void {
    this.state.qrModalOpen = false;
    this.notify('full');
  }

  public async refreshPairingQr(): Promise<void> {
    const liveQr = await this.client.getPairingQr();
    this.state.pairingQr = liveQr ?? createFallbackPairingQr();
    this.pushToast('info', 'QR kodu yenilendi', 'Telefonunuzdan yeni kodu okutabilirsiniz.');
    this.notify('full');
  }

  public pushToast(kind: ToastMessage['kind'], title: string, detail?: string): void {
    const variant = kind === 'error' ? 'danger' : kind;
    if (typeof window !== 'undefined' && window.ot?.toast) {
      try {
        window.ot.toast(detail || title, detail ? title : undefined, {
          variant,
          placement: 'bottom-right',
          duration: 3600,
        });
        return;
      } catch {
        // Fallback to inline toast stack below
      }
    }

    const id = `toast-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    this.state.toasts = [{ id, kind, title, detail }, ...this.state.toasts].slice(0, 3);
    this.notify('full');
    window.setTimeout(() => {
      this.state.toasts = this.state.toasts.filter((t) => t.id !== id);
      this.notify('full');
    }, 3600);
  }

  private async dispatchAction(
    moduleId: ModuleId,
    action: string,
    params: Record<string, unknown> = {},
  ): Promise<Record<string, unknown> | undefined> {
    const res = await this.client.invokeModuleAction(moduleId, action, params);
    if (!res.ok && res.error) {
      this.pushToast('warning', 'İşlem tamamlanamadı', 'Bağlantıyı kontrol edip tekrar deneyin.');
    }
    return res.data;
  }

  // --- Genel Bakış (Bağlantı, Pil, Ağ) ---

  public async switchTransport(transport: TransportKind): Promise<void> {
    this.state.activeTransport = transport;
    this.state.diagnostics.active_transport = transport;
    await this.dispatchAction('m01_multi_transport', 'switch_transport', { transport });
    if (transport === 'usb_adb') {
      await this.dispatchAction('m01_multi_transport', 'adb_reverse', {
        ports: [ROASD_PORTS.CONTROL_TLS_TCP, ROASD_PORTS.DESKTOP_UI_HTTP, ROASD_PORTS.SCREEN_STREAM_TCP],
      });
    }
    this.pushToast('success', `${transportLabel(transport)} seçildi`, 'Bağlantı tercihi güncellendi.');
    this.notify('full');
  }

  public async repairFirewall(): Promise<void> {
    await copyToClipboard(this.state.firewallRepairCmd);
    const data = await this.dispatchAction('m20_security_diagnostics', 'diagnostics', {});
    if (data && typeof data.firewalld_ok === 'boolean') {
      this.state.diagnostics.firewalld_ok = data.firewalld_ok;
    }
    this.pushToast(
      'info',
      'Onarım komutu kopyalandı',
      'Uçbirimde yapıştırıp çalıştırdıktan sonra ağ izni otomatik açılır.',
    );
    this.notify('full');
  }

  public async updateChargeGuard(enabled: boolean): Promise<void> {
    this.state.chargeGuardEnabled = enabled;
    const limit = enabled ? 80 : 100;
    this.state.chargeGuardLimit = limit;
    this.state.phoneBattery.charge_limit_percent = enabled ? 80 : null;
    await this.dispatchAction('m15_battery_thermal', 'set_charge_limit', {
      enabled,
      limit_percent: limit,
    });
    this.pushToast(
      'info',
      enabled ? '%80 pil koruması açıldı' : 'Pil koruması kapatıldı',
    );
    this.notify('full');
  }

  // --- Dosya ve Pano ---

  public async queueNewTransfer(relativePath: string, direction: 'phone_to_pc' | 'pc_to_phone'): Promise<void> {
    const clean = relativePath.trim();
    if (!clean) return;
    const item: TransferItem = {
      id: `tr-${Date.now().toString().slice(-5)}`,
      relativePath: clean,
      direction,
      totalBytes: 12_500_000,
      transferredBytes: 0,
      status: 'transferring',
    };
    this.state.transfers = [item, ...this.state.transfers];
    await this.dispatchAction('m02_resumable_transfer', 'send_file', {
      relative_path: clean,
      path: clean,
      direction,
    });
    this.pushToast('success', 'Dosya gönderiliyor', clean);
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
      fileCount: 0,
      lastSyncedLabel: 'Az önce',
      watching: true,
    };
    this.state.dropZones = [...this.state.dropZones, zone];
    await this.dispatchAction('m03_drop_zone_sync', 'add_zone', {
      name: zone.name,
      local_path: zone.localPath,
    });
    this.pushToast('success', 'Klasör eklendi', zone.name);
    this.notify('full');
  }

  public async toggleDropZoneWatch(zoneId: string): Promise<void> {
    const z = this.state.dropZones.find((item) => item.id === zoneId);
    if (!z) return;
    z.watching = !z.watching;
    if (z.watching) {
      await this.dispatchAction('m03_drop_zone_sync', 'trigger_rescan', { zone_id: zoneId });
    }
    this.notify('full');
  }

  public async openPhoneFiles(): Promise<void> {
    await this.dispatchAction('m04_live_filesystem', 'mount', {
      url: this.state.webdav.webdavUrl,
    });
    this.pushToast('success', 'Dosya yöneticisi açılıyor', 'Telefon klasörlerine erişim hazırlandı.');
  }

  public async toggleClipboardPrivacy(enabled: boolean): Promise<void> {
    this.state.clipboardPrivacyFilter = enabled;
    await this.dispatchAction('m05_smart_clipboard', 'set_privacy_filter', { enabled });
    this.pushToast('info', enabled ? 'Şifre gizleme açıldı' : 'Şifre gizleme kapatıldı');
    this.notify('full');
  }

  public async pushClipboardText(text: string): Promise<void> {
    const trimmed = text.trim();
    if (!trimmed) return;
    const looksSensitive = this.state.clipboardPrivacyFilter && /(pass|token|secret|sk-|ghp_|-----BEGIN)/i.test(trimmed);
    const entry: ClipboardItem = {
      id: `cb-${Date.now()}`,
      mimeType: 'text/plain',
      text: trimmed,
      imageDataUrl: null,
      sensitive: looksSensitive,
      sourceApp: 'Bilgisayar',
      origin: 'pc',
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
      looksSensitive ? 'Hassas metin gizlendi' : 'Panoya gönderildi',
      looksSensitive ? 'Güvenlik için telefonla paylaşılmadı.' : trimmed.slice(0, 56),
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

  // --- Ekran ve Ses ---

  public async updateScreenMirror(patch: Partial<ScreenMirrorState>, action?: 'start' | 'stop'): Promise<void> {
    Object.assign(this.state.screenMirror, patch);
    if (action === 'start') this.state.screenMirror.active = true;
    if (action === 'stop') this.state.screenMirror.active = false;
    const [w, h] = this.state.screenMirror.resolution.split('x').map(Number);
    const resolvedAction =
      action === 'start' && this.state.screenMirror.mode === 'single_app' ? 'launch_app' : action ?? 'resize';
    await this.dispatchAction('m06_screen_mirror', resolvedAction, {
      mode: this.state.screenMirror.mode,
      package_name: this.state.screenMirror.mode === 'single_app' ? this.state.screenMirror.packageName : null,
      width: w || 1920,
      height: h || 1080,
      fps: this.state.screenMirror.fps,
      bitrate_kbps: this.state.screenMirror.bitrateKbps,
    });
    if (action) {
      this.pushToast(
        action === 'start' ? 'success' : 'info',
        action === 'start' ? 'Ekran yansıtma başlatıldı' : 'Ekran yansıtma durduruldu',
      );
    }
    this.notify('full');
  }

  public async updateWebcam(
    patch: Partial<VirtualWebcamState>,
    action?: 'start' | 'stop' | 'switch_lens' | 'torch',
  ): Promise<void> {
    Object.assign(this.state.webcam, patch);
    if (action === 'start') this.state.webcam.active = true;
    if (action === 'stop') this.state.webcam.active = false;
    const [w, h] = this.state.webcam.resolution.split('x').map(Number);
    await this.dispatchAction('m07_virtual_webcam', action ?? 'switch_lens', {
      lens: this.state.webcam.lens,
      width: w || 1920,
      height: h || 1080,
      fps: this.state.webcam.fps,
      torch: this.state.webcam.torchOn,
    });
    if (action === 'start' || action === 'stop') {
      this.pushToast(
        action === 'start' ? 'success' : 'info',
        action === 'start' ? 'Telefon kamerası açıldı' : 'Telefon kamerası kapatıldı',
      );
    }
    this.notify('full');
  }

  public async updateAudioBridge(patch: Partial<AudioBridgeState>, action?: 'start' | 'stop'): Promise<void> {
    Object.assign(this.state.audioBridge, patch);
    if (action === 'start') this.state.audioBridge.active = true;
    if (action === 'stop') this.state.audioBridge.active = false;
    await this.dispatchAction('m08_audio_bridge', action ?? 'set_direction', {
      direction: this.state.audioBridge.direction,
      sample_rate: this.state.audioBridge.sampleRate,
      channels: this.state.audioBridge.channels,
    });
    if (action) {
      this.pushToast(
        action === 'start' ? 'success' : 'info',
        action === 'start' ? 'Ses köprüsü açıldı' : 'Ses köprüsü kapatıldı',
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
    await this.dispatchAction('m09_pipe_wire_mixer', 'duck', { volume: 0.15 });
    this.pushToast('info', 'Tüm sesler kısıldı');
    this.notify('full');
  }

  public async updateWaylandInput(patch: Partial<WaylandInputState>): Promise<void> {
    Object.assign(this.state.waylandInput, patch);
    await this.dispatchAction('m10_wayland_input', 'configure', {
      pointer_sensitivity: this.state.waylandInput.pointerSensitivity,
      natural_scroll: this.state.waylandInput.naturalScroll,
      gyro_laser_active: this.state.waylandInput.gyroLaserActive,
    });
    this.notify('full');
  }

  public async triggerMacro(macroId: string): Promise<void> {
    const mac = this.state.macros.find((m) => m.id === macroId);
    if (!mac) return;
    await this.dispatchAction('m11_macro_deck_monitor', 'trigger_macro', { macro_id: macroId });
    this.pushToast('success', mac.label, 'Kısayol çalıştırıldı.');
  }

  public async addMacro(label: string, command: string): Promise<void> {
    const cleanLabel = label.trim();
    const cleanCmd = command.trim();
    if (!cleanLabel || !cleanCmd) return;
    const count = this.state.macros.length;
    const button: MacroButton = {
      id: `mac-${Date.now()}`,
      label: cleanLabel,
      command: cleanCmd,
      color: '#2563eb',
      icon: 'zap',
      row: Math.floor(count / 3),
      col: count % 3,
    };
    this.state.macros = [...this.state.macros, button];
    await this.dispatchAction('m11_macro_deck_monitor', 'upsert_button', { button });
    this.pushToast('success', 'Kısayol eklendi', cleanLabel);
    this.notify('full');
  }

  public async deleteMacro(macroId: string): Promise<void> {
    this.state.macros = this.state.macros.filter((m) => m.id !== macroId);
    await this.dispatchAction('m11_macro_deck_monitor', 'delete_button', { button_id: macroId });
    this.notify('full');
  }

  // --- Akıllı Araçlar ---

  public async toggleDnd(enabled: boolean): Promise<void> {
    this.state.dndEnabled = enabled;
    await this.dispatchAction('m12_smart_notifications', 'set_dnd', { enabled });
    this.pushToast('info', enabled ? 'Rahatsız Etme açıldı' : 'Rahatsız Etme kapatıldı');
    this.notify('full');
  }

  public async replyNotification(notifId: string, replyText: string): Promise<void> {
    const text = replyText.trim();
    if (!text) return;
    const item = this.state.notifications.find((n) => n.id === notifId);
    if (item) item.repliedText = text;
    await this.dispatchAction('m12_smart_notifications', 'reply', {
      notif_id: notifId,
      reply_text: text,
    });
    this.pushToast('success', 'Yanıt gönderildi');
    this.notify('full');
  }

  public async dismissNotification(notifId: string): Promise<void> {
    this.state.notifications = this.state.notifications.filter((n) => n.id !== notifId);
    await this.dispatchAction('m12_smart_notifications', 'dismiss', { notif_id: notifId });
    this.notify('full');
  }

  public async updateBleProximity(patch: Partial<BleProximityState>): Promise<void> {
    Object.assign(this.state.bleProximity, patch);
    await this.dispatchAction('m14_ble_proximity_lock', 'set_auto_lock', {
      enabled: this.state.bleProximity.enabled,
      biometric_required: this.state.bleProximity.biometricRequired,
    });
    this.notify('full');
  }

  public async openTunnel(localPort: number, label: string): Promise<void> {
    if (!Number.isFinite(localPort) || localPort < 1 || localPort > 65535) return;
    const cleanLabel = label.trim() || `Yerel Site :${localPort}`;
    const data = await this.dispatchAction('m16_localhost_tunnel', 'open_tunnel', {
      local_port: localPort,
      label: cleanLabel,
    });
    const nestedTunnel = data?.tunnel as { preview_url?: string } | undefined;
    const lanHost = this.state.pairingQr.host_ips[0] || '127.0.0.1';
    const previewUrl =
      (typeof data?.preview_url === 'string' && data.preview_url) ||
      (typeof nestedTunnel?.preview_url === 'string' && nestedTunnel.preview_url) ||
      `http://${lanHost}:${ROASD_PORTS.WEBDAV_FS_HTTP}/tunnel/${localPort}`;

    const tunnel: LocalhostTunnelItem = {
      id: `tun-${Date.now()}`,
      localPort,
      label: cleanLabel,
      previewUrl,
      active: true,
    };
    this.state.tunnels = [tunnel, ...this.state.tunnels.filter((t) => t.localPort !== localPort)];
    this.state.selectedTunnelId = tunnel.id;
    this.pushToast('success', 'Önizleme bağlantısı hazır', `Port ${localPort} paylaşıma açıldı.`);
    this.notify('full');
  }

  public async closeTunnel(tunnelId: string): Promise<void> {
    const target = this.state.tunnels.find((t) => t.id === tunnelId);
    this.state.tunnels = this.state.tunnels.filter((t) => t.id !== tunnelId);
    if (this.state.selectedTunnelId === tunnelId) {
      this.state.selectedTunnelId = this.state.tunnels[0]?.id ?? null;
    }
    if (target) {
      await this.dispatchAction('m16_localhost_tunnel', 'close_tunnel', { local_port: target.localPort });
      this.pushToast('info', 'Önizleme kapatıldı', target.label);
    }
    this.notify('full');
  }

  public selectTunnel(tunnelId: string): void {
    this.state.selectedTunnelId = this.state.selectedTunnelId === tunnelId ? null : tunnelId;
    this.notify('full');
  }

  public async addHandoffItem(url: string, title: string): Promise<void> {
    const cleanUrl = url.trim();
    if (!cleanUrl) return;
    const item: HandoffQueueItem = {
      id: `hof-${Date.now()}`,
      url: cleanUrl,
      title: title.trim() || cleanUrl,
      sourceDevice: 'Bilgisayar',
      mediaTimestampSecs: null,
      queueForLater: true,
      addedAtLabel: 'Az önce',
    };
    this.state.handoffItems = [item, ...this.state.handoffItems];
    await this.dispatchAction('m17_smart_handoff', 'queue_item', {
      url: item.url,
      title: item.title,
      queue_for_later: true,
    });
    this.pushToast('success', 'Okuma listesine eklendi', item.title);
    this.notify('full');
  }

  public async openHandoffOnDesktop(itemId: string): Promise<void> {
    const item = this.state.handoffItems.find((h) => h.id === itemId);
    if (!item) return;
    await this.dispatchAction('m17_smart_handoff', 'open_handoff', { item_id: itemId, url: item.url });
    this.pushToast('info', 'Tarayıcıda açılıyor', item.title);
  }

  public async removeHandoffItem(itemId: string): Promise<void> {
    this.state.handoffItems = this.state.handoffItems.filter((h) => h.id !== itemId);
    await this.dispatchAction('m17_smart_handoff', 'remove_queue_item', { item_id: itemId });
    this.notify('full');
  }

  public async toggleOcrAutoType(enabled: boolean): Promise<void> {
    this.state.ocrAutoType = enabled;
    await this.dispatchAction('m18_offline_ocr_qr', 'set_auto_inject', { enabled });
    this.pushToast('info', enabled ? 'Otomatik yazma açıldı' : 'Otomatik yazma kapatıldı');
    this.notify('full');
  }

  public async injectOcrItem(itemId: string): Promise<void> {
    const item = this.state.ocrInbox.find((o) => o.id === itemId);
    if (!item) return;
    item.injected = true;
    await this.dispatchAction('m18_offline_ocr_qr', 'reinject', {
      id: itemId,
      content: item.content,
    });
    this.pushToast('success', 'Aktif pencereye yazıldı');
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
    await this.dispatchAction('m19_automation_engine', 'create_rule', { rule });
    this.pushToast('success', 'Kural eklendi', rule.name);
    this.notify('full');
  }

  public async deleteAutomationRule(ruleId: string): Promise<void> {
    this.state.automationRules = this.state.automationRules.filter((r) => r.id !== ruleId);
    await this.dispatchAction('m19_automation_engine', 'delete_rule', { rule_id: ruleId });
    this.notify('full');
  }

  // --- Live WebSocket Event Handling ---

  private handleDaemonEvent(evt: DaemonEvent): void {
    switch (evt.event) {
      case 'transport_changed': {
        this.state.activeTransport = evt.data.transport;
        this.state.diagnostics.active_transport = evt.data.transport;
        this.state.diagnostics.rtt_ms = evt.data.latency_ms;
        if (!evt.data.peer_id) {
          this.state.connectedPeer = null;
        }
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
      case 'incoming_envelope': {
        this.applyIncomingPayload(evt.data.payload);
        break;
      }
      default:
        break;
    }
  }

  private applyIncomingPayload(payload: Payload): void {
    switch (payload.type) {
      case 'hello':
        this.state.connectedPeer = payload.data;
        this.notify('full');
        break;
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
        this.notify('full');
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
            ttlTotal: payload.data.ttl_seconds,
            ttlRemaining: payload.data.ttl_seconds,
          },
          ...this.state.otpFeed,
        ];
        this.pushToast('success', `Doğrulama kodu: ${payload.data.code}`, `${payload.data.issuer} panoya kopyalandı.`);
        this.notify('full');
        break;
      case 'proximity_telemetry':
        this.state.bleProximity.distanceZone = payload.data.distance_zone;
        this.notify('full');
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
            dismissed: payload.data.dismissed,
          },
          ...this.state.notifications,
        ].slice(0, 50);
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
          sourceApp: payload.data.source_app ?? 'Telefon',
          origin: 'phone',
          timestampLabel: 'Az önce',
          revealed: false,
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
      if (this.state.otpFeed.length > 0) {
        const nextOtp: OtpItem[] = [];
        for (const item of this.state.otpFeed) {
          if (item.ttlRemaining > 1) {
            nextOtp.push({ ...item, ttlRemaining: item.ttlRemaining - 1 });
          }
        }
        this.state.otpFeed = nextOtp;
        this.notify('tick');
      }
    }, 1000);
  }

  public dispose(): void {
    if (this.tickTimer !== null) {
      window.clearInterval(this.tickTimer);
      this.tickTimer = null;
    }
    this.client.dispose();
  }
}
