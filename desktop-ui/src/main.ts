import './styles/main.css';
import { AppState, RoasdStore } from './state/store';
import { SectionId, TransportKind } from './types/protocol';
import { copyToClipboard, escapeHtml, formatUptime, transportLabel } from './ui/format';
import { icon, IconName } from './ui/icons';
import { renderQrSvg } from './ui/qr';
import { renderDevToolsView } from './views/devToolsView';
import { renderFilesView } from './views/filesView';
import { renderMediaView } from './views/mediaView';
import { renderOverviewView } from './views/overviewView';
import { renderQrModal } from './views/qrModal';
import { renderSmartView } from './views/smartView';

const NAV_ITEMS: { id: SectionId; title: string; modules: string; iconName: IconName }[] = [
  { id: 'overview', title: 'Genel Bakış & Bağlantı', modules: 'M01 · M20 · M15', iconName: 'overview' },
  { id: 'files', title: 'Dosya, Senkron & Pano', modules: 'M02 · M03 · M04 · M05', iconName: 'files' },
  { id: 'media', title: 'Ekran, Medya & Girdi', modules: 'M06 – M11', iconName: 'media' },
  { id: 'smart', title: 'Akıllı Bildirim & Güvenlik', modules: 'M12 · M13 · M14 · M19', iconName: 'smart' },
  { id: 'devtools', title: 'Geliştirici & Araçlar', modules: 'M16 · M17 · M18', iconName: 'devtools' },
];

const store = new RoasdStore();
const root = document.getElementById('app');

if (!root) {
  throw new Error('#app root container missing');
}

function renderActiveSection(state: AppState): string {
  switch (state.activeSection) {
    case 'overview':
      return renderOverviewView(state);
    case 'files':
      return renderFilesView(state);
    case 'media':
      return renderMediaView(state);
    case 'smart':
      return renderSmartView(state);
    case 'devtools':
      return renderDevToolsView(state);
  }
}

function renderAppShell(state: AppState): string {
  const activeCount = Object.values(state.modules).filter(
    (m) => m.state === 'active' || m.state === 'ready',
  ).length;

  const modeBadge =
    state.connectionMode === 'live'
      ? `<span class="pill pill-success"><span class="dot dot-ok pulse"></span>Canlı Daemon (47892)</span>`
      : state.connectionMode === 'connecting'
        ? `<span class="pill pill-muted"><span class="dot"></span>Bağlanıyor…</span>`
        : `<button class="pill pill-warning clickable" data-action="reconnect-daemon" title="roasd-daemon bağlantısını yeniden dene">
             <span class="dot dot-warn"></span>Önizleme Modu · Bağlan
           </button>`;

  const transportIcon: IconName =
    state.activeTransport === 'usb_adb'
      ? 'usb'
      : state.activeTransport === 'wifi_lan'
        ? 'wifi'
        : 'bluetooth';

  return `
    <div class="app-shell">
      <aside class="sidebar" aria-label="Ana Modül Kategorileri">
        <div class="brand">
          <div class="brand-mark">R</div>
          <div>
            <div class="brand-name">Roasd-Mobile</div>
            <div class="brand-sub">Fedora ↔ Galaxy S24 FE</div>
          </div>
        </div>

        <nav class="nav-list">
          ${NAV_ITEMS.map(
            (item, idx) => `
            <button
              class="nav-item ${state.activeSection === item.id ? 'active' : ''}"
              data-action="nav"
              data-section="${item.id}"
              title="Kısayol: ${idx + 1}"
            >
              <span class="nav-icon">${icon(item.iconName, 19)}</span>
              <span class="nav-text">
                <strong>${item.title}</strong>
                <span>${item.modules}</span>
              </span>
            </button>
          `,
          ).join('')}
        </nav>

        <div class="sidebar-footer">
          <div class="device-summary">
            <div class="device-row">
              ${icon('phone', 15)}
              <span>${escapeHtml(state.connectedPeer.name)}</span>
              <strong class="mono">${state.phoneBattery.percent}%</strong>
            </div>
            <div class="device-row">
              ${icon('laptop', 15)}
              <span>${escapeHtml(state.localDevice.name)}</span>
              <strong class="mono">${state.hostBattery.percent}%</strong>
            </div>
          </div>
          <div class="module-counter">
            <span>Aktif / Hazır Modüller</span>
            <strong class="mono">${activeCount} / 20</strong>
          </div>
        </div>
      </aside>

      <div class="workspace">
        <header class="topbar">
          <div class="topbar-left">
            ${modeBadge}
            <button class="pill pill-accent clickable" data-action="nav" data-section="overview" title="Taşıyıcı ayarlarına git">
              ${icon(transportIcon, 14)}
              <span>${escapeHtml(transportLabel(state.activeTransport))}</span>
              <span class="mono" data-live="top-rtt">· ${state.diagnostics.rtt_ms.toFixed(1)} ms</span>
            </button>
          </div>
          <div class="topbar-right">
            <button class="btn btn-sm btn-secondary" data-action="open-qr">
              ${icon('qr', 15)} QR Eşleştir
            </button>
            <button class="btn btn-icon btn-secondary" data-action="toggle-theme" title="Tema Değiştir (Açık / Koyu)">
              ${icon(state.theme === 'dark' ? 'sun' : 'moon', 17)}
            </button>
          </div>
        </header>

        <main class="content-area">
          ${renderActiveSection(state)}
        </main>
      </div>
    </div>

    ${renderQrModal(state)}

    <div class="toast-stack" aria-live="polite">
      ${state.toasts
        .map(
          (t) => `
        <div class="toast toast-${t.kind}">
          <strong>${escapeHtml(t.title)}</strong>
          ${t.detail ? `<span>${escapeHtml(t.detail)}</span>` : ''}
        </div>
      `,
        )
        .join('')}
    </div>
  `;
}

