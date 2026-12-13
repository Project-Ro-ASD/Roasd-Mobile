import { AppState } from '../state/store';
import { escapeHtml, formatBytes } from '../ui/format';
import { icon } from '../ui/icons';

export function renderFilesView(state: AppState): string {
  return `
    <article class="card">
      <div class="card-head">
        <div>
          <h2>${icon('upload', 18)} Dosya Gönder ve Aktarımlar</h2>
          <p class="card-subtitle">Bilgisayar ve telefon arasında hızlı dosya paylaşımı</p>
        </div>
      </div>

      <form class="inline-form" data-form="transfer-send">
        <input
          type="text"
          name="relativePath"
          placeholder="Dosya yolu girin (ör. ~/Belgeler/rapor.pdf)"
          required
        />
        <select name="direction" aria-label="Aktarım Yönü">
          <option value="pc_to_phone">Telefona</option>
          <option value="phone_to_pc">Bilgisayara</option>
        </select>
        <button type="submit">Gönder</button>
      </form>

      ${
        state.transfers.length === 0
          ? `<p class="empty-note">Aktif dosya aktarımı yok.</p>`
          : `<div class="item-list">
              ${state.transfers
                .map((tr) => {
                  const pct =
                    tr.totalBytes > 0
                      ? Math.min(100, Math.round((tr.transferredBytes / tr.totalBytes) * 100))
                      : 0;
                  const dirLabel = tr.direction === 'pc_to_phone' ? 'Telefona' : 'Bilgisayara';
                  const statusLabel =
                    tr.status === 'completed'
                      ? 'Tamamlandı'
                      : tr.status === 'paused'
                        ? 'Duraklatıldı'
                        : tr.status === 'failed'
                          ? 'Başarısız'
                          : `%${pct}`;
                  return `
                    <div class="item-row">
                      <div class="item-main">
                        <span class="item-title">${escapeHtml(tr.relativePath)}</span>
                        <span class="item-sub">${dirLabel} · ${formatBytes(tr.totalBytes)} · ${statusLabel}</span>
                        ${
                          tr.status === 'transferring'
                            ? `<progress max="100" value="${pct}" style="margin-top:0.35rem"></progress>`
                            : ''
                        }
                      </div>
                      <div class="item-actions">
                        <button
                          class="small ghost"
                          data-action="transfer-cancel"
                          data-id="${escapeHtml(tr.id)}"
                          aria-label="Kaldır"
                        >
                          ${icon('close', 14)}
                        </button>
                      </div>
                    </div>
                  `;
                })
                .join('')}
            </div>`
      }
    </article>

    <div class="two-col">
      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('folderSync', 18)} Klasör Eşitleme</h2>
            <p class="card-subtitle">Seçili klasörler otomatik güncel kalır</p>
          </div>
        </div>

        <div class="item-list">
          ${state.dropZones
            .map(
              (zone) => `
              <div class="setting-row">
                <div class="setting-label">
                  <strong>${escapeHtml(zone.name)}</strong>
                  <small>${escapeHtml(zone.localPath)}</small>
                </div>
                <input
                  type="checkbox"
                  role="switch"
                  aria-label="${escapeHtml(zone.name)}"
                  data-action="zone-toggle"
                  data-id="${escapeHtml(zone.id)}"
                  ${zone.watching ? 'checked' : ''}
                />
              </div>
            `,
            )
            .join('')}
        </div>

        <details class="subtle-disclosure">
          <summary>Klasör Ekle</summary>
          <form data-form="zone-add">
            <input type="text" name="name" placeholder="Klasör adı" required />
            <input type="text" name="localPath" placeholder="Klasör yolu (ör. ~/Belgeler/Paylaş)" required />
            <button type="submit" class="small">Ekle</button>
          </form>
        </details>
      </article>

      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('hardDrive', 18)} Telefon Dosyaları</h2>
            <p class="card-subtitle">Telefon depolamasını dosya yöneticisinde açın</p>
          </div>
        </div>

        <p class="item-sub" style="margin-bottom:1.1rem">
          Fotoğraf, belge ve indirilen dosyalarınıza doğrudan bilgisayarınızdan erişin.
        </p>

        <button class="outline" data-action="open-files">
          ${icon('external', 15)} Dosyalara Göz At
        </button>
      </article>
    </div>

    <article class="card">
      <div class="card-head">
        <div>
          <h2>${icon('clipboard', 18)} Pano Geçmişi</h2>
          <p class="card-subtitle">Kopyalanan metin ve görseller cihazlar arasında paylaşılır</p>
        </div>
        <label>
          <input
            type="checkbox"
            role="switch"
            data-action="clipboard-privacy"
            ${state.clipboardPrivacyFilter ? 'checked' : ''}
          />
          <span>Şifreleri gizle</span>
        </label>
      </div>

      <form class="inline-form" data-form="clipboard-push">
        <input type="text" name="text" placeholder="Telefona göndermek istediğiniz metni yazın…" required />
        <button type="submit">Gönder</button>
      </form>

      ${
        state.clipboardHistory.length === 0
          ? `<p class="empty-note">Henüz paylaşılan pano öğesi yok.</p>`
          : `<div class="item-list">
              ${state.clipboardHistory
                .map((item) => {
                  const hidden = item.sensitive && !item.revealed;
                  const displayText = hidden
                    ? '••••••••••••'
                    : item.text ?? 'Görsel öğesi';
                  return `
                    <div class="item-row">
                      ${
                        item.imageDataUrl
                          ? `<img class="clip-thumb" src="${escapeHtml(item.imageDataUrl)}" alt="Pano görseli" />`
                          : ''
                      }
                      <div class="item-main">
                        <span class="item-title">${escapeHtml(displayText)}</span>
                        <span class="item-sub">
                          ${item.origin === 'phone' ? 'Telefon' : 'Bilgisayar'} · ${escapeHtml(item.timestampLabel)}${item.sensitive ? ' · Hassas' : ''}
                        </span>
                      </div>
                      <div class="item-actions">
                        ${
                          item.sensitive
                            ? `<button class="small outline" data-action="clipboard-reveal" data-id="${escapeHtml(item.id)}">
                                 ${item.revealed ? 'Gizle' : 'Göster'}
                               </button>`
                            : ''
                        }
                        ${
                          item.text && !hidden
                            ? `<button class="small outline" data-action="copy-text" data-copy="${escapeHtml(item.text)}">
                                 ${icon('copy', 13)} Kopyala
                               </button>`
                            : ''
                        }
                      </div>
                    </div>
                  `;
                })
                .join('')}
            </div>`
      }
    </article>
  `;
}
