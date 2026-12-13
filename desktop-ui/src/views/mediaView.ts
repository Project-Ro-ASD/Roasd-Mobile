import { AppState } from '../state/store';
import { escapeHtml } from '../ui/format';
import { icon, IconName } from '../ui/icons';

const QUICK_APPS: { pkg: string; label: string }[] = [
  { pkg: 'com.whatsapp', label: 'WhatsApp' },
  { pkg: 'org.telegram.messenger', label: 'Telegram' },
  { pkg: 'com.instagram.android', label: 'Instagram' },
  { pkg: 'com.samsung.android.app.notes', label: 'Notlar' },
];

export function renderMediaView(state: AppState): string {
  const ramPct =
    state.systemStats.ram_total_mb > 0
      ? Math.min(100, Math.round((state.systemStats.ram_used_mb / state.systemStats.ram_total_mb) * 100))
      : 0;
  const cpuPct = Math.min(100, Math.round(state.systemStats.cpu_percent));

  return `
    <div class="two-col">
      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('media', 18)} Ekran Yansıtma</h2>
            <p class="card-subtitle">Telefon ekranını bilgisayarda görüntüleyin</p>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Ekran Yansıtma"
            data-action="mirror-toggle"
            ${state.screenMirror.active ? 'checked' : ''}
          />
        </div>

        <div class="segmented" role="group" aria-label="Yansıtma Modu">
          <button
            type="button"
            data-action="mirror-mode"
            data-mode="full_screen"
            aria-pressed="${state.screenMirror.mode === 'full_screen'}"
          >
            Tam Ekran
          </button>
          <button
            type="button"
            data-action="mirror-mode"
            data-mode="single_app"
            aria-pressed="${state.screenMirror.mode === 'single_app'}"
          >
            Tek Uygulama
          </button>
        </div>

        ${
          state.screenMirror.mode === 'single_app'
            ? `<div style="margin-top:0.85rem">
                <label>
                  Uygulama
                  <select data-action="mirror-app">
                    ${QUICK_APPS.map(
                      (app) => `
                        <option
                          value="${escapeHtml(app.pkg)}"
                          data-label="${escapeHtml(app.label)}"
                          ${state.screenMirror.packageName === app.pkg ? 'selected' : ''}
                        >
                          ${escapeHtml(app.label)}
                        </option>
                      `,
                    ).join('')}
                  </select>
                </label>
              </div>`
            : ''
        }
      </article>

      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('camera', 18)} Telefon Kamerası</h2>
            <p class="card-subtitle">Telefonu bilgisayar kamerası olarak kullanın</p>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Telefon Kamerası"
            data-action="webcam-toggle"
            ${state.webcam.active ? 'checked' : ''}
          />
        </div>

        <div class="segmented" role="group" aria-label="Kamera Lensi">
          <button
            type="button"
            data-action="webcam-lens"
            data-lens="back_wide"
            aria-pressed="${state.webcam.lens === 'back_wide'}"
          >
            Geniş
          </button>
          <button
            type="button"
            data-action="webcam-lens"
            data-lens="back_ultrawide"
            aria-pressed="${state.webcam.lens === 'back_ultrawide'}"
          >
            Ultra Geniş
          </button>
          <button
            type="button"
            data-action="webcam-lens"
            data-lens="front"
            aria-pressed="${state.webcam.lens === 'front'}"
          >
            Ön
          </button>
        </div>

        <div class="setting-row" style="margin-top:0.85rem; padding-bottom:0">
          <div class="setting-label">
            <strong>Flaş Işığı</strong>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Flaş Işığı"
            data-action="webcam-torch"
            ${state.webcam.torchOn ? 'checked' : ''}
          />
        </div>

        ${
          state.webcam.active
            ? `<div class="webcam-preview-wrap" id="webcam-preview-wrap">
                <img
                  id="webcam-live-img"
                  class="webcam-preview-img"
                  alt="Canlı Telefon Kamerası"
                  hidden
                />
                <span class="webcam-preview-placeholder" id="webcam-preview-placeholder">
                  Canlı görüntü bekleniyor…
                </span>
              </div>`
            : ''
        }
      </article>

      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('mic', 18)} Ses Köprüsü</h2>
            <p class="card-subtitle">Telefon mikrofonunu veya hoparlörünü kullanın</p>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Ses Köprüsü"
            data-action="audio-toggle"
            ${state.audioBridge.active ? 'checked' : ''}
          />
        </div>

        <div class="segmented" role="group" aria-label="Ses Yönü">
          <button
            type="button"
            data-action="audio-dir"
            data-dir="phone_to_pc_mic"
            aria-pressed="${state.audioBridge.direction === 'phone_to_pc_mic'}"
          >
            Mikrofon
          </button>
          <button
            type="button"
            data-action="audio-dir"
            data-dir="pc_to_phone_speaker"
            aria-pressed="${state.audioBridge.direction === 'pc_to_phone_speaker'}"
          >
            Hoparlör
          </button>
          <button
            type="button"
            data-action="audio-dir"
            data-dir="duplex"
            aria-pressed="${state.audioBridge.direction === 'duplex'}"
          >
            Çift Yönlü
          </button>
        </div>
      </article>

      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('touchpad', 18)} Touchpad ve Sunum</h2>
            <p class="card-subtitle">Telefonu kablosuz fare ve sunum kumandası yapın</p>
          </div>
        </div>

        <div class="setting-row">
          <div class="setting-label">
            <strong>Sunum İşaretçisi</strong>
            <small>Telefonu hareket ettirerek imleci yönlendirin</small>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Sunum İşaretçisi"
            data-action="input-gyro"
            ${state.waylandInput.gyroLaserActive ? 'checked' : ''}
          />
        </div>

        <div class="setting-row">
          <div class="setting-label">
            <strong>Doğal Kaydırma</strong>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Doğal Kaydırma"
            data-action="input-natural"
            ${state.waylandInput.naturalScroll ? 'checked' : ''}
          />
        </div>

        <div class="setting-row">
          <div class="setting-label">
            <strong>İmleç Hızı</strong>
          </div>
          <input
            type="range"
            min="0.5"
            max="2.5"
            step="0.1"
            value="${state.waylandInput.pointerSensitivity}"
            data-action="input-sens"
            style="max-width:9rem"
            aria-label="İmleç Hızı"
          />
        </div>
      </article>
    </div>

    <article class="card">
      <div class="card-head">
        <div>
          <h2>${icon('sliders', 18)} Uygulama Sesleri</h2>
          <p class="card-subtitle">Açık uygulamaların ses düzeyini ayrı ayrı ayarlayın</p>
        </div>
        <div class="card-head-actions">
          <button class="small outline" data-action="mixer-refresh">
            ${icon('refresh', 13)} Yenile
          </button>
          <button class="small outline" data-action="mixer-unduck">Sesi Geri Aç</button>
          <button class="small outline" data-action="mixer-duck">Tümünü Kıs</button>
        </div>
      </div>

      ${
        state.mixerStreams.length === 0
          ? `<p class="empty-note">Ses çalan uygulama bulunamadı.</p>`
          : `<div>
              ${state.mixerStreams
                .map((stream) => {
                  const pct = Math.round(stream.volume * 100);
                  return `
                    <div class="slider-row">
                      <span class="slider-label">${escapeHtml(stream.app_name)}</span>
                      <input
                        type="range"
                        min="0"
                        max="150"
                        value="${stream.muted ? 0 : Math.min(150, pct)}"
                        data-action="mixer-volume"
                        data-stream-id="${stream.stream_id}"
                        aria-label="${escapeHtml(stream.app_name)} ses düzeyi"
                      />
                      <div class="slider-controls">
                        <span data-live-stream="${stream.stream_id}">${stream.muted ? 'Sessiz' : `%${pct}`}</span>
                        <button
                          class="small ghost"
                          data-action="mixer-mute"
                          data-stream-id="${stream.stream_id}"
                          aria-label="${stream.muted ? 'Sesi Aç' : 'Sessize Al'}"
                        >
                          ${icon(stream.muted ? 'volumeMute' : 'volume', 15)}
                        </button>
                      </div>
                    </div>
                  `;
                })
                .join('')}
            </div>`
      }
    </article>

    <article class="card">
      <div class="card-head">
        <div>
          <h2>${icon('zap', 18)} Kısayollar ve Sistem</h2>
          <p class="card-subtitle">Tek dokunuşla bilgisayar işlemleri</p>
        </div>
      </div>

      ${
        state.macros.length === 0
          ? `<p class="empty-note">Henüz kısayol tanımlanmadı.</p>`
          : `<div class="shortcut-grid">
              ${state.macros
                .map(
                  (mac) => `
                  <div class="shortcut-tile-wrap">
                    <button
                      type="button"
                      class="shortcut-tile"
                      data-action="macro-trigger"
                      data-id="${escapeHtml(mac.id)}"
                    >
                      <span class="shortcut-tile-main">
                        ${icon((mac.icon as IconName) || 'zap', 15)}
                        <span>${escapeHtml(mac.label)}</span>
                      </span>
                    </button>
                    <button
                      type="button"
                      class="small ghost shortcut-tile-del"
                      data-action="macro-delete"
                      data-id="${escapeHtml(mac.id)}"
                      aria-label="${escapeHtml(mac.label)} kısayolunu sil"
                    >
                      ${icon('close', 13)}
                    </button>
                  </div>
                `,
                )
                .join('')}
            </div>`
      }

      <details class="subtle-disclosure">
        <summary>Kısayol Ekle</summary>
        <form data-form="macro-add">
          <input type="text" name="label" placeholder="Kısayol adı (ör. Müzik Duraklat)" required />
          <input type="text" name="command" placeholder="Komut (ör. playerctl play-pause)" required />
          <button type="submit" class="small">Kaydet</button>
        </form>
      </details>

      <div class="metric-pair" style="margin-top:1.25rem; margin-bottom:0">
        <div class="metric-box">
          <div class="metric-head">
            <span>İşlemci (CPU)</span>
            <span class="metric-value" data-live="cpu">%${cpuPct}</span>
          </div>
          <progress max="100" value="${cpuPct}" data-live="cpu-bar"></progress>
        </div>

        <div class="metric-box">
          <div class="metric-head">
            <span>Bellek (RAM)</span>
            <span class="metric-value" data-live="ram">%${ramPct}</span>
          </div>
          <progress max="100" value="${ramPct}" data-live="ram-bar"></progress>
        </div>
      </div>
    </article>
  `;
}