/**
 * Hydrates real scannable SVG QR codes into active QR containers (M20 Pairing & M16 Tunnel).
 */
async function hydrateQrCodes(state: AppState): Promise<void> {
  if (state.qrModalOpen) {
    const slot = document.getElementById('pairing-qr-slot');
    if (slot) {
      const payloadJson = JSON.stringify(state.pairingQr);
      const svg = await renderQrSvg(payloadJson, 224);
      if (document.getElementById('pairing-qr-slot')) {
        slot.innerHTML = svg;
      }
    }
  }

  if (state.activeSection === 'devtools') {
    const tunnelSlot = document.getElementById('tunnel-qr-slot');
    const url = tunnelSlot?.getAttribute('data-qr-url');
    if (tunnelSlot && url) {
      const svg = await renderQrSvg(url, 184);
      if (document.getElementById('tunnel-qr-slot')?.getAttribute('data-qr-url') === url) {
        tunnelSlot.innerHTML = svg;
      }
    }
  }
}

/**
 * Surgical DOM patching on 1-second ticks so search inputs, sliders, and forms keep focus.
 */
function patchLiveTick(state: AppState): void {
  const topRtt = document.querySelector<HTMLElement>('[data-live="top-rtt"]');
  if (topRtt) topRtt.textContent = `· ${state.diagnostics.rtt_ms.toFixed(1)} ms`;

  const rttEl = document.querySelector<HTMLElement>('[data-live="rtt"]');
  if (rttEl) rttEl.textContent = `${state.diagnostics.rtt_ms.toFixed(1)} ms`;

  const spark = document.querySelector<HTMLElement>('[data-live="sparkline"]');
  if (spark) {
    const maxRtt = Math.max(5, ...state.transportHistory);
    spark.innerHTML = state.transportHistory
      .map((val) => {
        const pct = Math.max(12, Math.round((val / maxRtt) * 100));
        return `<span class="spark-bar" style="height:${pct}%" title="${val.toFixed(1)} ms"></span>`;
      })
      .join('');
  }

  // M11 CPU & Uptime
  const cpuEl = document.querySelector<HTMLElement>('[data-live="cpu"]');
  if (cpuEl) cpuEl.textContent = `${state.systemStats.cpu_percent.toFixed(1)}%`;
  const cpuBar = document.querySelector<HTMLElement>('[data-live="cpu-bar"]');
  if (cpuBar) cpuBar.style.width = `${Math.min(100, state.systemStats.cpu_percent)}%`;
  const uptimeEl = document.querySelector<HTMLElement>('[data-live="uptime"]');
  if (uptimeEl) uptimeEl.textContent = `Uptime: ${formatUptime(state.systemStats.uptime_secs)}`;

  // M10 Gyro reticle
  const gyroDot = document.querySelector<HTMLElement>('[data-live="gyro-dot"]');
  if (gyroDot) {
    const dotX = Math.max(-42, Math.min(42, state.waylandInput.yawDeg * 2.5));
    const dotY = Math.max(-42, Math.min(42, state.waylandInput.pitchDeg * 3.2));
    gyroDot.style.transform = `translate(${dotX}px, ${dotY}px)`;
  }
  const gyroCoords = document.querySelector<HTMLElement>('[data-live="gyro-coords"]');
  if (gyroCoords) {
    gyroCoords.textContent = `Y:${state.waylandInput.yawDeg}° P:${state.waylandInput.pitchDeg}° R:${state.waylandInput.rollDeg}°`;
  }

  // M09 Mixer labels
  for (const s of state.mixerStreams) {
    const label = document.querySelector<HTMLElement>(`[data-live-stream="${s.stream_id}"]`);
    if (label) {
      label.textContent = s.muted ? 'MUTE' : `${Math.round(s.volume * 100)}%`;
    }
  }

  // M13 OTP Countdown bars
  if (state.activeSection === 'smart') {
    const existingOtpCards = document.querySelectorAll<HTMLElement>('[data-live-otp]');
    if (existingOtpCards.length !== state.otpFeed.length) {
      renderFull(state);
      return;
    }
    for (const otp of state.otpFeed) {
      const secEl = document.querySelector<HTMLElement>(`[data-live-otp-sec="${otp.id}"]`);
      const barEl = document.querySelector<HTMLElement>(`[data-live-otp-bar="${otp.id}"]`);
      if (secEl) secEl.textContent = `${otp.ttlRemaining}s`;
      if (barEl) {
        barEl.style.width = `${Math.max(0, Math.round((otp.ttlRemaining / Math.max(1, otp.ttlTotal)) * 100))}%`;
      }
    }

    const bleRssi = document.querySelector<HTMLElement>('[data-live="ble-rssi"]');
    if (bleRssi) {
      bleRssi.textContent = `${state.bleProximity.rssiDbm} dBm (EMA: ${state.bleProximity.smoothedRssi.toFixed(1)} dBm)`;
    }
    const bleBar = document.querySelector<HTMLElement>('[data-live="ble-bar"]');
    if (bleBar) {
      const pct = Math.max(0, Math.min(100, Math.round(((state.bleProximity.smoothedRssi + 100) / 65) * 100)));
      bleBar.style.width = `${pct}%`;
    }
  }

  // M02 active transfers update when viewing files
  if (state.activeSection === 'files' && state.transfers.some((t) => t.status === 'transferring')) {
    const activeEl = document.activeElement;
    const isTyping = activeEl instanceof HTMLInputElement || activeEl instanceof HTMLSelectElement;
    if (!isTyping) {
      renderFull(state);
    }
  }
}

