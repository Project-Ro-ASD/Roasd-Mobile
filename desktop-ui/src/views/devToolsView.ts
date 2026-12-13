import { AppState } from '../state/store';
import { escapeHtml, formatTimestampSecs } from '../ui/format';
import { icon } from '../ui/icons';

export function renderDevToolsView(state: AppState): string {
  const { tunnels, selectedTunnelId, handoffItems, ocrAutoType, ocrSearch, ocrInbox } = state;
  const activeTunnel = tunnels.find((t) => t.id === selectedTunnelId) ?? tunnels[0] ?? null;

  const q = ocrSearch.trim().toLowerCase();
  const filteredOcr = ocrInbox.filter(
    (item) => !q || item.content.toLowerCase().includes(q) || item.kind.toLowerCase().includes(q),
  );

  const kindBadge = (kind: string) => {
    switch (kind) {
      case 'ocr_text':
        return 'OCR Metin';
      case 'qr_code':
        return 'QR Kod';
      case 'barcode':
        return 'Barkod';
      case 'pdf_scan':
        return 'PDF Tarama';
      default:
        return kind;
    }
  };

  return `
    <div class="section-header">
      <div>
        <h2>Geliştirici &amp; Araçlar</h2>
        <p class="muted">Tek tıkla localhost port tünelleme + QR önizleme (M16), zaman damgalı Handoff &amp; çevrimdışı okuma kuyruğu (M17) ve çevrimdışı OCR/QR gelen kutusu (M18).</p>
      </div>
    </div>

    <!-- M16: One-Click Localhost Port Tunnel Manager -->
    <article class="card">
      <div class="card-head">
        <div class="card-title-group">
          <span class="module-tag">M16</span>
          <div>
            <h3>Tek Tıkla Localhost Port Tüneli &amp; QR Önizleme</h3>
            <span class="sublabel">Fedora 127.0.0.1:&lt;port&gt; servisini yerel ağda oturum token'ı ile S24 FE'de anında test edin</span>
          </div>
        </div>
        <div class="btn-row">
          <button class="btn btn-xs btn-secondary" data-action="m16-quick" data-port="3000" data-label="Next/Node :3000">+ :3000</button>
          <button class="btn btn-xs btn-secondary" data-action="m16-quick" data-port="5173" data-label="Vite :5173">+ :5173</button>
          <button class="btn btn-xs btn-secondary" data-action="m16-quick" data-port="8000" data-label="API :8000">+ :8000</button>
        </div>
      </div>

      <div class="tunnel-grid">
        <div>
          <form class="inline-form" data-form="m16-open">
            <input type="number" name="port" min="1" max="65535" placeholder="Port (Örn: 3000)" required class="port-input" />
            <input type="text" name="label" placeholder="Etiket (Örn: React App)" />
            <button type="submit" class="btn btn-sm btn-primary">${icon('globe', 14)} Tünel Aç</button>
          </form>

          <div class="stack-list mt-12">
            ${
              tunnels.length === 0
                ? `<div class="empty-state">Açık localhost tüneli yok. Yukarıdan bir port ekleyin.</div>`
                : tunnels
                    .map(
                      (t) => `
                <div class="list-item tunnel-item ${activeTunnel?.id === t.id ? 'selected' : ''}" data-action="m16-select" data-id="${t.id}">
                  <div class="item-top">
                    <div>
                      <strong>:${t.localPort} · ${escapeHtml(t.label)}</strong>
                      <div class="meta-line mono">${escapeHtml(t.previewUrl)}</div>
                    </div>
                    <div class="btn-row">
                      <button class="btn btn-xs btn-secondary" data-action="copy-text" data-copy="${escapeHtml(t.previewUrl)}" title="URL Kopyala">${icon('copy', 13)}</button>
                      <button class="btn btn-xs btn-ghost" data-action="m16-close" data-id="${t.id}" title="Tüneli Kapat">${icon('trash', 13)}</button>
                    </div>
                  </div>
                  <div class="badge-row">
                    <span class="chip chip-ok">Aktif Proxy</span>
                    <span class="chip mono">127.0.0.1:${t.localPort}</span>
                    <span class="chip">${t.connections} bağlantı</span>
                  </div>
                </div>
              `,
                    )
                    .join('')
            }
          </div>
        </div>

        <div class="subcard tunnel-qr-panel">
          ${
            activeTunnel
              ? `
            <div class="tunnel-qr-head">
              <strong>S24 FE Hızlı Önizleme QR</strong>
              <span class="chip chip-accent mono">:${activeTunnel.localPort}</span>
            </div>
            <div class="qr-stage compact" id="tunnel-qr-slot" data-qr-url="${escapeHtml(activeTunnel.previewUrl)}">
              <div class="qr-loading">QR hazırlanıyor…</div>
            </div>
            <code class="mono small truncate full-w">${escapeHtml(activeTunnel.previewUrl)}</code>
          `
              : `<div class="empty-state">QR önizleme için bir tünel seçin veya oluşturun.</div>`
          }
        </div>
      </div>
    </article>

    <div class="grid-2 mt-16">
      <!-- M17: Smart Handoff & Reading Queue -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M17</span>
            <div>
              <h3>Akıllı Handoff &amp; Çevrimdışı Okuma Kuyruğu</h3>
              <span class="sublabel">YouTube zaman damgası (?t=) koruyucu · xdg-open bildirimli açılış</span>
            </div>
          </div>
          <span class="pill pill-accent">${handoffItems.length} Öğe</span>
        </div>

        <form class="inline-form" data-form="m17-add">
          <input type="url" name="url" placeholder="https://... (S24 FE'ye gönder veya kuyruğa ekle)" required />
          <input type="text" name="title" placeholder="Başlık (opsiyonel)" />
          <button type="submit" class="btn btn-sm btn-primary">${icon('bookmark', 14)} Ekle</button>
        </form>

        <div class="stack-list mt-12">
          ${handoffItems
            .map(
              (item) => `
            <div class="list-item">
              <div class="item-top">
                <div class="item-title-col">
                  <strong>${escapeHtml(item.title)}</strong>
                  <div class="meta-line mono truncate">${escapeHtml(item.url)}</div>
                </div>
                <div class="btn-row">
                  <button class="btn btn-xs btn-secondary" data-action="m17-open" data-id="${item.id}">${icon('external', 13)} Aç</button>
                  <button class="btn btn-xs btn-ghost" data-action="m17-remove" data-id="${item.id}">${icon('trash', 13)}</button>
                </div>
              </div>
              <div class="badge-row">
                <span class="chip">${escapeHtml(item.sourceDevice)}</span>
                ${
                  item.mediaTimestampSecs !== null
                    ? `<span class="chip chip-accent mono">⏱ ${formatTimestampSecs(item.mediaTimestampSecs)}</span>`
                    : ''
                }
                <span class="chip ${item.queueForLater ? 'chip-ok' : ''}">${item.queueForLater ? 'Okuma Kuyruğu' : 'Anlık Handoff'}</span>
                <span class="muted small">${escapeHtml(item.addedAtLabel)}</span>
              </div>
            </div>
          `,
            )
            .join('')}
        </div>
      </article>

      <!-- M18: Offline OCR & QR Scan Inbox -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M18</span>
            <div>
              <h3>Çevrimdışı OCR &amp; QR Gelen Kutusu</h3>
              <span class="sublabel">S24 FE On-Device tarama → Fedora aktif pencere (wtype / ydotool)</span>
            </div>
          </div>
          <label class="switch-inline">
            <input type="checkbox" data-action="m18-autotype" ${ocrAutoType ? 'checked' : ''} />
            <span class="switch-track"></span>
            <span>Otomatik Yaz</span>
          </label>
        </div>

        <div class="search-bar">
          <input
            type="search"
            placeholder="OCR metni, QR veya barkod içinde ara..."
            value="${escapeHtml(ocrSearch)}"
            data-action="m18-search"
          />
        </div>

        <div class="stack-list mt-12">
          ${
            filteredOcr.length === 0
              ? `<div class="empty-state">Aramanızla eşleşen OCR/QR kaydı yok.</div>`
              : filteredOcr
                  .map(
                    (entry) => `
              <div class="list-item">
                <div class="item-top">
                  <div class="badge-row">
                    <span class="chip chip-accent">${icon('scan', 12)} ${kindBadge(entry.kind)}</span>
                    ${entry.injected ? `<span class="chip chip-ok">Pencereye Yazıldı</span>` : ''}
                  </div>
                  <span class="muted small">${escapeHtml(entry.timestampLabel)}</span>
                </div>
                <div class="ocr-content mono">${escapeHtml(entry.content)}</div>
                <div class="card-footer compact">
                  <span></span>
                  <div class="btn-row">
                    <button class="btn btn-xs btn-secondary" data-action="copy-text" data-copy="${escapeHtml(entry.content)}">${icon('copy', 13)} Kopyala</button>
                    <button class="btn btn-xs btn-primary" data-action="m18-inject" data-id="${entry.id}">${icon('zap', 13)} Aktif Pencereye Yaz</button>
                  </div>
                </div>
              </div>
            `,
                  )
                  .join('')
          }
        </div>
      </article>
    </div>
  `;
}
