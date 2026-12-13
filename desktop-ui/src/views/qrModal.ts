import { AppState } from '../state/store';
import { escapeHtml } from '../ui/format';
import { icon } from '../ui/icons';

export function renderQrModal(state: AppState): string {
  if (!state.qrModalOpen) return '';
  const qr = state.pairingQr;
  const remainingSec = Math.max(0, Math.floor((new Date(qr.expires_at).getTime() - Date.now()) / 1000));
  const min = Math.floor(remainingSec / 60);
  const sec = remainingSec % 60;

  return `
    <div class="modal-backdrop" data-action="close-qr-backdrop">
      <div class="modal-card" role="dialog" aria-modal="true" aria-label="QR Kod ile Cihaz Eşleştirme">
        <div class="modal-head">
          <div>
            <span class="module-tag">M20 · TLS 1.3 + Ed25519</span>
            <h3>Galaxy S24 FE ile QR Eşleştirme</h3>
          </div>
          <button class="btn btn-icon btn-ghost" data-action="close-qr" aria-label="Kapat">${icon('close', 18)}</button>
        </div>

        <div class="qr-modal-body">
          <div class="qr-stage" id="pairing-qr-slot">
            <div class="qr-loading">QR kod hazırlanıyor…</div>
          </div>

          <div class="qr-details">
            <p class="muted small">
              S24 FE üzerindeki <strong>Roasd-Mobile</strong> uygulamasından <em>Eşleştir → QR Tara</em> adımını açın.
              Eşleştirme anahtarı yalnızca yerel ağda Ed25519 imzasıyla doğrulanır.
            </p>
            <div class="kv-box">
              <div class="kv-row">
                <span>Host IP</span>
                <code class="mono">${escapeHtml(qr.host_ips.join(', '))}</code>
              </div>
              <div class="kv-row">
                <span>Kontrol Portu</span>
                <code class="mono">TCP ${qr.port}</code>
              </div>
              <div class="kv-row">
                <span>Ed25519 Parmak İzi</span>
                <code class="mono small">${escapeHtml(qr.fingerprint)}</code>
              </div>
              <div class="kv-row">
                <span>Tek Kullanımlık Nonce</span>
                <code class="mono">${escapeHtml(qr.pairing_nonce)}</code>
              </div>
              <div class="kv-row">
                <span>Geçerlilik</span>
                <strong class="mono text-accent">${min}:${String(sec).padStart(2, '0')}</strong>
              </div>
            </div>
          </div>
        </div>

        <div class="modal-footer">
          <button class="btn btn-secondary" data-action="refresh-qr">${icon('refresh', 15)} Yeni QR Oluştur</button>
          <button class="btn btn-primary" data-action="close-qr">Tamam</button>
        </div>
      </div>
    </div>
  `;
}
