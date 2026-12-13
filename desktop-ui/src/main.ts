import '@knadh/oat/oat.min.css';
import '@knadh/oat/oat.min.js';
import './styles/main.css';

import { AppState, RoasdStore } from './state/store';
import { SectionId, TransportKind } from './types/protocol';
import { copyToClipboard, escapeHtml } from './ui/format';
import { icon } from './ui/icons';
import { renderQrSvg } from './ui/qr';
import { renderFilesView } from './views/filesView';
import { renderMediaView } from './views/mediaView';
import { renderOverviewView } from './views/overviewView';
import { renderQrModal } from './views/qrModal';
import { renderSmartView } from './views/smartView';

const NAV_TABS: { id: SectionId; title: string }[] = [
  { id: 'overview', title: 'Genel Bakış' },
  { id: 'files', title: 'Dosya ve Pano' },
  { id: 'media', title: 'Ekran ve Ses' },
  { id: 'smart', title: 'Akıllı Araçlar' },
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
  }
}

function renderAppShell(state: AppState): string {
  return `
    <div class="shell">
      <header class="topbar">
        <div class="topbar-inner">
          <div class="brand">
            <span class="brand-mark">R</span>
            <span>Roasd</span>
          </div>

          <nav class="nav-tabs" aria-label="Ana Sekmeler">
            ${NAV_TABS.map(
              (tab) => `
              <button
                type="button"
                class="nav-tab"
                data-action="nav"
                data-section="${tab.id}"
                aria-current="${state.activeSection === tab.id ? 'page' : 'false'}"
              >
                ${tab.title}
              </button>
            `,
            ).join('')}
          </nav>

          <div class="topbar-actions">
            ${
              state.connectionMode === 'offline'
                ? `<button class="small outline" data-action="reconnect-daemon" title="Servise yeniden bağlan">
                     Yeniden Bağlan
                   </button>`
                : ''
            }
            <button
              class="small outline icon"
              data-action="toggle-theme"
              aria-label="${state.theme === 'dark' ? 'Açık Tema' : 'Koyu Tema'}"
              title="${state.theme === 'dark' ? 'Açık Tema' : 'Koyu Tema'}"
            >
              ${icon(state.theme === 'dark' ? 'sun' : 'moon', 16)}
            </button>
          </div>
        </div>
      </header>

      <main class="page-container">
        ${renderActiveSection(state)}
      </main>
    </div>

    ${renderQrModal(state)}

    ${
      state.toasts.length > 0
        ? `<div class="fallback-toasts" aria-live="polite">
            ${state.toasts
              .map(
                (t) => `
                <div class="fallback-toast">
                  <strong>${escapeHtml(t.title)}</strong>
                  ${t.detail ? `<span>${escapeHtml(t.detail)}</span>` : ''}
                </div>
              `,
              )
              .join('')}
          </div>`
        : ''
    }
  `;
}

async function hydrateQrCodes(state: AppState): Promise<void> {
  if (state.qrModalOpen) {
    const slot = document.getElementById('pairing-qr-slot');
    if (slot) {
      const payloadJson = JSON.stringify(state.pairingQr);
      const svg = await renderQrSvg(payloadJson, 212);
      if (document.getElementById('pairing-qr-slot')) {
        slot.innerHTML = svg;
      }
    }
  }

  if (state.activeSection === 'smart') {
    const tunnelSlot = document.getElementById('tunnel-qr-slot');
    const url = tunnelSlot?.getAttribute('data-qr-url');
    if (tunnelSlot && url) {
      const svg = await renderQrSvg(url, 148);
      if (document.getElementById('tunnel-qr-slot')?.getAttribute('data-qr-url') === url) {
        tunnelSlot.innerHTML = svg;
      }
    }
  }
}

let webcamPollTimer: number | null = null;
let webcamFrameInFlight = false;

function stopWebcamPreviewPolling(): void {
  if (webcamPollTimer !== null) {
    window.clearInterval(webcamPollTimer);
    webcamPollTimer = null;
  }
  webcamFrameInFlight = false;
}

