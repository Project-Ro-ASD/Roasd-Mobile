import { AppState } from '../state/store';
import { escapeHtml, formatUptime } from '../ui/format';
import { icon, IconName } from '../ui/icons';

const S24_APP_PRESETS = [
  { pkg: 'com.whatsapp', label: 'WhatsApp' },
  { pkg: 'com.google.android.youtube', label: 'YouTube' },
  { pkg: 'com.samsung.android.app.notes', label: 'Samsung Notes' },
  { pkg: 'com.sec.android.gallery3d', label: 'Galeri' },
  { pkg: 'org.telegram.messenger', label: 'Telegram' },
];

export function renderMediaView(state: AppState): string {
  const { screenMirror, webcam, audioBridge, mixerStreams, waylandInput, macros, systemStats, editingMacroId } = state;
  const ramPct = Math.round((systemStats.ram_used_mb / Math.max(1, systemStats.ram_total_mb)) * 100);
  const diskPct = Math.round((systemStats.disk_used_gb / Math.max(1, systemStats.disk_total_gb)) * 100);

  const editingMacro = editingMacroId ? macros.find((m) => m.id === editingMacroId) ?? null : null;

  // Gyro pointer coordinates normalized to [-42%, +42%] inside reticle box
  const dotX = Math.max(-42, Math.min(42, waylandInput.yawDeg * 2.5));
  const dotY = Math.max(-42, Math.min(42, waylandInput.pitchDeg * 3.2));

  return `
    <div class="section-header">
      <div>
        <h2>Ekran, Medya &amp; Girdi</h2>
        <p class="muted">DeX benzeri tek uygulama yansıtma (M06), S24 FE Sanal Webcam (M07), Opus Ses Köprüsü (M08), PipeWire Mikser (M09), Wayland Touchpad/Jiroskop (M10) ve Makro Deck &amp; Sistem Monitörü (M11).</p>
      </div>
    </div>

    <div class="grid-3">
      <!-- M06: Screen & Single-App Mirror -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M06</span>
            <div>
              <h3>Ekran &amp; DeX Uygulama Yansıtma</h3>
              <span class="sublabel">TCP 47894 · H.264/H.265 / scrcpy</span>
            </div>
          </div>
          <span class="pill ${screenMirror.active ? 'pill-success' : 'pill-muted'}">
            ${screenMirror.active ? 'Yayında' : 'Hazır'}
          </span>
        </div>

        <div class="seg-control">
          <button class="seg-btn ${screenMirror.mode === 'full_screen' ? 'active' : ''}" data-action="m06-mode" data-mode="full_screen">Tam Ekran</button>
          <button class="seg-btn ${screenMirror.mode === 'single_app' ? 'active' : ''}" data-action="m06-mode" data-mode="single_app">Tek Uygulama (DeX)</button>
        </div>

        ${
          screenMirror.mode === 'single_app'
            ? `
          <div class="field-group mt-10">
            <label>S24 FE Hedef Uygulama</label>
            <div class="chip-select">
              ${S24_APP_PRESETS.map(
                (app) => `
                <button
                  class="chip-btn ${screenMirror.packageName === app.pkg ? 'active' : ''}"
                  data-action="m06-app"
                  data-pkg="${app.pkg}"
                  data-label="${app.label}"
                >${app.label}</button>
              `,
              ).join('')}
            </div>
          </div>
        `
            : ''
        }

        <div class="grid-2 compact mt-10">
          <div class="field-group">
            <label>Çözünürlük</label>
            <select data-action="m06-res">
              <option value="1280x720" ${screenMirror.resolution === '1280x720' ? 'selected' : ''}>1280×720 (720p)</option>
              <option value="1920x1080" ${screenMirror.resolution === '1920x1080' ? 'selected' : ''}>1920×1080 (1080p)</option>
              <option value="2340x1080" ${screenMirror.resolution === '2340x1080' ? 'selected' : ''}>2340×1080 (S24 FE Native)</option>
            </select>
          </div>
          <div class="field-group">
            <label>FPS &amp; Bitrate</label>
            <select data-action="m06-fps">
              <option value="30" ${screenMirror.fps === 30 ? 'selected' : ''}>30 FPS · 8 Mbps</option>
              <option value="60" ${screenMirror.fps === 60 ? 'selected' : ''}>60 FPS · 12 Mbps</option>
              <option value="120" ${screenMirror.fps === 120 ? 'selected' : ''}>120 FPS · 20 Mbps</option>
            </select>
          </div>
        </div>

        <div class="card-footer">
          <span class="mono small muted">Port ${screenMirror.streamPort}</span>
          <button
            class="btn btn-sm ${screenMirror.active ? 'btn-danger' : 'btn-primary'}"
            data-action="m06-toggle"
          >
            ${icon(screenMirror.active ? 'stop' : 'play', 14)}
            ${screenMirror.active ? 'Yansıtmayı Durdur' : 'Yansıtmayı Başlat'}
          </button>
        </div>
      </article>

      <!-- M07: S24 FE Virtual Webcam -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M07</span>
            <div>
              <h3>S24 FE Sanal Webcam</h3>
              <span class="sublabel">v4l2loopback · ${escapeHtml(webcam.devicePath)}</span>
            </div>
          </div>
          <span class="pill ${webcam.active ? 'pill-success' : 'pill-muted'}">
            ${icon('camera', 14)} ${webcam.active ? 'Aktif' : 'Beklemede'}
          </span>
        </div>

        <div class="field-group">
          <label>S24 FE Kamera Lensi</label>
          <div class="seg-control">
            <button class="seg-btn ${webcam.lens === 'back_wide' ? 'active' : ''}" data-action="m07-lens" data-lens="back_wide">Arka 50MP</button>
            <button class="seg-btn ${webcam.lens === 'back_ultrawide' ? 'active' : ''}" data-action="m07-lens" data-lens="back_ultrawide">Ultra Geniş</button>
            <button class="seg-btn ${webcam.lens === 'front' ? 'active' : ''}" data-action="m07-lens" data-lens="front">Ön Kamera</button>
          </div>
        </div>

        <div class="grid-2 compact mt-10">
          <div class="field-group">
            <label>Çözünürlük</label>
            <select data-action="m07-res">
              <option value="1280x720" ${webcam.resolution === '1280x720' ? 'selected' : ''}>720p HD</option>
              <option value="1920x1080" ${webcam.resolution === '1920x1080' ? 'selected' : ''}>1080p FHD</option>
              <option value="3840x2160" ${webcam.resolution === '3840x2160' ? 'selected' : ''}>4K UHD</option>
            </select>
          </div>
          <div class="field-group">
            <label>Flaş / Dolgu Işığı</label>
            <button class="btn btn-sm ${webcam.torchOn ? 'btn-warning' : 'btn-secondary'} full-w" data-action="m07-torch">
              ${icon('zap', 14)} ${webcam.torchOn ? 'Flaş Açık' : 'Flaş Kapalı'}
            </button>
          </div>
        </div>

        <div class="badge-row mt-10">
          <span class="chip ${webcam.v4l2Loaded ? 'chip-ok' : 'chip-danger'}">v4l2loopback: ${webcam.v4l2Loaded ? 'Yüklü' : 'Eksik'}</span>
          <span class="chip mono">UDP ${webcam.udpPort}</span>
        </div>

        <div class="card-footer">
          <span class="muted small">OBS / Meet / Zoom uyumlu</span>
          <button class="btn btn-sm ${webcam.active ? 'btn-danger' : 'btn-primary'}" data-action="m07-toggle">
            ${icon(webcam.active ? 'stop' : 'camera', 14)}
            ${webcam.active ? 'Kamerayı Kapat' : 'Kamerayı Başlat'}
          </button>
        </div>
      </article>

      <!-- M08: Bidirectional Opus Audio Bridge -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M08</span>
            <div>
              <h3>Çift Yönlü Opus Ses Köprüsü</h3>
              <span class="sublabel">PipeWire virtual sink/mic · UDP 47896</span>
            </div>
          </div>
          <span class="pill ${audioBridge.active ? 'pill-success' : 'pill-muted'}">
            ${icon('mic', 14)} ${audioBridge.active ? 'Akışta' : 'Hazır'}
          </span>
        </div>

        <div class="field-group">
          <label>Ses Yönü</label>
          <div class="radio-stack">
            <button class="radio-card ${audioBridge.direction === 'phone_to_pc_mic' ? 'active' : ''}" data-action="m08-dir" data-dir="phone_to_pc_mic">
              <strong>S24 FE → Kablosuz Mikrofon</strong>
              <span>Telefonu Fedora PipeWire mikrofonu olarak kullan</span>
            </button>
            <button class="radio-card ${audioBridge.direction === 'pc_to_phone_speaker' ? 'active' : ''}" data-action="m08-dir" data-dir="pc_to_phone_speaker">
              <strong>Fedora → Kablosuz Hoparlör / Kulaklık</strong>
              <span>PC sesini düşük gecikmeli olarak S24 FE'ye aktar</span>
            </button>
            <button class="radio-card ${audioBridge.direction === 'duplex' ? 'active' : ''}" data-action="m08-dir" data-dir="duplex">
              <strong>Tam Çift Yönlü (Full Duplex)</strong>
              <span>Mikrofon + hoparlör eşzamanlı Opus 20ms</span>
            </button>
          </div>
        </div>

        <div class="card-footer">
          <span class="mono small muted">${audioBridge.sampleRate / 1000} kHz · ${audioBridge.frameMs}ms · ~${audioBridge.latencyMs}ms</span>
          <button class="btn btn-sm ${audioBridge.active ? 'btn-danger' : 'btn-primary'}" data-action="m08-toggle">
            ${icon(audioBridge.active ? 'stop' : 'play', 14)}
            ${audioBridge.active ? 'Durdur' : 'Başlat'}
          </button>
        </div>
      </article>
    </div>

    <div class="grid-2 mt-16">
      <!-- M09: Live Per-App PipeWire Audio Mixer -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M09</span>
            <div>
              <h3>Uygulama Bazlı PipeWire Ses Mikseri</h3>
              <span class="sublabel">pactl / wpctl sink-inputs · %0 – %150 yükseltme destekli</span>
            </div>
          </div>
          <button class="btn btn-xs btn-secondary" data-action="m09-duck">
            ${icon('volume', 13)} %15 Duck (Çağrı Modu)
          </button>
        </div>

        <div class="mixer-list">
          ${mixerStreams
            .map((s) => {
              const pct = Math.round(s.volume * 100);
              return `
                <div class="mixer-row ${s.muted ? 'muted-row' : ''}">
                  <button
                    class="btn btn-icon btn-sm ${s.muted ? 'btn-danger' : 'btn-secondary'}"
                    data-action="m09-mute"
                    data-stream-id="${s.stream_id}"
                    title="${s.muted ? 'Sesi Aç' : 'Sustur'}"
                  >
                    ${icon(s.muted ? 'volumeMute' : 'volume', 16)}
                  </button>
                  <div class="mixer-info">
                    <div class="mixer-labels">
                      <strong>${escapeHtml(s.app_name)}</strong>
                      <span class="muted small truncate">${escapeHtml(s.media_name)}</span>
                    </div>
                    <input
                      type="range"
                      min="0"
                      max="150"
                      step="1"
                      value="${pct}"
                      data-action="m09-volume"
                      data-stream-id="${s.stream_id}"
                    />
                  </div>
                  <span class="mixer-pct mono" data-live-stream="${s.stream_id}">${s.muted ? 'MUTE' : `${pct}%`}</span>
                </div>
              `;
            })
            .join('')}
        </div>
      </article>

      <!-- M10: Wayland Multi-Touch Touchpad & Gyroscope Laser -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M10</span>
            <div>
              <h3>Wayland Touchpad &amp; Jiroskop Lazer İşaretçi</h3>
              <span class="sublabel">Backend: ${escapeHtml(waylandInput.backend)} · GNOME / KDE / Hyprland / Sway</span>
            </div>
          </div>
          <label class="switch-inline">
            <input type="checkbox" data-action="m10-gyro-toggle" ${waylandInput.gyroLaserActive ? 'checked' : ''} />
            <span class="switch-track"></span>
            <span>Jiroskop Lazer</span>
          </label>
        </div>

        <div class="gyro-layout">
          <div class="gyro-reticle ${waylandInput.gyroLaserActive ? 'active' : ''}">
            <div class="reticle-crosshair"></div>
            <div
              class="laser-dot"
              data-live="gyro-dot"
              style="transform: translate(${dotX}px, ${dotY}px)"
            ></div>
            <span class="reticle-caption mono" data-live="gyro-coords">
              Y:${waylandInput.yawDeg}° P:${waylandInput.pitchDeg}° R:${waylandInput.rollDeg}°
            </span>
          </div>

          <div class="gyro-controls">
            <div class="slider-row">
              <label>İmleç Hassasiyeti: <strong class="mono">${waylandInput.pointerSensitivity.toFixed(2)}×</strong></label>
              <input type="range" min="0.5" max="2.5" step="0.05" value="${waylandInput.pointerSensitivity}" data-action="m10-sens" />
            </div>
            <div class="slider-row">
              <label>2-Parmak Kaydırma Hızı: <strong class="mono">${waylandInput.scrollSpeed.toFixed(2)}×</strong></label>
              <input type="range" min="0.5" max="2.5" step="0.05" value="${waylandInput.scrollSpeed}" data-action="m10-scroll" />
            </div>
            <label class="switch-inline mt-10">
              <input type="checkbox" data-action="m10-natural" ${waylandInput.naturalScroll ? 'checked' : ''} />
              <span class="switch-track"></span>
              <span>Doğal Kaydırma (Natural Scroll)</span>
            </label>
            <div class="badge-row mt-10">
              <span class="chip">1P: İmleç</span>
              <span class="chip">2P: Kaydır / Sağ Tık</span>
              <span class="chip">3P: Çalışma Alanı</span>
              <span class="chip">Pinch: Yakınlaştır</span>
            </div>
          </div>
        </div>
      </article>
    </div>

    <!-- M11: Macro Deck Grid Editor + Live Fedora System Monitor -->
    <article class="card mt-16">
      <div class="card-head">
        <div class="card-title-group">
          <span class="module-tag">M11</span>
          <div>
            <h3>Dokunmatik Makro Deck Düzenleyici &amp; Canlı Sistem Monitörü</h3>
            <span class="sublabel">S24 FE dokunmatik makro tuşları + 2sn sysinfo telemetri</span>
          </div>
        </div>
        <span class="pill pill-accent mono" data-live="uptime">Uptime: ${formatUptime(systemStats.uptime_secs)}</span>
      </div>

      <!-- System Gauges -->
      <div class="gauge-strip">
        <div class="gauge-card">
          <div class="gauge-top">
            <span>CPU Kullanımı</span>
            <strong class="mono" data-live="cpu">${systemStats.cpu_percent.toFixed(1)}%</strong>
          </div>
          <div class="progress-track">
            <div class="progress-fill accent" data-live="cpu-bar" style="width:${Math.min(100, systemStats.cpu_percent)}%"></div>
          </div>
        </div>
        <div class="gauge-card">
          <div class="gauge-top">
            <span>RAM Belleği</span>
            <strong class="mono">${(systemStats.ram_used_mb / 1024).toFixed(1)} / ${(systemStats.ram_total_mb / 1024).toFixed(0)} GB (${ramPct}%)</strong>
          </div>
          <div class="progress-track">
            <div class="progress-fill success" style="width:${ramPct}%"></div>
          </div>
        </div>
        <div class="gauge-card">
          <div class="gauge-top">
            <span>NVMe Disk</span>
            <strong class="mono">${systemStats.disk_used_gb.toFixed(0)} / ${systemStats.disk_total_gb.toFixed(0)} GB (${diskPct}%)</strong>
          </div>
          <div class="progress-track">
            <div class="progress-fill accent" style="width:${diskPct}%"></div>
          </div>
        </div>
        <div class="gauge-card">
          <div class="gauge-top">
            <span>CPU Sıcaklığı</span>
            <strong class="mono ${(systemStats.cpu_temp_c ?? 0) > 80 ? 'text-danger' : ''}">${systemStats.cpu_temp_c !== null ? `${systemStats.cpu_temp_c.toFixed(1)} °C` : 'N/A'}</strong>
          </div>
          <div class="progress-track">
            <div class="progress-fill ${(systemStats.cpu_temp_c ?? 0) > 80 ? 'danger' : 'warning'}" style="width:${Math.min(100, systemStats.cpu_temp_c ?? 0)}%"></div>
          </div>
        </div>
      </div>

      <!-- Macro Grid -->
      <div class="macro-grid mt-16">
        ${macros
          .map(
            (mac) => `
          <div class="macro-tile" style="--tile-color:${escapeHtml(mac.color)}">
            <button class="macro-trigger" data-action="m11-trigger" data-id="${mac.id}" title="${escapeHtml(mac.command)}">
              <span class="macro-icon">${icon((mac.icon as IconName) || 'zap', 20)}</span>
              <strong>${escapeHtml(mac.label)}</strong>
              <span class="macro-cmd mono truncate">${escapeHtml(mac.command)}</span>
            </button>
            <div class="macro-tile-actions">
              <button class="btn btn-xs btn-ghost" data-action="m11-edit" data-id="${mac.id}">Düzenle</button>
              <button class="btn btn-xs btn-ghost" data-action="m11-delete" data-id="${mac.id}" title="Sil">${icon('trash', 12)}</button>
            </div>
          </div>
        `,
          )
          .join('')}
      </div>

      <!-- Macro Editor Form -->
      <form class="macro-editor mt-12" data-form="m11-save">
        <input type="hidden" name="id" value="${editingMacro ? escapeHtml(editingMacro.id) : ''}" />
        <input type="text" name="label" placeholder="Makro adı (Örn: Derle &amp; Başlat)" value="${editingMacro ? escapeHtml(editingMacro.label) : ''}" required />
        <input type="text" name="command" placeholder="Kabuk komutu veya kısayol (Örn: cargo run)" value="${editingMacro ? escapeHtml(editingMacro.command) : ''}" required />
        <input type="color" name="color" value="${editingMacro ? escapeHtml(editingMacro.color) : '#3c6eb4'}" title="Kart Rengi" />
        <button type="submit" class="btn btn-sm btn-primary">
          ${icon(editingMacro ? 'check' : 'plus', 14)} ${editingMacro ? 'Güncelle' : 'Makro Ekle'}
        </button>
        ${editingMacro ? `<button type="button" class="btn btn-sm btn-ghost" data-action="m11-cancel-edit">İptal</button>` : ''}
      </form>
    </article>
  `;
}