function renderFull(state: AppState): void {
  const activeEl = document.activeElement as HTMLInputElement | null;
  const focusedAction = activeEl?.getAttribute('data-action');
  const selStart = activeEl && 'selectionStart' in activeEl ? activeEl.selectionStart : null;

  root!.innerHTML = renderAppShell(state);
  void hydrateQrCodes(state);

  if (focusedAction === 'm12-search' || focusedAction === 'm18-search') {
    const nextInput = root!.querySelector<HTMLInputElement>(`[data-action="${focusedAction}"]`);
    if (nextInput) {
      nextInput.focus();
      if (selStart !== null) {
        nextInput.setSelectionRange(selStart, selStart);
      }
    }
  }
}

store.subscribe((state, reason) => {
  if (reason === 'tick') {
    patchLiveTick(state);
  } else {
    renderFull(state);
  }
});

// --- Delegated Click, Input, Change & Form Handlers ---

root.addEventListener('click', (evt) => {
  const target = (evt.target as HTMLElement).closest<HTMLElement>('[data-action]');
  if (!target) return;

  const action = target.getAttribute('data-action');
  if (!action) return;

  // Allow checkbox/range/select controls to be handled by change/input events
  if (
    target instanceof HTMLInputElement ||
    target instanceof HTMLSelectElement ||
    target instanceof HTMLTextAreaElement
  ) {
    return;
  }

  switch (action) {
    case 'nav': {
      const sec = target.getAttribute('data-section') as SectionId | null;
      if (sec) store.setSection(sec);
      break;
    }
    case 'toggle-theme':
      store.toggleTheme();
      break;
    case 'reconnect-daemon':
      void store.reconnectDaemon();
      break;
    case 'open-qr':
      void store.openQrModal();
      break;
    case 'close-qr':
      store.closeQrModal();
      break;
    case 'close-qr-backdrop':
      if (evt.target === target) store.closeQrModal();
      break;
    case 'refresh-qr':
      void store.refreshPairingQr();
      break;
    case 'copy-text': {
      evt.stopPropagation();
      const text = target.getAttribute('data-copy') ?? '';
      void copyToClipboard(text).then((ok) => {
        store.pushToast(ok ? 'success' : 'error', ok ? 'Panoya Kopyalandı' : 'Kopyalanamadı', text.slice(0, 72));
      });
      break;
    }

    // M01 & M20
    case 'm01-switch': {
      const tr = target.getAttribute('data-transport') as TransportKind | null;
      if (tr) void store.switchTransport(tr);
      break;
    }
    case 'm01-scan':
      void store.scanPeers();
      break;
    case 'm01-adb-reverse':
      void store.triggerAdbReverse();
      break;
    case 'm20-diagnose':
      void store.runFirewallDiagnostics();
      break;
    case 'm20-toggle-sim':
      store.toggleSimulatedFirewallIssue();
      break;

    // M02, M03, M04, M05
    case 'm02-toggle': {
      const id = target.getAttribute('data-id');
      if (id) void store.toggleTransferPause(id);
      break;
    }
    case 'm02-cancel': {
      const id = target.getAttribute('data-id');
      if (id) void store.cancelTransfer(id);
      break;
    }
    case 'm03-rescan': {
      const id = target.getAttribute('data-id');
      if (id) void store.rescanDropZone(id);
      break;
    }
    case 'm04-toggle-token':
      store.toggleWebdavToken();
      break;
    case 'm04-open':
      void store.openWebdavMount();
      break;
    case 'm05-reveal': {
      const id = target.getAttribute('data-id');
      if (id) store.toggleRevealClipboard(id);
      break;
    }

    // M06..M11
    case 'm06-mode': {
      const mode = target.getAttribute('data-mode') as 'full_screen' | 'single_app';
      void store.updateScreenMirror({ mode });
      break;
    }
    case 'm06-app': {
      const pkg = target.getAttribute('data-pkg') ?? 'com.whatsapp';
      const label = target.getAttribute('data-label') ?? pkg;
      void store.updateScreenMirror({ packageName: pkg, appLabel: label });
      break;
    }
    case 'm06-toggle': {
      const active = store.getState().screenMirror.active;
      void store.updateScreenMirror({}, active ? 'stop' : 'start');
      break;
    }
    case 'm07-lens': {
      const lens = target.getAttribute('data-lens') as 'back_wide' | 'back_ultrawide' | 'front';
      void store.updateWebcam({ lens }, 'switch_lens');
      break;
    }
    case 'm07-torch': {
      const next = !store.getState().webcam.torchOn;
      void store.updateWebcam({ torchOn: next }, 'torch');
      break;
    }
    case 'm07-toggle': {
      const active = store.getState().webcam.active;
      void store.updateWebcam({}, active ? 'stop' : 'start');
      break;
    }
    case 'm08-dir': {
      const dir = target.getAttribute('data-dir') as 'phone_to_pc_mic' | 'pc_to_phone_speaker' | 'duplex';
      void store.updateAudioBridge({ direction: dir });
      break;
    }
    case 'm08-toggle': {
      const active = store.getState().audioBridge.active;
      void store.updateAudioBridge({}, active ? 'stop' : 'start');
      break;
    }
    case 'm09-mute': {
      const sid = Number(target.getAttribute('data-stream-id'));
      const stream = store.getState().mixerStreams.find((s) => s.stream_id === sid);
      if (stream) {
        void store.setMixerStream(sid, stream.volume, !stream.muted).then(() => renderFull(store.getState()));
      }
      break;
    }
    case 'm09-duck':
      void store.duckAllAudio();
      break;
    case 'm11-trigger': {
      const id = target.getAttribute('data-id');
      if (id) void store.triggerMacro(id);
      break;
    }
    case 'm11-edit': {
      const id = target.getAttribute('data-id');
      if (id) store.setEditingMacro(id);
      break;
    }
    case 'm11-cancel-edit':
      store.setEditingMacro(null);
      break;
    case 'm11-delete': {
      const id = target.getAttribute('data-id');
      if (id) void store.deleteMacro(id);
      break;
    }

    // M12, M13, M14, M19
    case 'm12-dnd':
      void store.toggleDnd();
      break;
    case 'm12-dismiss': {
      const id = target.getAttribute('data-id');
      if (id) void store.dismissNotification(id);
      break;
    }
    case 'm13-simulate':
      void store.simulateIncomingOtp();
      break;
    case 'm14-lock-test':
      void store.toggleSessionLockTest();
      break;
    case 'm19-delete': {
      const id = target.getAttribute('data-id');
      if (id) void store.deleteAutomationRule(id);
      break;
    }
    case 'm19-test-duck':
      void store.testAutomationCallDuck();
      break;

    // M16, M17, M18
    case 'm16-quick': {
      const port = Number(target.getAttribute('data-port'));
      const label = target.getAttribute('data-label') ?? `Port :${port}`;
      void store.openTunnel(port, label);
      break;
    }
    case 'm16-select': {
      const id = target.getAttribute('data-id');
      if (id) store.selectTunnel(id);
      break;
    }
    case 'm16-close': {
      evt.stopPropagation();
      const id = target.getAttribute('data-id');
      if (id) void store.closeTunnel(id);
      break;
    }
    case 'm17-open': {
      const id = target.getAttribute('data-id');
      if (id) void store.openHandoffOnDesktop(id);
      break;
    }
    case 'm17-remove': {
      const id = target.getAttribute('data-id');
      if (id) store.removeHandoffItem(id);
      break;
    }
    case 'm18-inject': {
      const id = target.getAttribute('data-id');
      if (id) void store.injectOcrItem(id);
      break;
    }
  }
});