function syncWebcamPreview(state: AppState): void {
  const shouldPoll = state.activeSection === 'media' && state.webcam.active;
  if (!shouldPoll) {
    stopWebcamPreviewPolling();
    return;
  }
  if (webcamPollTimer !== null) return;

  const fetchFrame = () => {
    const imgEl = document.getElementById('webcam-live-img') as HTMLImageElement | null;
    if (!imgEl || !store.getState().webcam.active || store.getState().activeSection !== 'media') {
      stopWebcamPreviewPolling();
      return;
    }
    if (webcamFrameInFlight) return;
    webcamFrameInFlight = true;

    const loader = new Image();
    const url = `${store.getHttpBase()}/api/v1/webcam/frame.jpg?t=${Date.now()}`;
    loader.onload = () => {
      webcamFrameInFlight = false;
      const target = document.getElementById('webcam-live-img') as HTMLImageElement | null;
      const ph = document.getElementById('webcam-preview-placeholder');
      if (target && loader.naturalWidth > 0) {
        target.src = url;
        target.hidden = false;
        if (ph) ph.hidden = true;
      }
    };
    loader.onerror = () => {
      webcamFrameInFlight = false;
      const target = document.getElementById('webcam-live-img') as HTMLImageElement | null;
      const ph = document.getElementById('webcam-preview-placeholder');
      if (target) target.hidden = true;
      if (ph) ph.hidden = false;
    };
    loader.src = url;
  };

  fetchFrame();
  webcamPollTimer = window.setInterval(fetchFrame, 150);
}

function patchLiveTick(state: AppState): void {
  const cpuPct = Math.min(100, Math.round(state.systemStats.cpu_percent));
  const ramPct =
    state.systemStats.ram_total_mb > 0
      ? Math.min(100, Math.round((state.systemStats.ram_used_mb / state.systemStats.ram_total_mb) * 100))
      : 0;

  const cpuEl = document.querySelector<HTMLElement>('[data-live="cpu"]');
  if (cpuEl) cpuEl.textContent = `%${cpuPct}`;
  const cpuBar = document.querySelector<HTMLProgressElement>('[data-live="cpu-bar"]');
  if (cpuBar) cpuBar.value = cpuPct;

  const ramEl = document.querySelector<HTMLElement>('[data-live="ram"]');
  if (ramEl) ramEl.textContent = `%${ramPct}`;
  const ramBar = document.querySelector<HTMLProgressElement>('[data-live="ram-bar"]');
  if (ramBar) ramBar.value = ramPct;

  for (const s of state.mixerStreams) {
    const label = document.querySelector<HTMLElement>(`[data-live-stream="${s.stream_id}"]`);
    if (label) {
      label.textContent = s.muted ? 'Sessiz' : `%${Math.round(s.volume * 100)}`;
    }
  }

  if (state.qrModalOpen) {
    const qrCountdown = document.querySelector<HTMLElement>('[data-live="qr-countdown"]');
    if (qrCountdown) {
      const remainingSec = Math.max(
        0,
        Math.floor((new Date(state.pairingQr.expires_at).getTime() - Date.now()) / 1000),
      );
      const min = Math.floor(remainingSec / 60);
      const sec = remainingSec % 60;
      qrCountdown.textContent = `Geçerlilik: ${min}:${String(sec).padStart(2, '0')}`;
    }
  }

  if (state.activeSection === 'smart') {
    const existingOtpCards = document.querySelectorAll<HTMLElement>('[data-live-otp]');
    if (existingOtpCards.length !== state.otpFeed.length) {
      renderFull(state);
      return;
    }
    for (const otp of state.otpFeed) {
      const secEl = document.querySelector<HTMLElement>(`[data-live-otp-sec="${otp.id}"]`);
      const barEl = document.querySelector<HTMLProgressElement>(`[data-live-otp-bar="${otp.id}"]`);
      if (secEl) secEl.textContent = `${otp.ttlRemaining} sn`;
      if (barEl) {
        barEl.value = Math.max(0, Math.round((otp.ttlRemaining / Math.max(1, otp.ttlTotal)) * 100));
      }
    }
  }
}

