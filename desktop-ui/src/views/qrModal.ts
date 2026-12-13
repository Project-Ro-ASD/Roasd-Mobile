import { AppState } from '../state/store';
import { icon } from '../ui/icons';

export function renderQrModal(state: AppState): string {
  if (!state.qrModalOpen) return '';
  const qr = state.pairingQr;
  const remainingSec = Math.max(0, Math.floor((new Date(qr.expires_at).getTime() - Date.now()) / 1000));
  const min = Math.floor(remainingSec / 60);
  const sec = remainingSec % 60;

  return `
    <div class="qr-backdrop" data-action="close-qr-backdrop">
      <div class="qr-dialog" role="dialog" aria-modal="true" aria-label="QR ile Bağla">
        <div class="qr-dialog-head">
          <h2>QR ile Bağla</h2>
          <button class="small ghost" data-action="close-qr" aria-label="Kapat">
            ${icon('close', 16)}
          </button>
        </div>

        <div class="qr-stage" id="pairing-qr-slot">
          <span class="item-sub">QR kodu hazırlanıyor…</span>
        </div>

        <p class="item-sub" style="margin:0">
          Telefonunuzdaki Roasd-Mobile uygulamasından <strong>QR Tara</strong> seçeneğini açıp bu kodu okutun.
        </p>

        <span class="badge" data-variant="secondary" data-live="qr-countdown">
          Geçerlilik: ${min}:${String(sec).padStart(2, '0')}
        </span>

        <div class="qr-dialog-actions">
          <button class="outline" data-action="refresh-qr">
            ${icon('refresh', 14)} Yenile
          </button>
          <button data-action="close-qr">Kapat</button>
        </div>
      </div>
    </div>
  `;
}
