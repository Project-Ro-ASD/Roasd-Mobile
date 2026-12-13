import { AppState } from '../state/store';
import { escapeHtml, formatBytes } from '../ui/format';
import { icon } from '../ui/icons';

export function renderFilesView(state: AppState): string {
  return `
    <div class="section-header">
      <div>
        <h2>Dosya, Senkron &amp; Pano</h2>
        <p class="muted">Kaldığı yerden devam eden SHA-256 aktarım (M02), Drop Zone klasör senkronu (M03), canlı WebDAV bağlantısı (M04) ve gizlilik filtreli zengin pano (M05).</p>
      </div>
    </div>

    <div class="grid-2">
      <!-- M02: Resumable Chunked Transfer -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M02</span>
            <div>
              <h3>Resumable Dosya Aktarım Kuyruğu</h3>
              <span class="sublabel">.roasd.part kaldığı yerden devam · Streaming SHA-256</span>
            </div>
          </div>
          <span class="pill pill-accent">${state.transfers.length} Görev</span>
        </div>

        <form class="inline-form" data-form="m02-send">
          <input type="text" name="relativePath" placeholder="Örn: Videos/kayit-4k.mp4 veya klasör/dosya.zip" />
          <select name="direction">
            <option value="pc_to_phone">Fedora → S24 FE</option>
            <option value="phone_to_pc">S24 FE → Fedora</option>
          </select>
          <button type="submit" class="btn btn-primary btn-sm">${icon('upload', 15)} Gönder</button>
        </form>

        <div class="stack-list mt-12">
          ${state.transfers
            .map((tr) => {
              const pct = tr.totalBytes > 0 ? Math.min(100, Math.round((tr.transferredBytes / tr.totalBytes) * 100)) : 0;
              return `
                <div class="list-item transfer-item">
                  <div class="item-top">
                    <div class="item-title-col">
                      <strong class="truncate" title="${escapeHtml(tr.relativePath)}">${escapeHtml(tr.relativePath)}</strong>
                      <div class="meta-line">
                        <span>${tr.direction === 'phone_to_pc' ? 'S24 FE → Fedora' : 'Fedora → S24 FE'}</span>
                        <span>·</span>
                        <span class="mono">${formatBytes(tr.transferredBytes)} / ${formatBytes(tr.totalBytes)}</span>
                        ${tr.speedMbps > 0 ? `<span>·</span><span class="mono text-accent">${tr.speedMbps.toFixed(1)} Mbps</span>` : ''}
                      </div>
                    </div>
                    <div class="btn-row">
                      ${
                        tr.status !== 'completed'
                          ? `<button class="btn btn-xs btn-secondary" data-action="m02-toggle" data-id="${tr.id}">${tr.status === 'transferring' ? 'Duraklat' : 'Devam Et'}</button>`
                          : ''
                      }
                      <button class="btn btn-xs btn-ghost" data-action="m02-cancel" data-id="${tr.id}" title="Kaldır">${icon('trash', 13)}</button>
                    </div>
                  </div>
                  <div class="progress-track">
                    <div class="progress-fill ${tr.status === 'completed' ? 'success' : tr.status === 'paused' ? 'warning' : 'accent'}" style="width:${pct}%"></div>
                  </div>
                  <div class="badge-row">
                    <span class="chip ${tr.verifiedSha256 ? 'chip-ok' : ''}">
                      ${tr.verifiedSha256 ? icon('check', 12) : ''}
                      SHA-256: <code class="mono">${tr.sha256Hex.slice(0, 12)}…</code>
                    </span>
                    ${tr.resumeOffset > 0 ? `<span class="chip chip-accent">Resume @ ${formatBytes(tr.resumeOffset)}</span>` : ''}
                    <span class="chip">${tr.status === 'completed' ? 'Doğrulandı' : tr.status === 'paused' ? 'Duraklatıldı (.part)' : `%${pct}`}</span>
                  </div>
                </div>
              `;
            })
            .join('')}
        </div>
      </article>

      <!-- M03 & M04 Column -->
      <div class="col-stack">
        <!-- M03: Drop Zone Sync -->
        <article class="card">
          <div class="card-head">
            <div class="card-title-group">
              <span class="module-tag">M03</span>
              <div>
                <h3>Drop Zone Senkron Klasörleri</h3>
                <span class="sublabel">notify watcher + manifest diff + yankı önleme</span>
              </div>
            </div>
          </div>

          <div class="stack-list">
            ${state.dropZones
              .map(
                (z) => `
              <div class="list-item">
                <div class="item-top">
                  <div>
                    <strong>${escapeHtml(z.name)}</strong>
                    <div class="meta-line mono">${escapeHtml(z.localPath)} ↔ ${escapeHtml(z.remotePath)}</div>
                  </div>
                  <div class="btn-row">
                    <button class="btn btn-xs btn-secondary" data-action="m03-rescan" data-id="${z.id}">${icon('refresh', 13)} Tara</button>
                    <label class="switch-inline compact">
                      <input type="checkbox" data-action="m03-toggle" data-id="${z.id}" ${z.watching ? 'checked' : ''} />
                      <span class="switch-track"></span>
                    </label>
                  </div>
                </div>
                <div class="badge-row">
                  <span class="chip ${z.watching ? 'chip-ok' : ''}">${z.watching ? 'İzleniyor' : 'Duraklatıldı'}</span>
                  <span class="chip">${z.fileCount} dosya</span>
                  <span class="chip">Son: ${escapeHtml(z.lastSyncedLabel)}</span>
                </div>
              </div>
            `,
              )
              .join('')}
          </div>

          <form class="inline-form mt-12" data-form="m03-add">
            <input type="text" name="name" placeholder="Klasör adı (Örn: DersNotlari)" required />
            <input type="text" name="localPath" placeholder="~/Documents/DersNotlari" required />
            <button type="submit" class="btn btn-sm btn-secondary">${icon('plus', 14)} Ekle</button>
          </form>
        </article>

        <!-- M04: Live WebDAV Mount -->
        <article class="card">
          <div class="card-head">
            <div class="card-title-group">
              <span class="module-tag">M04</span>
              <div>
                <h3>Canlı Dosya Sistemi (WebDAV/FUSE)</h3>
                <span class="sublabel">GNOME Files &amp; KDE Dolphin için kopmayan SAF köprüsü</span>
              </div>
            </div>
            <span class="pill ${state.webdav.running ? 'pill-success' : 'pill-muted'}">
              ${icon('hardDrive', 14)} ${state.webdav.running ? 'Bağlı (47893)' : 'Kapalı'}
            </span>
          </div>

          <div class="kv-box">
            <div class="kv-row">
              <span>WebDAV URL</span>
              <code class="mono">${escapeHtml(state.webdav.webdavUrl)}</code>
              <button class="btn btn-xs btn-ghost" data-action="copy-text" data-copy="${escapeHtml(state.webdav.webdavUrl)}">${icon('copy', 13)}</button>
            </div>
            <div class="kv-row">
              <span>Oturum Token</span>
              <code class="mono">${state.webdavTokenVisible ? escapeHtml(state.webdav.authToken) : '••••••••••••••••••••'}</code>
              <button class="btn btn-xs btn-ghost" data-action="m04-toggle-token" title="Göster/Gizle">
                ${icon(state.webdavTokenVisible ? 'eyeOff' : 'eye', 13)}
              </button>
            </div>
            <div class="kv-row">
              <span>GVFS / GIO Komutu</span>
              <code class="mono">${escapeHtml(state.webdav.gioCommand)}</code>
              <button class="btn btn-xs btn-ghost" data-action="copy-text" data-copy="${escapeHtml(state.webdav.gioCommand)}">${icon('copy', 13)}</button>
            </div>
          </div>

          <div class="card-footer">
            <span class="muted small">${escapeHtml(state.webdav.rootLabel)} · ${state.webdav.readOnly ? 'Salt Okunur' : 'Okuma/Yazma'}</span>
            <button class="btn btn-sm btn-primary" data-action="m04-open">${icon('external', 14)} Dosya Yöneticisinde Aç</button>
          </div>
        </article>
      </div>
    </div>

    <!-- M05: Smart Rich Clipboard -->
    <article class="card mt-16">
      <div class="card-head">
        <div class="card-title-group">
          <span class="module-tag">M05</span>
          <div>
            <h3>Zengin Pano Geçmişi &amp; Şifre Gizlilik Filtresi</h3>
            <span class="sublabel">Son 20 metin/görsel öğesi · Android EXTRA_IS_SENSITIVE + KeePassXC/Bitwarden koruması</span>
          </div>
        </div>
        <span class="pill pill-accent">${icon('shield', 14)} Gizlilik Filtresi Aktif</span>
      </div>

      <form class="inline-form" data-form="m05-push">
        <input type="text" name="text" placeholder="S24 FE panosuna metin gönder (şifre veya 'secret' içeren metinler otomatik engellenir)..." />
        <button type="submit" class="btn btn-primary btn-sm">${icon('clipboard', 15)} Panoya Gönder</button>
      </form>

      <div class="clipboard-grid mt-12">
        ${state.clipboardHistory
          .map((item) => {
            const masked = item.sensitive && !item.revealed;
            return `
              <div class="clip-card ${item.sensitive ? 'sensitive' : ''}">
                <div class="clip-top">
                  <div class="badge-row">
                    <span class="chip ${item.origin === 's24fe' ? 'chip-accent' : ''}">${item.origin === 's24fe' ? 'S24 FE' : 'Fedora'}</span>
                    <span class="chip">${escapeHtml(item.mimeType)}</span>
                    ${
                      item.sensitive
                        ? `<span class="chip chip-danger">${icon('lock', 12)} Hassas · Senkron Engellendi</span>`
                        : ''
                    }
                  </div>
                  <span class="muted small">${escapeHtml(item.timestampLabel)}</span>
                </div>

                ${
                  item.imageDataUrl
                    ? `<div class="clip-img-wrap"><img src="${item.imageDataUrl}" alt="Pano görseli" /></div>`
                    : ''
                }

                ${
                  item.text
                    ? `<div class="clip-body ${masked ? 'masked-text' : ''}">${
                        masked ? '•••••••••••••••••••••••••••• (Gizli Parola Maskelendi)' : escapeHtml(item.text)
                      }</div>`
                    : ''
                }

                <div class="clip-footer">
                  <span class="muted small">${escapeHtml(item.sourceApp)}</span>
                  <div class="btn-row">
                    ${
                      item.sensitive
                        ? `<button class="btn btn-xs btn-ghost" data-action="m05-reveal" data-id="${item.id}">${icon(item.revealed ? 'eyeOff' : 'eye', 13)} ${item.revealed ? 'Gizle' : 'Göster'}</button>`
                        : ''
                    }
                    ${
                      item.text
                        ? `<button class="btn btn-xs btn-secondary" data-action="copy-text" data-copy="${escapeHtml(item.text)}">${icon('copy', 13)} Kopyala</button>`
                        : ''
                    }
                  </div>
                </div>
              </div>
            `;
          })
          .join('')}
      </div>
    </article>
  `;
}