function renderFull(state: AppState): void {
  root!.innerHTML = renderAppShell(state);
  void hydrateQrCodes(state);
  syncWebcamPreview(state);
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
        store.pushToast(ok ? 'success' : 'error', ok ? 'Kopyalandı' : 'Kopyalanamadı');
      });
      break;
    }

    // Genel Bakış
    case 'transport-switch': {
      const tr = target.getAttribute('data-transport') as TransportKind | null;
      if (tr) void store.switchTransport(tr);
      break;
    }
    case 'repair-firewall':
      void store.repairFirewall();
      break;

    // Dosya ve Pano
    case 'transfer-open-dir':
      void store.openDownloadDir();
      break;
    case 'transfer-open-file': {
      const id = target.getAttribute('data-id');
      const path = target.getAttribute('data-path') || undefined;
      if (id) void store.openTransferFile(id, path);
      break;
    }
    case 'transfer-cancel': {
      const id = target.getAttribute('data-id');
      if (id) void store.cancelTransfer(id);
      break;
    }
    case 'zone-open': {
      const zoneName = target.getAttribute('data-zone');
      if (zoneName) void store.openDropZone(zoneName);
      break;
    }
    case 'zone-remove': {
      const zoneName = target.getAttribute('data-zone');
      if (zoneName) void store.removeDropZone(zoneName);
      break;
    }
    case 'open-files':
      void store.openPhoneFiles();
      break;
    case 'clipboard-reveal': {
      const id = target.getAttribute('data-id');
      if (id) store.toggleRevealClipboard(id);
      break;
    }

    // Ekran ve Ses
    case 'mirror-mode': {
      const mode = target.getAttribute('data-mode') as 'full_screen' | 'single_app';
      void store.updateScreenMirror({ mode });
      break;
    }
    case 'webcam-lens': {
      const lens = target.getAttribute('data-lens') as 'back_wide' | 'back_ultrawide' | 'front';
      void store.updateWebcam({ lens }, 'switch_lens');
      break;
    }
    case 'audio-dir': {
      const dir = target.getAttribute('data-dir') as 'phone_to_pc_mic' | 'pc_to_phone_speaker' | 'duplex';
      void store.updateAudioBridge({ direction: dir });
      break;
    }
    case 'mixer-refresh':
      void store.refreshMixerStreams();
      break;
    case 'mixer-mute': {
      const sid = Number(target.getAttribute('data-stream-id'));
      const stream = store.getState().mixerStreams.find((s) => s.stream_id === sid);
      if (stream) {
        void store.setMixerStream(sid, stream.volume, !stream.muted).then(() => renderFull(store.getState()));
      }
      break;
    }
    case 'mixer-duck':
      void store.duckAllAudio();
      break;
    case 'mixer-unduck':
      void store.unduckAudio();
      break;
    case 'macro-trigger': {
      const id = target.getAttribute('data-id');
      if (id) void store.triggerMacro(id);
      break;
    }
    case 'macro-delete': {
      const id = target.getAttribute('data-id');
      if (id) void store.deleteMacro(id);
      break;
    }

    // Akıllı Araçlar
    case 'notif-dismiss': {
      const id = target.getAttribute('data-id');
      if (id) void store.dismissNotification(id);
      break;
    }
    case 'otp-wipe':
      void store.wipeOtpClipboard();
      break;
    case 'ble-lock-now':
      void store.lockPcNow();
      break;
    case 'tunnel-quick': {
      const port = Number(target.getAttribute('data-port'));
      void store.openTunnel(port, `Yerel Site :${port}`);
      break;
    }
    case 'tunnel-select': {
      const id = target.getAttribute('data-id');
      if (id) store.selectTunnel(id);
      break;
    }
    case 'tunnel-close': {
      const id = target.getAttribute('data-id');
      if (id) void store.closeTunnel(id);
      break;
    }
    case 'handoff-open': {
      const id = target.getAttribute('data-id');
      if (id) void store.openHandoffOnDesktop(id);
      break;
    }
    case 'handoff-remove': {
      const id = target.getAttribute('data-id');
      if (id) void store.removeHandoffItem(id);
      break;
    }
    case 'ocr-inject': {
      const id = target.getAttribute('data-id');
      if (id) void store.injectOcrItem(id);
      break;
    }
    case 'rule-delete': {
      const id = target.getAttribute('data-id');
      if (id) void store.deleteAutomationRule(id);
      break;
    }
  }
});

root.addEventListener('input', (evt) => {
  const el = evt.target as HTMLInputElement;
  const action = el.getAttribute('data-action');
  if (!action) return;

  if (action === 'mixer-volume') {
    const sid = Number(el.getAttribute('data-stream-id'));
    const vol = Number(el.value) / 100;
    const stream = store.getState().mixerStreams.find((s) => s.stream_id === sid);
    if (stream) {
      void store.setMixerStream(sid, vol, false);
    }
  }
});