root.addEventListener('input', (evt) => {
  const el = evt.target as HTMLInputElement;
  const action = el.getAttribute('data-action');
  if (!action) return;

  switch (action) {
    case 'm09-volume': {
      const sid = Number(el.getAttribute('data-stream-id'));
      const vol = Number(el.value) / 100;
      const stream = store.getState().mixerStreams.find((s) => s.stream_id === sid);
      if (stream) {
        void store.setMixerStream(sid, vol, false);
      }
      break;
    }
    case 'm12-search':
      store.setNotifSearch(el.value);
      break;
    case 'm18-search':
      store.setOcrSearch(el.value);
      break;
  }
});

root.addEventListener('change', (evt) => {
  const el = evt.target as HTMLInputElement | HTMLSelectElement;
  const action = el.getAttribute('data-action');
  if (!action) return;

  switch (action) {
    case 'm15-guard-toggle':
      void store.updateChargeGuard((el as HTMLInputElement).checked, store.getState().chargeGuardLimit);
      break;
    case 'm15-guard-limit':
      void store.updateChargeGuard(store.getState().chargeGuardEnabled, Number(el.value));
      break;
    case 'm03-toggle': {
      const id = el.getAttribute('data-id');
      if (id) void store.toggleDropZoneWatch(id);
      break;
    }
    case 'm06-res':
      void store.updateScreenMirror({ resolution: el.value });
      break;
    case 'm06-fps': {
      const fps = Number(el.value);
      const bitrateKbps = fps >= 120 ? 20000 : fps >= 60 ? 12000 : 8000;
      void store.updateScreenMirror({ fps, bitrateKbps });
      break;
    }
    case 'm07-res':
      void store.updateWebcam({ resolution: el.value });
      break;
    case 'm10-gyro-toggle':
      void store.updateWaylandInput({ gyroLaserActive: (el as HTMLInputElement).checked });
      break;
    case 'm10-sens':
      void store.updateWaylandInput({ pointerSensitivity: Number(el.value) });
      break;
    case 'm10-scroll':
      void store.updateWaylandInput({ scrollSpeed: Number(el.value) });
      break;
    case 'm10-natural':
      void store.updateWaylandInput({ naturalScroll: (el as HTMLInputElement).checked });
      break;
    case 'm14-lock-thr':
      void store.updateBleProximity({ lockThresholdDbm: Number(el.value) });
      break;
    case 'm14-unlock-thr':
      void store.updateBleProximity({ unlockThresholdDbm: Number(el.value) });
      break;
    case 'm14-bio-toggle':
      void store.updateBleProximity({ biometricRequired: (el as HTMLInputElement).checked });
      break;
    case 'm19-toggle': {
      const id = el.getAttribute('data-id');
      if (id) void store.toggleAutomationRule(id);
      break;
    }
    case 'm18-autotype':
      void store.toggleOcrAutoType();
      break;
  }
});

