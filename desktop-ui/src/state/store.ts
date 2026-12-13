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
  otpDefaultTtlSecs: number;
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
    dropZones: [],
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
    mixerStreams: [],
    waylandInput: {
      pointerSensitivity: 1.2,
      naturalScroll: true,
      gyroLaserActive: false,
    },
    macros: [],
    systemStats: {
      cpu_percent: 0,
      ram_used_mb: 0,
      ram_total_mb: 0,
      disk_used_gb: 0,
      disk_total_gb: 0,
      cpu_temp_c: null,
      uptime_secs: 0,
    },

    dndEnabled: false,
    notifications: [],
    otpFeed: [],
    otpDefaultTtlSecs: 60,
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
        id: 'rule_call_duck_audio',
        name: 'Gelen aramada bilgisayar sesini kıs',
        enabled: true,
        trigger: 'incoming_call',
        action: 'duck_audio_and_pause_media',
        params: { volume_percent: 15, pause_mpris: true },
      },
      {
        id: 'rule_fullscreen_dnd_on',
        name: 'Tam ekran sunumda telefonu sessize al',
        enabled: true,
        trigger: 'fullscreen_entered',
        action: 'set_phone_dnd',
        params: { enabled: true },
      },
      {
        id: 'rule_charge_80',
        name: 'Pil %80 olunca bildirim gönder',
        enabled: true,
        trigger: 'battery_charge_limit_reached',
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

  public getHttpBase(): string {
    return this.client.getHttpBase();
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
        this.syncStateFromModuleStatus(mod);
      }
    }
  }

  private syncStateFromModuleStatus(mod: ModuleStatus): void {
    const m = (mod.metrics ?? {}) as Record<string, unknown>;
    switch (mod.id) {
      case 'm07_virtual_webcam': {
        this.state.webcam.active = mod.state === 'active';
        const cfg = m.config as Record<string, unknown> | undefined;
        if (cfg) {
          if (cfg.lens === 'back_wide' || cfg.lens === 'back_ultrawide' || cfg.lens === 'front') {
            this.state.webcam.lens = cfg.lens;
          }
          if (typeof cfg.torch_enabled === 'boolean') {
            this.state.webcam.torchOn = cfg.torch_enabled;
          }
          if (typeof cfg.fps === 'number') {
            this.state.webcam.fps = cfg.fps;
          }
          if (typeof cfg.width === 'number' && typeof cfg.height === 'number') {
            this.state.webcam.resolution = `${cfg.width}x${cfg.height}`;
          }
          if (typeof cfg.udp_port === 'number') {
            this.state.webcam.udpPort = cfg.udp_port;
          }
        }
        break;
      }
      case 'm10_wayland_input': {
        if (typeof m.pointer_sensitivity === 'number') {
          this.state.waylandInput.pointerSensitivity = m.pointer_sensitivity;
        }
        if (typeof m.natural_scroll === 'boolean') {
          this.state.waylandInput.naturalScroll = m.natural_scroll;
        }
        const nested = m.metrics as Record<string, unknown> | undefined;
        if (typeof nested?.laser_active === 'boolean') {
          this.state.waylandInput.gyroLaserActive = nested.laser_active;
        } else if (typeof m.gyro_laser_active === 'boolean') {
          this.state.waylandInput.gyroLaserActive = m.gyro_laser_active;
        }
        break;
      }
      case 'm11_macro_deck_monitor': {
        const s = m.stats as Partial<SystemStats> | undefined;
        if (s && typeof s.cpu_percent === 'number') {
          this.state.systemStats = { ...this.state.systemStats, ...s };
        }
        break;
      }
      case 'm14_ble_proximity_lock': {
        if (typeof m.auto_lock_enabled === 'boolean') {
          this.state.bleProximity.enabled = m.auto_lock_enabled;
        }
        if (typeof m.biometric_required === 'boolean') {
          this.state.bleProximity.biometricRequired = m.biometric_required;
        }
        if (typeof m.session_locked === 'boolean') {
          this.state.bleProximity.sessionLocked = m.session_locked;
        }
        break;
      }
      default:
        break;
    }
  }

  private mapTransferRecord(rec: Record<string, unknown>, idx: number): TransferItem {
    const rawDir = String(rec.direction ?? 'outbound').toLowerCase();
    const direction: TransferItem['direction'] =
      rawDir === 'outbound' || rawDir === 'pc_to_phone' ? 'pc_to_phone' : 'phone_to_pc';
    const rawState = String(rec.state ?? rec.status ?? 'in_progress').toLowerCase();
    let status: TransferItem['status'] = 'transferring';
    if (rawState === 'completed') status = 'completed';
    else if (rawState === 'paused') status = 'paused';
    else if (rawState === 'failed' || rawState === 'cancelled') status = 'failed';
    return {
      id: String(rec.transfer_id ?? rec.id ?? `tr-${idx}`),
      relativePath: String(rec.relative_path ?? rec.path ?? 'Dosya'),
      localPath: typeof rec.local_path === 'string' ? rec.local_path : undefined,
      direction,
      totalBytes: Number(rec.total_bytes ?? 0),
      transferredBytes: Number(rec.transferred_bytes ?? 0),
      status,
    };
  }

  private mapClipboardEntry(e: Record<string, unknown>, idx: number): ClipboardItem {
    const srcDev = typeof e.source_device === 'string' ? e.source_device : '';
    const localId = this.state.localDevice.device_id;
    let origin: 'pc' | 'phone' = 'pc';
    if (e.origin === 'phone') {
      origin = 'phone';
    } else if (e.origin === 'pc') {
      origin = 'pc';
    } else if (srcDev) {
      const lower = srcDev.toLowerCase();
      const isLocal =
        (localId && srcDev === localId) ||
        lower === 'local' ||
        lower === 'desktop' ||
        lower === 'pc' ||
        lower.startsWith('desktop-');
      origin = isLocal ? 'pc' : 'phone';
    }
    return {
      id: String(e.entry_id ?? e.id ?? `cb-${idx}`),
      mimeType: String(e.mime_type ?? 'text/plain'),
      text: typeof e.text === 'string' ? e.text : null,
      imageDataUrl:
        typeof e.image_b64 === 'string'
          ? `data:${String(e.mime_type ?? 'image/png')};base64,${e.image_b64}`
          : null,
      sensitive: Boolean(e.sensitive),
      sourceApp: String(e.source_app ?? (origin === 'phone' ? 'Telefon' : 'Bilgisayar')),
      origin,
      timestampLabel: 'Yakın zamanda',
      revealed: false,
    };
  }

  private applyDiagnosticsData(data: Record<string, unknown>): void {
    const fw = data.firewalld as { firewalld_ok?: boolean; one_click_command?: string; open_ports?: number[] } | undefined;
    const ok = typeof fw?.firewalld_ok === 'boolean' ? fw.firewalld_ok : data.firewalld_ok;
    if (typeof ok === 'boolean') {
      this.state.diagnostics.firewalld_ok = ok;
    }
    if (typeof fw?.one_click_command === 'string' && fw.one_click_command.trim()) {
      this.state.firewallRepairCmd = fw.one_click_command.trim();
    } else if (typeof data.one_click_command === 'string' && data.one_click_command.trim()) {
      this.state.firewallRepairCmd = data.one_click_command.trim();
    }
    if (Array.isArray(fw?.open_ports)) {
      this.state.diagnostics.open_ports = fw.open_ports as number[];
    }
  }

  public async refreshTransfers(): Promise<void> {
    const res = await this.client.invokeModuleAction('m02_resumable_transfer', 'list_transfers', {});
    if (res.ok && res.data && Array.isArray(res.data.transfers)) {
      const list = res.data.transfers as Array<Record<string, unknown>>;
      this.state.transfers = list.map((rec, i) => this.mapTransferRecord(rec, i));
      this.notify('full');
    }
  }

  public async refreshClipboardHistory(): Promise<void> {
    const res = await this.client.invokeModuleAction('m05_smart_clipboard', 'list_history', {});
    if (res.ok && res.data) {
      if (typeof res.data.privacy_filter_enabled === 'boolean') {
        this.state.clipboardPrivacyFilter = res.data.privacy_filter_enabled;
      }
      if (Array.isArray(res.data.entries)) {
        const entries = res.data.entries as Array<Record<string, unknown>>;
        this.state.clipboardHistory = entries.slice(0, 20).map((e, i) => this.mapClipboardEntry(e, i));
      }
      this.notify('full');
    }
  }

  public async refreshOcrHistory(): Promise<void> {
    const res = await this.client.invokeModuleAction('m18_offline_ocr_qr', 'list_history', {});
    if (res.ok && res.data && Array.isArray(res.data.items)) {
      const items = res.data.items as Array<Record<string, unknown>>;
      this.state.ocrInbox = items.map((o, i) => ({
        id: String(o.id ?? `ocr-${i}`),
        kind: (o.kind as OcrQrInboxItem['kind']) ?? 'ocr_text',
        content: String(o.content ?? ''),
        injected: Boolean(o.injected),
        timestampLabel: 'Tarandı',
      }));
      this.notify('full');
    }
  }

  private async hydrateLiveModules(): Promise<void> {
    const [
      diag,
      batt,
      mixer,
      stats,
      layout,
      tunnels,
      clip,
      zones,
      transfers,
      mountInfo,
      webcamStatus,
      inputStatus,
      rules,
      handoff,
      ocr,
      notif,
    ] = await Promise.all([
      this.client.invokeModuleAction('m20_security_diagnostics', 'diagnostics', {}),
      this.client.invokeModuleAction('m15_battery_thermal', 'get_telemetry', {}),
      this.client.invokeModuleAction('m09_pipe_wire_mixer', 'list_streams', {}),
      this.client.invokeModuleAction('m11_macro_deck_monitor', 'get_stats', {}),
      this.client.invokeModuleAction('m11_macro_deck_monitor', 'get_layout', {}),
      this.client.invokeModuleAction('m16_localhost_tunnel', 'list_tunnels', {}),
      this.client.invokeModuleAction('m05_smart_clipboard', 'list_history', {}),
      this.client.invokeModuleAction('m03_drop_zone_sync', 'list_zones', {}),
      this.client.invokeModuleAction('m02_resumable_transfer', 'list_transfers', {}),
      this.client.invokeModuleAction('m04_live_filesystem', 'mount_info', {}),
      this.client.invokeModuleAction('m07_virtual_webcam', 'status', {}),
      this.client.invokeModuleAction('m10_wayland_input', 'status', {}),
      this.client.invokeModuleAction('m19_automation_engine', 'list_rules', {}),
      this.client.invokeModuleAction('m17_smart_handoff', 'list_queue', {}),
      this.client.invokeModuleAction('m18_offline_ocr_qr', 'list_history', {}),
      this.client.invokeModuleAction('m12_smart_notifications', 'get_archive', {}),
    ]);

    if (diag.ok && diag.data) {
      this.applyDiagnosticsData(diag.data);
    }

    if (batt.ok && batt.data) {
      const phone = batt.data.phone as BatteryTelemetry | undefined;
      const laptop = batt.data.laptop as BatteryTelemetry | undefined;
      if (phone && typeof phone.percent === 'number') this.state.phoneBattery = phone;
      if (laptop && typeof laptop.percent === 'number') this.state.hostBattery = laptop;
      const cfg = batt.data.config as
        | { phone_charge_limit_percent?: number | null; charge_limit_percent?: number | null }
        | undefined;
      const rawLimit = cfg?.phone_charge_limit_percent ?? cfg?.charge_limit_percent;
      if (typeof rawLimit === 'number') {
        this.state.chargeGuardEnabled = rawLimit > 0 && rawLimit < 100;
        this.state.chargeGuardLimit = rawLimit < 100 ? rawLimit : 80;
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

    if (layout.ok && layout.data && Array.isArray(layout.data.buttons)) {
      this.state.macros = layout.data.buttons as MacroButton[];
    }

    if (tunnels.ok && tunnels.data && Array.isArray(tunnels.data.tunnels)) {
      const list = tunnels.data.tunnels as Array<Record<string, unknown>>;
      this.state.tunnels = list.map((t, i) => ({
        id: String(t.id ?? `tun-${t.local_port ?? i}`),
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
        this.state.clipboardHistory = entries.slice(0, 20).map((e, i) => this.mapClipboardEntry(e, i));
      }
    }

    if (zones.ok && zones.data && Array.isArray(zones.data.zones)) {
      const list = zones.data.zones as Array<Record<string, unknown>>;
      this.state.dropZones = list.map((z, i) => ({
        id: String(z.id ?? z.name ?? `dz-${i}`),
        name: String(z.name ?? 'Klasör'),
        localPath: String(z.path ?? z.local_path ?? '~/RoasdDrop'),
        fileCount: Number(z.file_count ?? 0),
        lastSyncedLabel: 'Hazır',
        watching: Boolean(z.enabled ?? z.watching ?? true),
      }));
    }

    if (transfers.ok && transfers.data && Array.isArray(transfers.data.transfers)) {
      const list = transfers.data.transfers as Array<Record<string, unknown>>;
      this.state.transfers = list.map((rec, i) => this.mapTransferRecord(rec, i));
    }

    if (mountInfo.ok && mountInfo.data) {
      const remote = mountInfo.data.remote_mount as { webdav_url?: string; root_label?: string } | undefined;
      const cmds = mountInfo.data.commands as { gvfs_uri?: string } | undefined;
      if (typeof remote?.webdav_url === 'string' && remote.webdav_url.trim()) {
        this.state.webdav.webdavUrl = remote.webdav_url;
      } else if (typeof cmds?.gvfs_uri === 'string' && cmds.gvfs_uri.trim()) {
        this.state.webdav.webdavUrl = cmds.gvfs_uri;
      }
      if (typeof remote?.root_label === 'string' && remote.root_label.trim()) {
        this.state.webdav.rootLabel = remote.root_label;
      }
    }

    if (webcamStatus.ok && webcamStatus.data && typeof webcamStatus.data.id === 'string') {
      this.syncStateFromModuleStatus(webcamStatus.data as unknown as ModuleStatus);
    }

    if (inputStatus.ok && inputStatus.data && typeof inputStatus.data.id === 'string') {
      this.syncStateFromModuleStatus(inputStatus.data as unknown as ModuleStatus);
    }

    if (rules.ok && rules.data && Array.isArray(rules.data.rules) && rules.data.rules.length > 0) {
      this.state.automationRules = rules.data.rules as AutomationRule[];
    }

    if (handoff.ok && handoff.data && Array.isArray(handoff.data.items)) {
      const items = handoff.data.items as Array<Record<string, unknown>>;
      this.state.handoffItems = items.map((h, i) => {
        const resolvedUrl = String(h.resolved_url ?? h.original_url ?? h.url ?? '');
        return {
          id: String(h.item_id ?? h.id ?? `hof-${i}`),
          url: resolvedUrl,
          title: String(h.title ?? (resolvedUrl || 'Bağlantı')),
          sourceDevice: String(h.source_device ?? 'Telefon'),
          mediaTimestampSecs: typeof h.media_timestamp_secs === 'number' ? h.media_timestamp_secs : null,
          queueForLater: Boolean(h.queue_for_later ?? true),
          addedAtLabel: 'Kaydedildi',
        };
      });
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
        const seen = new Set<string>();
        this.state.notifications = items
          .filter((n) => !Boolean(n.dismissed))
          .map((n, i) => ({
            id: String(n.notif_id ?? n.id ?? `ntf-${i}`),
            appName: String(n.app_name ?? 'Uygulama'),
            packageName: String(n.package_name ?? ''),
            title: String(n.title ?? ''),
            body: String(n.body ?? ''),
            timestampLabel: 'Yakın zamanda',
            dismissed: false,
          }))
          .filter((n) => {
            if (seen.has(n.id)) return false;
            seen.add(n.id);
            return true;
          })
          .slice(0, 20);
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
    const prevTransport = this.state.activeTransport;
    const res = await this.client.invokeModuleAction('m01_multi_transport', 'switch_transport', { transport });

    if (res.offline) {
      this.state.activeTransport = transport;
      this.state.diagnostics.active_transport = transport;
      this.pushToast('success', `${transportLabel(transport)} seçildi`, 'Bağlantı tercihi güncellendi.');
      this.notify('full');
      return;
    }

    const data = res.data;
    const explicitFalse = data?.success === false;
    const activeFromDaemon =
      typeof data?.active_transport === 'string' ? (data.active_transport as TransportKind) : undefined;
    const healthMap = data?.health as Record<string, { available?: boolean; detail?: string }> | undefined;
    const targetHealth = healthMap?.[transport];
    const failed =
      !res.ok ||
      explicitFalse ||
      (activeFromDaemon !== undefined && activeFromDaemon !== transport);

    if (failed) {
      const nextActive = activeFromDaemon ?? prevTransport;
      this.state.activeTransport = nextActive;
      this.state.diagnostics.active_transport = nextActive;
      const reason =
        (typeof data?.error === 'string' && data.error) ||
        (typeof targetHealth?.detail === 'string' && targetHealth.detail) ||
        res.error ||
        `${transportLabel(transport)} bağlantısı kurulamadı.`;
      this.pushToast('warning', `${transportLabel(transport)} kullanılamıyor`, reason);
      this.notify('full');
      return;
    }

    this.state.activeTransport = activeFromDaemon ?? transport;
    this.state.diagnostics.active_transport = this.state.activeTransport;
    this.pushToast('success', `${transportLabel(this.state.activeTransport)} seçildi`, 'Bağlantı tercihi güncellendi.');
    this.notify('full');
  }

  public async repairFirewall(): Promise<void> {
    const res = await this.client.invokeModuleAction('m20_security_diagnostics', 'diagnostics', { force: true });
    if (res.ok && res.data) {
      this.applyDiagnosticsData(res.data);
    }
    await copyToClipboard(this.state.firewallRepairCmd);
    this.pushToast(
      'info',
      'Onarım komutu kopyalandı',
      'Uçbirimde yapıştırıp çalıştırdıktan sonra ağ izni otomatik açılır.',
    );
    this.notify('full');
  }

  public async updateChargeGuard(enabled: boolean): Promise<void> {
    this.state.chargeGuardEnabled = enabled;
    const limit = this.state.chargeGuardLimit > 0 && this.state.chargeGuardLimit < 100 ? this.state.chargeGuardLimit : 80;
    const targetPercent = enabled ? limit : 100;
    this.state.phoneBattery.charge_limit_percent = enabled ? limit : null;
    await this.dispatchAction('m15_battery_thermal', 'set_charge_limit', {
      percent: targetPercent,
      enabled,
      limit_percent: limit,
    });
    this.pushToast(
      'info',
      enabled ? `%${limit} pil koruması açıldı` : 'Pil koruması kapatıldı',
    );
    this.notify('full');
  }

  // --- Dosya ve Pano ---

  public async queueNewTransfer(filePath: string): Promise<void> {
    const clean = filePath.trim();
    if (!clean) return;

    const res = await this.client.invokeModuleAction('m02_resumable_transfer', 'send_file', {
      path: clean,
    });

    if (!res.ok) {
      this.pushToast('error', 'Dosya gönderilemedi', res.error || 'Dosya yolunu kontrol edip tekrar deneyin.');
      return;
    }

    const record = res.data?.record as Record<string, unknown> | undefined;
    const daemonId =
      (typeof res.data?.transfer_id === 'string' && res.data.transfer_id) ||
      (typeof record?.transfer_id === 'string' && record.transfer_id) ||
      null;

    if (daemonId) {
      const item: TransferItem = {
        id: daemonId,
        relativePath: typeof record?.relative_path === 'string' ? record.relative_path : clean,
        localPath: typeof record?.local_path === 'string' ? record.local_path : clean,
        direction: 'pc_to_phone',
        totalBytes: typeof record?.total_bytes === 'number' ? record.total_bytes : 0,
        transferredBytes: typeof record?.transferred_bytes === 'number' ? record.transferred_bytes : 0,
        status: record?.state === 'completed' ? 'completed' : 'transferring',
      };
      this.state.transfers = [item, ...this.state.transfers.filter((t) => t.id !== daemonId)];
    } else if (!res.offline) {
      await this.refreshTransfers();
    }

    this.pushToast('success', 'Dosya telefona gönderiliyor', clean);
    this.notify('full');
  }

  public async cancelTransfer(transferId: string): Promise<void> {
    this.state.transfers = this.state.transfers.filter((t) => t.id !== transferId);
    await this.dispatchAction('m02_resumable_transfer', 'cancel_transfer', { transfer_id: transferId });
    this.notify('full');
  }

  public async openDownloadDir(): Promise<void> {
    const res = await this.client.invokeModuleAction('m02_resumable_transfer', 'open_download_dir', {});
    if (!res.ok) {
      this.pushToast('warning', 'Klasör açılamadı', res.error || 'İndirilenler klasörü bulunamadı.');
      return;
    }
    this.pushToast('info', 'Klasör açılıyor', 'Aktarılan dosyalar klasörü açıldı.');
  }

  public async openTransferFile(transferId: string, path?: string): Promise<void> {
    const params: Record<string, unknown> = { transfer_id: transferId };
    if (path) params.path = path;
    const res = await this.client.invokeModuleAction('m02_resumable_transfer', 'open_file', params);
    if (!res.ok) {
      this.pushToast('warning', 'Dosya açılamadı', res.error || 'Dosya klasörü açılamadı.');
      return;
    }
    this.pushToast('info', 'Klasör açılıyor', 'Dosya dosya yöneticisinde gösteriliyor.');
  }

  public async addDropZone(name: string, localPath: string): Promise<void> {
    const cleanName = name.trim();
    const cleanPath = localPath.trim();
    if (!cleanName || !cleanPath) return;

    const res = await this.client.invokeModuleAction('m03_drop_zone_sync', 'add_zone', {
      name: cleanName,
      path: cleanPath,
    });
    if (!res.ok) {
      this.pushToast('error', 'Klasör eklenemedi', res.error || 'Klasör yolunu kontrol edin.');
      return;
    }

    const resolvedPath = typeof res.data?.path === 'string' ? res.data.path : cleanPath;
    const zone: DropZoneFolder = {
      id: cleanName,
      name: cleanName,
      localPath: resolvedPath,
      fileCount: Number(res.data?.file_count ?? 0),
      lastSyncedLabel: 'Az önce',
      watching: true,
    };
    this.state.dropZones = [...this.state.dropZones.filter((z) => z.name !== cleanName), zone];
    this.pushToast('success', 'Klasör eklendi', zone.name);
    this.notify('full');
  }

  public async removeDropZone(zoneName: string): Promise<void> {
    const cleanName = zoneName.trim();
    if (!cleanName) return;
    const res = await this.client.invokeModuleAction('m03_drop_zone_sync', 'remove_zone', {
      zone_name: cleanName,
    });
    if (!res.ok) {
      this.pushToast('warning', 'Klasör kaldırılamadı', res.error);
      return;
    }
    this.state.dropZones = this.state.dropZones.filter((z) => z.name !== cleanName && z.id !== cleanName);
    this.pushToast('info', 'Klasör kaldırıldı', cleanName);
    this.notify('full');
  }

  public async toggleDropZoneWatch(zoneName: string): Promise<void> {
    const z = this.state.dropZones.find((item) => item.name === zoneName || item.id === zoneName);
    if (!z) return;
    z.watching = !z.watching;
    const res = await this.client.invokeModuleAction('m03_drop_zone_sync', 'set_zone_enabled', {
      zone_name: z.name,
      enabled: z.watching,
    });
    if (!res.ok) {
      z.watching = !z.watching;
      this.pushToast('warning', 'Klasör durumu güncellenemedi', res.error);
    }
    this.notify('full');
  }

  public async openDropZone(zoneName: string): Promise<void> {
    const res = await this.client.invokeModuleAction('m03_drop_zone_sync', 'open_zone', {
      zone_name: zoneName,
    });
    if (!res.ok) {
      this.pushToast('warning', 'Klasör açılamadı', res.error);
      return;
    }
    this.pushToast('info', 'Klasör açılıyor', zoneName);
  }

  public async openPhoneFiles(): Promise<void> {
    const uri = this.state.webdav.webdavUrl.trim();
    const res = await this.client.invokeModuleAction('m04_live_filesystem', 'mount', uri ? { uri } : {});
    if (!res.ok) {
      this.pushToast('error', 'Telefon dosyaları açılamadı', res.error || 'Bağlantıyı kontrol edin.');
      return;
    }
    if (res.data && res.data.mounted === false) {
      const stderr = typeof res.data.stderr === 'string' && res.data.stderr.trim() ? res.data.stderr.trim() : undefined;
      const errMsg = typeof res.data.error === 'string' && res.data.error.trim() ? res.data.error.trim() : undefined;
      this.pushToast(
        'warning',
        'Dosya yöneticisi bağlanamadı',
        stderr || errMsg || 'Telefon uygulamasının açık ve bağlı olduğundan emin olun.',
      );
      return;
    }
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

    if (!action && !this.state.screenMirror.active) {
      this.notify('full');
      return;
    }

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

    const resolvedAction = action ?? 'switch_lens';
    const params: Record<string, unknown> =
      resolvedAction === 'torch'
        ? { enabled: this.state.webcam.torchOn }
        : {
            lens: this.state.webcam.lens,
            width: w || 1920,
            height: h || 1080,
            fps: this.state.webcam.fps,
          };

    await this.dispatchAction('m07_virtual_webcam', resolvedAction, params);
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

  public async refreshMixerStreams(): Promise<void> {
    const res = await this.client.invokeModuleAction('m09_pipe_wire_mixer', 'list_streams', {});
    if (res.ok && res.data && Array.isArray(res.data.streams)) {
      this.state.mixerStreams = res.data.streams as AudioAppStream[];
      this.notify('full');
    }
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
    const res = await this.client.invokeModuleAction('m09_pipe_wire_mixer', 'duck', { factor: 0.15 });
    if (res.ok && res.data && Array.isArray(res.data.streams)) {
      this.state.mixerStreams = res.data.streams as AudioAppStream[];
    } else if (res.offline) {
      for (const s of this.state.mixerStreams) {
        if (!s.muted) s.volume = 0.15;
      }
    }
    this.pushToast('info', 'Tüm sesler kısıldı');
    this.notify('full');
  }

  public async unduckAudio(): Promise<void> {
    const res = await this.client.invokeModuleAction('m09_pipe_wire_mixer', 'unduck', {});
    if (res.ok && res.data && Array.isArray(res.data.streams)) {
      this.state.mixerStreams = res.data.streams as AudioAppStream[];
    }
    this.pushToast('info', 'Ses düzeyleri geri açıldı');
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
    const res = await this.client.invokeModuleAction('m11_macro_deck_monitor', 'trigger_macro', { macro_id: macroId });
    if (!res.ok) {
      this.pushToast('warning', mac.label, res.error || 'Kısayol çalıştırılamadı.');
      return;
    }
    this.pushToast('success', mac.label, 'Kısayol çalıştırıldı.');
  }

  public async addMacro(label: string, command: string): Promise<void> {
    const cleanLabel = label.trim();
    const cleanCmd = command.trim();
    if (!cleanLabel || !cleanCmd) return;
    const count = this.state.macros.length;
    const button: MacroButton = {
      id: `mac_${Date.now()}`,
      label: cleanLabel,
      command: cleanCmd,
      color: '#2563eb',
      icon: 'zap',
      row: Math.floor(count / 3),
      col: count % 3,
    };
    const res = await this.client.invokeModuleAction(
      'm11_macro_deck_monitor',
      'upsert_button',
      button as unknown as Record<string, unknown>,
    );
    if (!res.ok) {
      this.pushToast('error', 'Kısayol eklenemedi', res.error || 'Komut güvenli değil veya geçersiz.');
      return;
    }
    if (res.data && Array.isArray(res.data.buttons)) {
      this.state.macros = res.data.buttons as MacroButton[];
    } else {
      this.state.macros = [...this.state.macros, button];
    }
    this.pushToast('success', 'Kısayol eklendi', cleanLabel);
    this.notify('full');
  }

  public async deleteMacro(macroId: string): Promise<void> {
    const res = await this.client.invokeModuleAction('m11_macro_deck_monitor', 'delete_button', { id: macroId });
    if (res.ok && res.data && Array.isArray(res.data.buttons)) {
      this.state.macros = res.data.buttons as MacroButton[];
    } else {
      this.state.macros = this.state.macros.filter((m) => m.id !== macroId);
    }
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

  public async wipeOtpClipboard(): Promise<void> {
    const res = await this.client.invokeModuleAction('m13_otp_capture', 'wipe_now', {});
    this.state.otpFeed = [];
    if (!res.ok) {
      this.pushToast('warning', 'Pano temizlenemedi', res.error);
    } else {
      this.pushToast('info', 'Pano temizlendi', 'Doğrulama kodları panodan silindi.');
    }
    this.notify('full');
  }

  public async setOtpTtl(seconds: number): Promise<void> {
    const clamped = Math.max(10, Math.min(300, Math.round(seconds)));
    this.state.otpDefaultTtlSecs = clamped;
    await this.dispatchAction('m13_otp_capture', 'set_default_ttl', { ttl_seconds: clamped });
    this.pushToast('info', 'Silinme süresi güncellendi', `Kodlar ${clamped} sn sonra panodan silinir.`);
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

  public async lockPcNow(): Promise<void> {
    const res = await this.client.invokeModuleAction('m14_ble_proximity_lock', 'lock_now', {});
    if (!res.ok) {
      this.pushToast('warning', 'Oturum kilitlenemedi', res.error);
      return;
    }
    this.state.bleProximity.sessionLocked = true;
    this.pushToast('info', 'Oturum kilitleniyor', 'Bilgisayar ekranı kilitlendi.');
    this.notify('full');
  }

  public async openTunnel(localPort: number, label: string): Promise<void> {
    if (!Number.isFinite(localPort) || localPort < 1 || localPort > 65535) return;
    const cleanLabel = label.trim() || `Yerel Site :${localPort}`;
    const res = await this.client.invokeModuleAction('m16_localhost_tunnel', 'open_tunnel', {
      local_port: localPort,
      label: cleanLabel,
    });

    const data = res.data;
    const nestedTunnel = data?.tunnel as { id?: string; preview_url?: string } | undefined;
    const previewUrl =
      (typeof data?.preview_url === 'string' && data.preview_url.trim()) ||
      (typeof nestedTunnel?.preview_url === 'string' && nestedTunnel.preview_url.trim()) ||
      '';

    if (!res.ok || !previewUrl) {
      this.pushToast(
        'error',
        'Önizleme bağlantısı açılamadı',
        res.error || `Port ${localPort} için yerel tünel başlatılamadı.`,
      );
      return;
    }

    const tunnel: LocalhostTunnelItem = {
      id: String(data?.id ?? nestedTunnel?.id ?? `tun-${localPort}`),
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
    const cleanTitle = title.trim() || cleanUrl;
    const res = await this.client.invokeModuleAction('m17_smart_handoff', 'queue_item', {
      url: cleanUrl,
      title: cleanTitle,
      queue_for_later: true,
    });
    if (!res.ok) {
      this.pushToast('error', 'Okuma listesine eklenemedi', res.error);
      return;
    }
    const data = res.data;
    const daemonId =
      (typeof data?.item_id === 'string' && data.item_id) ||
      (typeof data?.id === 'string' && data.id) ||
      `hof-${Date.now()}`;
    const resolvedUrl =
      (typeof data?.resolved_url === 'string' && data.resolved_url) ||
      (typeof data?.original_url === 'string' && data.original_url) ||
      cleanUrl;
    const item: HandoffQueueItem = {
      id: daemonId,
      url: resolvedUrl,
      title: (typeof data?.title === 'string' && data.title) || cleanTitle,
      sourceDevice: 'Bilgisayar',
      mediaTimestampSecs: typeof data?.media_timestamp_secs === 'number' ? data.media_timestamp_secs : null,
      queueForLater: true,
      addedAtLabel: 'Az önce',
    };
    this.state.handoffItems = [item, ...this.state.handoffItems.filter((h) => h.id !== daemonId)];
    this.pushToast('success', 'Okuma listesine eklendi', item.title);
    this.notify('full');
  }

  public async openHandoffOnDesktop(itemId: string): Promise<void> {
    const item = this.state.handoffItems.find((h) => h.id === itemId);
    if (!item) return;
    await this.dispatchAction('m17_smart_handoff', 'open_handoff', { item_id: itemId, url: item.url });
    this.pushToast('info', 'Tarayıcıda açılıyor', item.title);
  }

  public async markHandoffRead(itemId: string): Promise<void> {
    await this.dispatchAction('m17_smart_handoff', 'mark_read', { item_id: itemId, read: true });
    this.notify('full');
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
    const isUuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(itemId);
    const params: Record<string, unknown> = isUuid
      ? { id: itemId, text: item.content }
      : { text: item.content };
    const res = await this.client.invokeModuleAction('m18_offline_ocr_qr', 'reinject', params);
    if (!res.ok) {
      this.pushToast('warning', 'Metin yazılamadı', res.error);
      return;
    }
    this.pushToast('success', 'Aktif pencereye yazıldı');
    this.notify('full');
  }

  public async toggleAutomationRule(ruleId: string): Promise<void> {
    const rule = this.state.automationRules.find((r) => r.id === ruleId);
    if (!rule) return;
    rule.enabled = !rule.enabled;
    const res = await this.client.invokeModuleAction('m19_automation_engine', 'toggle_rule', {
      id: ruleId,
      enabled: rule.enabled,
    });
    if (!res.ok) {
      rule.enabled = !rule.enabled;
      this.pushToast('warning', 'Kural güncellenemedi', res.error);
    }
    this.notify('full');
  }

  public async addAutomationRule(name: string, trigger: string, action: string): Promise<void> {
    if (!name.trim()) return;
    const rule: AutomationRule = {
      id: `rule_${Date.now()}`,
      name: name.trim(),
      enabled: true,
      trigger,
      action,
      params: {},
    };
    const payload = rule as unknown as Record<string, unknown>;
    let res = await this.client.invokeModuleAction('m19_automation_engine', 'upsert_rule', payload);
    if (!res.ok && res.error && /unknown|unsupported/i.test(res.error)) {
      res = await this.client.invokeModuleAction('m19_automation_engine', 'create_rule', payload);
    }
    if (!res.ok) {
      this.pushToast('error', 'Kural eklenemedi', res.error);
      return;
    }
    const saved = (res.data && typeof res.data.id === 'string' ? (res.data as unknown as AutomationRule) : rule);
    this.state.automationRules = [saved, ...this.state.automationRules.filter((r) => r.id !== saved.id)];
    this.pushToast('success', 'Kural eklendi', saved.name);
    this.notify('full');
  }

  public async deleteAutomationRule(ruleId: string): Promise<void> {
    this.state.automationRules = this.state.automationRules.filter((r) => r.id !== ruleId);
    await this.dispatchAction('m19_automation_engine', 'delete_rule', { id: ruleId });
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
        this.syncStateFromModuleStatus(evt.data);

        if (evt.data.id === 'm11_macro_deck_monitor') {
          this.notify('tick');
          break;
        }
        if (evt.data.id === 'm02_resumable_transfer') {
          void this.refreshTransfers();
        } else if (evt.data.id === 'm05_smart_clipboard') {
          void this.refreshClipboardHistory();
        } else if (evt.data.id === 'm09_pipe_wire_mixer') {
          void this.refreshMixerStreams();
        } else if (evt.data.id === 'm18_offline_ocr_qr') {
          void this.refreshOcrHistory();
        }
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
    const rawType = (payload as { type: string }).type;
    if (rawType === 'ocr_qr_payload') {
      const data = (payload as unknown as { data: Record<string, unknown> }).data;
      this.state.ocrInbox = [
        {
          id: String(data.id ?? `ocr-${Date.now()}`),
          kind: (data.kind as OcrQrInboxItem['kind']) ?? 'ocr_text',
          content: String(data.content ?? data.text ?? ''),
          injected: Boolean(data.inject_into_active_window ?? data.injected),
          timestampLabel: 'Az önce',
        },
        ...this.state.ocrInbox,
      ].slice(0, 30);
      this.notify('full');
      void this.refreshOcrHistory();
      return;
    }

    switch (payload.type) {
      case 'hello':
        this.state.connectedPeer = payload.data;
        this.notify('full');
        break;
      case 'transfer_offer':
      case 'transfer_complete':
        void this.refreshTransfers();
        break;
      case 'filesystem_mount_info':
        if (payload.data.webdav_url) {
          this.state.webdav.webdavUrl = payload.data.webdav_url;
        }
        if (payload.data.root_label) {
          this.state.webdav.rootLabel = payload.data.root_label;
        }
        this.notify('full');
        break;
      case 'webcam_control': {
        const act = payload.data.action;
        if (act === 'start') {
          this.state.webcam.active = true;
        } else if (act === 'stop') {
          this.state.webcam.active = false;
        }
        if (
          payload.data.lens === 'back_wide' ||
          payload.data.lens === 'back_ultrawide' ||
          payload.data.lens === 'front'
        ) {
          this.state.webcam.lens = payload.data.lens;
        }
        if (payload.data.width > 0 && payload.data.height > 0) {
          this.state.webcam.resolution = `${payload.data.width}x${payload.data.height}`;
        }
        if (payload.data.fps > 0) {
          this.state.webcam.fps = payload.data.fps;
        }
        this.notify('full');
        break;
      }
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
      case 'notification_event': {
        if (payload.data.dismissed) {
          this.state.notifications = this.state.notifications.filter((n) => n.id !== payload.data.notif_id);
        } else {
          const nextNotif: NotificationItem = {
            id: payload.data.notif_id,
            appName: payload.data.app_name,
            packageName: payload.data.package_name,
            title: payload.data.title,
            body: payload.data.body,
            timestampLabel: 'Az önce',
            dismissed: false,
          };
          this.state.notifications = [
            nextNotif,
            ...this.state.notifications.filter((n) => n.id !== nextNotif.id),
          ].slice(0, 50);
        }
        this.notify('full');
        break;
      }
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
        this.state.clipboardHistory = [
          nextEntry,
          ...this.state.clipboardHistory.filter((c) => c.id !== nextEntry.id),
        ].slice(0, 20);
        this.notify('full');
        break;
      }
      case 'tunnel_control': {
        const act = payload.data.action;
        const port = payload.data.local_port;
        if (act === 'close' || act === 'closed') {
          this.state.tunnels = this.state.tunnels.filter((t) => t.localPort !== port);
          if (!this.state.tunnels.some((t) => t.id === this.state.selectedTunnelId)) {
            this.state.selectedTunnelId = this.state.tunnels[0]?.id ?? null;
          }
          this.notify('full');
        } else if (payload.data.preview_url) {
          const tun: LocalhostTunnelItem = {
            id: `tun-${port}`,
            localPort: port,
            label: payload.data.label || `Yerel Site :${port}`,
            previewUrl: payload.data.preview_url,
            active: true,
          };
          this.state.tunnels = [tun, ...this.state.tunnels.filter((t) => t.localPort !== port)];
          if (!this.state.selectedTunnelId) {
            this.state.selectedTunnelId = tun.id;
          }
          this.notify('full');
        }
        break;
      }
      case 'handoff_item': {
        const item: HandoffQueueItem = {
          id: payload.data.item_id,
          url: payload.data.url,
          title: payload.data.title || payload.data.url,
          sourceDevice: 'Telefon',
          mediaTimestampSecs: payload.data.media_timestamp_secs,
          queueForLater: payload.data.queue_for_later,
          addedAtLabel: 'Az önce',
        };
        this.state.handoffItems = [
          item,
          ...this.state.handoffItems.filter((h) => h.id !== item.id),
        ];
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
        ].slice(0, 30);
        this.notify('full');
        void this.refreshOcrHistory();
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
      let shouldTick = this.state.qrModalOpen;
      if (this.state.otpFeed.length > 0) {
        const nextOtp: OtpItem[] = [];
        for (const item of this.state.otpFeed) {
          if (item.ttlRemaining > 1) {
            nextOtp.push({ ...item, ttlRemaining: item.ttlRemaining - 1 });
          }
        }
        this.state.otpFeed = nextOtp;
        shouldTick = true;
      }
      if (shouldTick) {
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