root.addEventListener('change', (evt) => {
  const el = evt.target as HTMLInputElement | HTMLSelectElement;
  const action = el.getAttribute('data-action');
  if (!action) return;

  switch (action) {
    case 'charge-guard-toggle':
      void store.updateChargeGuard((el as HTMLInputElement).checked);
      break;
    case 'zone-toggle': {
      const zoneName = el.getAttribute('data-zone') ?? el.getAttribute('data-id');
      if (zoneName) void store.toggleDropZoneWatch(zoneName);
      break;
    }
    case 'clipboard-privacy':
      void store.toggleClipboardPrivacy((el as HTMLInputElement).checked);
      break;
    case 'mirror-toggle':
      void store.updateScreenMirror({}, (el as HTMLInputElement).checked ? 'start' : 'stop');
      break;
    case 'mirror-app': {
      const select = el as HTMLSelectElement;
      const opt = select.selectedOptions[0];
      void store.updateScreenMirror({
        packageName: select.value,
        appLabel: opt?.getAttribute('data-label') ?? select.value,
      });
      break;
    }
    case 'webcam-toggle':
      void store.updateWebcam({}, (el as HTMLInputElement).checked ? 'start' : 'stop');
      break;
    case 'webcam-torch':
      void store.updateWebcam({ torchOn: (el as HTMLInputElement).checked }, 'torch');
      break;
    case 'audio-toggle':
      void store.updateAudioBridge({}, (el as HTMLInputElement).checked ? 'start' : 'stop');
      break;
    case 'input-gyro':
      void store.updateWaylandInput({ gyroLaserActive: (el as HTMLInputElement).checked });
      break;
    case 'input-natural':
      void store.updateWaylandInput({ naturalScroll: (el as HTMLInputElement).checked });
      break;
    case 'input-sens':
      void store.updateWaylandInput({ pointerSensitivity: Number(el.value) });
      break;
    case 'dnd-toggle':
      void store.toggleDnd((el as HTMLInputElement).checked);
      break;
    case 'ble-enabled':
      void store.updateBleProximity({ enabled: (el as HTMLInputElement).checked });
      break;
    case 'ble-bio':
      void store.updateBleProximity({ biometricRequired: (el as HTMLInputElement).checked });
      break;
    case 'ocr-autotype':
      void store.toggleOcrAutoType((el as HTMLInputElement).checked);
      break;
    case 'rule-toggle': {
      const id = el.getAttribute('data-id');
      if (id) void store.toggleAutomationRule(id);
      break;
    }
  }
});

root.addEventListener('submit', (evt) => {
  const form = evt.target as HTMLFormElement;
  const formId = form.getAttribute('data-form');
  if (!formId) return;
  evt.preventDefault();

  const fd = new FormData(form);
  switch (formId) {
    case 'transfer-send': {
      const path = String(fd.get('relativePath') ?? '');
      void store.queueNewTransfer(path);
      form.reset();
      break;
    }
    case 'zone-add':
      void store.addDropZone(String(fd.get('name') ?? ''), String(fd.get('localPath') ?? ''));
      form.reset();
      break;
    case 'clipboard-push':
      void store.pushClipboardText(String(fd.get('text') ?? ''));
      form.reset();
      break;
    case 'macro-add':
      void store.addMacro(String(fd.get('label') ?? ''), String(fd.get('command') ?? ''));
      form.reset();
      break;
    case 'notif-reply': {
      const id = form.getAttribute('data-id');
      const reply = String(fd.get('reply') ?? '');
      if (id && reply.trim()) {
        void store.replyNotification(id, reply);
      }
      break;
    }
    case 'tunnel-open': {
      const port = Number(fd.get('port'));
      void store.openTunnel(port, `Yerel Site :${port}`);
      form.reset();
      break;
    }
    case 'handoff-add':
      void store.addHandoffItem(String(fd.get('url') ?? ''), '');
      form.reset();
      break;
    case 'rule-add':
      void store.addAutomationRule(
        String(fd.get('name') ?? ''),
        String(fd.get('trigger') ?? 'incoming_call'),
        String(fd.get('action') ?? 'duck_audio_and_pause_media'),
      );
      form.reset();
      break;
  }
});

window.addEventListener('keydown', (evt) => {
  if (evt.key === 'Escape' && store.getState().qrModalOpen) {
    store.closeQrModal();
    return;
  }
  const tag = (evt.target as HTMLElement)?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
  const idx = Number(evt.key) - 1;
  if (idx >= 0 && idx < NAV_TABS.length) {
    store.setSection(NAV_TABS[idx].id);
  }
});

renderFull(store.getState());
void store.init();