root.addEventListener('submit', (evt) => {
  const form = evt.target as HTMLFormElement;
  const formId = form.getAttribute('data-form');
  if (!formId) return;
  evt.preventDefault();

  const fd = new FormData(form);
  switch (formId) {
    case 'm02-send': {
      const path = String(fd.get('relativePath') ?? '');
      const dir = String(fd.get('direction') ?? 'pc_to_phone') as 'phone_to_pc' | 'pc_to_phone';
      void store.queueNewTransfer(path, dir);
      form.reset();
      break;
    }
    case 'm03-add': {
      void store.addDropZone(String(fd.get('name') ?? ''), String(fd.get('localPath') ?? ''));
      form.reset();
      break;
    }
    case 'm05-push': {
      void store.pushClipboardText(String(fd.get('text') ?? ''));
      form.reset();
      break;
    }
    case 'm11-save': {
      const id = String(fd.get('id') ?? '') || `mac-${Date.now()}`;
      const label = String(fd.get('label') ?? '').trim();
      const command = String(fd.get('command') ?? '').trim();
      const color = String(fd.get('color') ?? '#3c6eb4');
      if (label && command) {
        const count = store.getState().macros.length;
        void store.saveMacro({
          id,
          label,
          command,
          color,
          icon: 'zap',
          row: Math.floor(count / 4),
          col: count % 4,
        });
      }
      break;
    }
    case 'm12-reply': {
      const id = form.getAttribute('data-id');
      const reply = String(fd.get('reply') ?? '');
      if (id && reply.trim()) {
        void store.replyNotification(id, reply);
      }
      break;
    }
    case 'm19-add': {
      void store.addAutomationRule(
        String(fd.get('name') ?? ''),
        String(fd.get('trigger') ?? 'phone_incoming_call'),
        String(fd.get('action') ?? 'pipewire_duck_and_pause'),
      );
      form.reset();
      break;
    }
    case 'm16-open': {
      const port = Number(fd.get('port'));
      const label = String(fd.get('label') ?? '');
      void store.openTunnel(port, label);
      form.reset();
      break;
    }
    case 'm17-add': {
      void store.addHandoffItem(String(fd.get('url') ?? ''), String(fd.get('title') ?? ''), true);
      form.reset();
      break;
    }
  }
});

// Keyboard shortcuts (1-5 to switch sections, Esc to close modal)
window.addEventListener('keydown', (evt) => {
  if (evt.key === 'Escape' && store.getState().qrModalOpen) {
    store.closeQrModal();
    return;
  }
  const tag = (evt.target as HTMLElement)?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
  const idx = Number(evt.key) - 1;
  if (idx >= 0 && idx < NAV_ITEMS.length) {
    store.setSection(NAV_ITEMS[idx].id);
  }
});

// Initial render + daemon probe
renderFull(store.getState());
void store.init();
