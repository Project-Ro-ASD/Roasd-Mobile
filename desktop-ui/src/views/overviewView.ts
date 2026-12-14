import { AppState } from '../state/store';
import { TransportKind } from '../types/protocol';
import { escapeHtml, transportLabel } from '../ui/format';
import { icon } from '../ui/icons';

function isBluetooth(t: TransportKind): boolean {
  return t === 'bluetooth_rfcomm' || t === 'bluetooth_ble';
}

export function renderOverviewView(state: AppState): string {
  const peer = state.connectedPeer;
  const isConnected = peer !== null;
  const phoneName = isConnected ? peer.name : 'Telefon Bağlı Değil';

  const phonePercent = isConnected && state.phoneBattery.percent > 0 ? state.phoneBattery.percent : null;
  const hostPercent = Math.max(0, Math.min(100, Math.round(state.hostBattery.percent)));

  const networkOk = state.diagnostics.firewalld_ok;

  return `
    <section class="card hero-card" aria-label="Cihaz Bağlantısı">
      <div class="hero-top">
        <div class="hero-device">
          <div class="hero-icon ${isConnected ? 'connected' : ''}">
            ${icon('phone', 24)}
          </div>
          <div>
            <h1 class="hero-title">${escapeHtml(phoneName)}</h1>
            <div class="hero-meta">
              ${
                isConnected
                  ? `<span class="badge" data-variant="success">Bağlı</span>
                     <span>${escapeHtml(transportLabel(state.activeTransport))}</span>`
                  : `<span class="badge" data-variant="secondary">Bağlantı bekleniyor</span>
                     <span>Eşleştirmek için QR kodu okutun</span>`
              }
            </div>
          </div>
        </div>

        <button data-action="open-qr">
          ${icon('qr', 16)}
          QR ile Bağla
        </button>
      </div>

      <div class="hero-divider">
        <span class="item-sub">Bağlantı yolu</span>
        <div class="segmented" role="group" aria-label="Bağlantı Yolu">
          <button
            type="button"
            data-action="transport-switch"
            data-transport="wifi_lan"
            aria-pressed="${state.activeTransport === 'wifi_lan'}"
          >
            ${icon('wifi', 14)} Wi-Fi
          </button>
          <button
            type="button"
            data-action="transport-switch"
            data-transport="bluetooth_rfcomm"
            aria-pressed="${isBluetooth(state.activeTransport)}"
          >
            ${icon('bluetooth', 14)} Bluetooth
          </button>
          <button
            type="button"
            data-action="transport-switch"
            data-transport="usb_adb"
            aria-pressed="${state.activeTransport === 'usb_adb'}"
          >
            ${icon('usb', 14)} USB
          </button>
        </div>
      </div>
    </section>

    <article class="card" aria-label="Canlı Özellikler">
      <div class="card-head">
        <h2>Canlı Özellik Özeti</h2>
        <span class="badge" data-variant="secondary">Düşük Güç · Eş Zamanlı</span>
      </div>

      <div class="item-list">
        <div class="item-row">
          <div class="item-main">
            <strong>Touchpad &amp; Hızlı Kumanda</strong>
            <span class="item-sub">Sanal Wayland imleç, kaydırma ve tek tıkla kısayollar hazır</span>
          </div>
          <span class="badge" data-variant="${isConnected ? 'success' : 'secondary'}">${isConnected ? 'Hazır' : 'Bekliyor'}</span>
        </div>

        <div class="item-row">
          <div class="item-main">
            <strong>Anlık Dosya Gönderimi</strong>
            <span class="item-sub">${
              state.transfers.length > 0
                ? `Son aktarım: ${escapeHtml(state.transfers[0].relativePath)} (%${Math.round(
                    state.transfers[0].totalBytes > 0
                      ? (state.transfers[0].transferredBytes / state.transfers[0].totalBytes) * 100
                      : state.transfers[0].status === 'completed'
                        ? 100
                        : 0
                  )})`
                : 'Gelen dosyalar otomatik bildirimle klasörde açılır'
            }</span>
          </div>
          <button class="small outline" data-action="open-download-dir">Klasörü Aç</button>
        </div>

        <div class="item-row">
          <div class="item-main">
            <strong>Akıllı Ortak Pano</strong>
            <span class="item-sub">${
              state.clipboardHistory.length > 0
                ? escapeHtml(
                    state.clipboardHistory[0].sensitive
                      ? 'Gizli içerik korundu'
                      : (state.clipboardHistory[0].text ?? 'Görsel içerik').slice(0, 56)
                  )
                : 'Çift yönlü pano · Şifre ve API anahtarı gizlilik kalkanı açık'
            }</span>
          </div>
          <span class="badge" data-variant="success">${state.clipboardPrivacyFilter ? 'Kalkan Açık' : 'Kalkan Kapalı'}</span>
        </div>
      </div>
    </article>

    <article class="card" aria-label="Pil Durumu">
      <div class="card-head">
        <h2>${icon('battery', 18)} Pil Durumu</h2>
      </div>

      <div class="metric-pair">
        <div class="metric-box">
          <div class="metric-head">
            <span>Telefon${phonePercent !== null && state.phoneBattery.charging ? ' · Şarj oluyor' : ''}</span>
            <span class="metric-value">${phonePercent !== null ? `%${Math.round(phonePercent)}` : '—'}</span>
          </div>
          <progress max="100" value="${phonePercent ?? 0}"></progress>
        </div>

        <div class="metric-box">
          <div class="metric-head">
            <span>Bilgisayar${state.hostBattery.charging ? ' · Şarj oluyor' : ''}</span>
            <span class="metric-value">%${hostPercent}</span>
          </div>
          <progress max="100" value="${hostPercent}"></progress>
        </div>
      </div>

      <div class="setting-row">
        <div class="setting-label">
          <strong>%80 Pil Koruması</strong>
          <small>Telefon pili %80 seviyesine ulaştığında bildirim verir</small>
        </div>
        <input
          type="checkbox"
          role="switch"
          aria-label="%80 Pil Koruması"
          data-action="charge-guard-toggle"
          ${state.chargeGuardEnabled ? 'checked' : ''}
        />
      </div>
    </article>

    <div class="status-line" aria-label="Ağ Durumu">
      <div class="status-line-text">
        <span class="status-dot ${networkOk ? 'ok' : 'warn'}"></span>
        <span>${networkOk ? 'Yerel ağ bağlantısı hazır' : 'Yerel ağ izni gerekiyor'}</span>
      </div>
      ${
        !networkOk
          ? `<button class="small outline" data-action="repair-firewall">Ağ İznini Düzelt</button>`
          : ''
      }
    </div>
  `;
}
