import {
  DaemonEvent,
  DaemonStatusResponse,
  ModuleId,
  ModuleStatus,
  PairingQrPayload,
  ROASD_PORTS,
} from '../types/protocol';

export type ConnectionMode = 'connecting' | 'live' | 'demo';

export interface RoasdClientCallbacks {
  onModeChange: (mode: ConnectionMode) => void;
  onDaemonEvent: (event: DaemonEvent) => void;
}

/**
 * Resolves the REST and WebSocket base URLs for `roasd-daemon`.
 * Works seamlessly when:
 *  - Served directly by `roasd-daemon` on http://127.0.0.1:47892
 *  - Running inside Vite dev server (with `/api` & `/ws` proxy)
 *  - Packaged inside Tauri v2 (`tauri://localhost` or `http://tauri.localhost`)
 */
function resolveDaemonEndpoints(): { httpBase: string; wsUrl: string } {
  const { protocol, hostname, port } = window.location;
  const isDaemonOrigin =
    (hostname === '127.0.0.1' || hostname === 'localhost') &&
    Number(port) === ROASD_PORTS.DESKTOP_UI_HTTP;

  if (isDaemonOrigin) {
    const wsProto = protocol === 'https:' ? 'wss:' : 'ws:';
    return {
      httpBase: '',
      wsUrl: `${wsProto}//${hostname}:${port}/ws`,
    };
  }

  // Inside Tauri v2, file://, or external dev server -> connect explicitly to local daemon
  const isViteDev =
    (hostname === '127.0.0.1' || hostname === 'localhost') &&
    (port === '5173' || port === '4173');

  if (isViteDev) {
    const wsProto = protocol === 'https:' ? 'wss:' : 'ws:';
    return {
      httpBase: '',
      wsUrl: `${wsProto}//${window.location.host}/ws`,
    };
  }

  return {
    httpBase: `http://127.0.0.1:${ROASD_PORTS.DESKTOP_UI_HTTP}`,
    wsUrl: `ws://127.0.0.1:${ROASD_PORTS.DESKTOP_UI_HTTP}/ws`,
  };
}

export class RoasdClient {
  private readonly httpBase: string;
  private readonly wsUrl: string;
  private ws: WebSocket | null = null;
  private reconnectTimer: number | null = null;
  private reconnectAttempt = 0;
  private mode: ConnectionMode = 'connecting';
  private callbacks: RoasdClientCallbacks;

  constructor(callbacks: RoasdClientCallbacks) {
    const endpoints = resolveDaemonEndpoints();
    this.httpBase = endpoints.httpBase;
    this.wsUrl = endpoints.wsUrl;
    this.callbacks = callbacks;
  }

  public getMode(): ConnectionMode {
    return this.mode;
  }

  private setMode(next: ConnectionMode): void {
    if (this.mode !== next) {
      this.mode = next;
      this.callbacks.onModeChange(next);
    }
  }

  private async fetchJson<T>(path: string, init?: RequestInit, timeoutMs = 2200): Promise<T> {
    const controller = new AbortController();
    const timer = window.setTimeout(() => controller.abort(), timeoutMs);
    try {
      const response = await fetch(`${this.httpBase}${path}`, {
        ...init,
        signal: controller.signal,
        headers: {
          'Content-Type': 'application/json',
          ...(init?.headers ?? {}),
        },
      });
      if (!response.ok) {
        const text = await response.text().catch(() => '');
        throw new Error(`HTTP ${response.status}: ${text || response.statusText}`);
      }
      return (await response.json()) as T;
    } finally {
      window.clearTimeout(timer);
    }
  }

  public async probeAndConnect(): Promise<{
    live: boolean;
    status?: DaemonStatusResponse;
    modules?: ModuleStatus[];
  }> {
    this.setMode('connecting');
    try {
      const [status, modulesRaw] = await Promise.all([
        this.fetchJson<DaemonStatusResponse>('/api/status'),
        this.fetchJson<ModuleStatus[] | { modules: ModuleStatus[] }>('/api/modules'),
      ]);
      const modules = Array.isArray(modulesRaw) ? modulesRaw : modulesRaw.modules ?? [];
      this.setMode('live');
      this.connectWebSocket();
      return { live: true, status, modules };
    } catch {
      this.setMode('demo');
      this.scheduleReconnect(12000);
      return { live: false };
    }
  }

  public async getStatus(): Promise<DaemonStatusResponse | null> {
    if (this.mode !== 'live') return null;
    try {
      return await this.fetchJson<DaemonStatusResponse>('/api/status');
    } catch {
      this.setMode('demo');
      return null;
    }
  }

  public async getModules(): Promise<ModuleStatus[] | null> {
    if (this.mode !== 'live') return null;
    try {
      const raw = await this.fetchJson<ModuleStatus[] | { modules: ModuleStatus[] }>('/api/modules');
      return Array.isArray(raw) ? raw : raw.modules ?? [];
    } catch {
      this.setMode('demo');
      return null;
    }
  }

  public async getPairingQr(): Promise<PairingQrPayload | null> {
    if (this.mode !== 'live') return null;
    try {
      return await this.fetchJson<PairingQrPayload>('/api/pairing/qr');
    } catch {
      return null;
    }
  }

  public async invokeModuleAction(
    moduleId: ModuleId,
    action: string,
    params: Record<string, unknown> = {},
  ): Promise<{ ok: boolean; data?: Record<string, unknown>; offlineFallback?: boolean; error?: string }> {
    if (this.mode !== 'live') {
      return { ok: true, offlineFallback: true };
    }
    try {
      const data = await this.fetchJson<Record<string, unknown>>(
        `/api/modules/${encodeURIComponent(moduleId)}/action`,
        {
          method: 'POST',
          body: JSON.stringify({ action, params }),
        },
        4000,
      );
      return { ok: true, data };
    } catch (err) {
      return {
        ok: false,
        error: err instanceof Error ? err.message : String(err),
      };
    }
  }

  private connectWebSocket(): void {
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    try {
      const ws = new WebSocket(this.wsUrl);
      this.ws = ws;

      ws.onopen = () => {
        this.reconnectAttempt = 0;
        this.setMode('live');
      };

      ws.onmessage = (evt) => {
        try {
          const parsed = JSON.parse(String(evt.data)) as DaemonEvent;
          if (parsed && typeof parsed === 'object' && 'event' in parsed) {
            this.callbacks.onDaemonEvent(parsed);
          }
        } catch {
          // Ignore malformed keepalive frames
        }
      };

      ws.onerror = () => {
        // Handled by onclose
      };

      ws.onclose = () => {
        this.ws = null;
        if (this.mode === 'live') {
          this.setMode('demo');
        }
        const delay = Math.min(15000, 2000 * Math.pow(1.6, this.reconnectAttempt));
        this.reconnectAttempt += 1;
        this.scheduleReconnect(delay);
      };
    } catch {
      this.setMode('demo');
      this.scheduleReconnect(10000);
    }
  }

  private scheduleReconnect(delayMs: number): void {
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
    }
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null;
      void this.probeAndConnect();
    }, delayMs);
  }

  public dispose(): void {
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
  }
}
