import { AppState } from '../state/store';
import { escapeHtml } from '../ui/format';
import { icon } from '../ui/icons';

export function renderSmartView(state: AppState): string {
  const { dndEnabled, notifSearch, notifications, otpFeed, bleProximity, automationRules, automationLogs } = state;

  const query = notifSearch.trim().toLowerCase();
  const filteredNotifs = notifications.filter(
    (n) =>
      !query ||
      n.appName.toLowerCase().includes(query) ||
      n.title.toLowerCase().includes(query) ||
      n.body.toLowerCase().includes(query),
  );

  // Convert RSSI [-100..-35] to 0..100% bar
  const rssiPercent = Math.max(0, Math.min(100, Math.round(((bleProximity.smoothedRssi + 100) / 65) * 100)));
  const zoneLabelMap: Record<typeof bleProximity.distanceZone, { label: string; cls: string }> = {
    immediate: { label: 'Çok Yakın (Masa)', cls: 'pill-success' },
    near: { label: 'Yakın (Oda)', cls: 'pill-accent' },
    far: { label: 'Uzak (Kilit Bölgesi)', cls: 'pill-warning' },
    lost: { label: 'Sinyal Kayıp', cls: 'pill-danger' },
  };
  const zoneInfo = zoneLabelMap[bleProximity.distanceZone];

  return `
    <div class="section-header">
      <div>
        <h2>Akıllı Bildirim &amp; Güvenlik</h2>
        <p class="muted">Çift yönlü DND &amp; görselli bildirim arşivi (M12), operatörsüz 2FA/OTP yakalayıcı (M13), BLE yakınlık &amp; biyometrik kilit (M14) ve olay-eylem otomasyon motoru (M19).</p>
      </div>
      <div class="header-actions">
        <button class="btn ${dndEnabled ? 'btn-warning' : 'btn-secondary'}" data-action="m12-dnd">
          ${icon('bell', 16)} ${dndEnabled ? 'DND Aktif (Senkron)' : 'Çift Yönlü DND Aç'}
        </button>
      </div>
    </div>

    <div class="grid-2">
      <!-- M12: Bidirectional DND & Rich Notification Archive -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M12</span>
            <div>
              <h3>Çift Yönlü DND &amp; Bildirim Arşivi</h3>
              <span class="sublabel">GNOME gsettings + KDE D-Bus · Son 200 bildirim + hızlı yanıt</span>
            </div>
          </div>
          <span class="pill ${dndEnabled ? 'pill-warning' : 'pill-success'}">
            ${dndEnabled ? 'Rahatsız Etme Açık' : 'Bildirimler Açık'}
          </span>
        </div>

        <div class="search-bar">
          <input
            type="search"
            placeholder="Uygulama, başlık veya içerikte ara..."
            value="${escapeHtml(notifSearch)}"
            data-action="m12-search"
          />
        </div>

        <div class="stack-list mt-12">
          ${
            filteredNotifs.length === 0
              ? `<div class="empty-state">Eşleşen bildirim bulunamadı.</div>`
              : filteredNotifs
                  .map(
                    (n) => `
              <div class="list-item notif-item">
                <div class="item-top">
                  <div class="notif-app">
                    <span class="app-dot" style="background:${escapeHtml(n.accentColor)}"></span>
                    <strong>${escapeHtml(n.appName)}</strong>
                    <span class="muted small">· ${escapeHtml(n.timestampLabel)}</span>
                  </div>
                  <button class="btn btn-xs btn-ghost" data-action="m12-dismiss" data-id="${n.id}" title="Kapat">${icon('close', 13)}</button>
                </div>
                <div class="notif-content">
                  <div>
                    <div class="notif-title">${escapeHtml(n.title)}</div>
                    <p class="notif-body">${escapeHtml(n.body)}</p>
                    ${n.repliedText ? `<div class="chip chip-ok mt-6">Yanıtlandı: "${escapeHtml(n.repliedText)}"</div>` : ''}
                  </div>
                  ${
                    n.thumbnailDataUrl
                      ? `<img class="notif-thumb" src="${n.thumbnailDataUrl}" alt="Bildirim önizleme" />`
                      : ''
                  }
                </div>
                <form class="inline-form compact mt-8" data-form="m12-reply" data-id="${n.id}">
                  <input type="text" name="reply" placeholder="S24 FE üzerinden hızlı yanıt yaz..." />
                  <button type="submit" class="btn btn-xs btn-secondary">Yanıtla</button>
                </form>
              </div>
            `,
                  )
                  .join('')
          }
        </div>
      </article>

      <!-- Right column: M13 OTP + M14 BLE Proximity -->
      <div class="col-stack">
        <!-- M13: Live 2FA/OTP Capture -->
        <article class="card">
          <div class="card-head">
            <div class="card-title-group">
              <span class="module-tag">M13</span>
              <div>
                <h3>Canlı 2FA / OTP Yakalayıcı</h3>
                <span class="sublabel">Operatör bağımsız · 60 sn sonra panodan otomatik imha</span>
              </div>
            </div>
            <button class="btn btn-xs btn-secondary" data-action="m13-simulate">
              ${icon('key', 13)} Test OTP
            </button>
          </div>

          <div class="stack-list">
            ${
              otpFeed.length === 0
                ? `<div class="empty-state">Aktif 2FA/OTP kodu yok. S24 FE'ye doğrulama kodu geldiğinde otomatik yakalanır ve 60 sn sonra imha edilir.</div>`
                : otpFeed
                    .map((otp) => {
                      const pct = Math.max(0, Math.round((otp.ttlRemaining / Math.max(1, otp.ttlTotal)) * 100));
                      return `
                  <div class="list-item otp-card" data-live-otp="${otp.id}">
                    <div class="item-top">
                      <div>
                        <span class="otp-code mono">${escapeHtml(otp.code)}</span>
                        <div class="meta-line">
                          <strong>${escapeHtml(otp.issuer)}</strong>
                          <span>·</span>
                          <span>${otp.copiedToClipboard ? 'Panoya kopyalandı (wl-copy)' : 'Bekliyor'}</span>
                        </div>
                      </div>
                      <div class="btn-row">
                        <span class="chip ${otp.ttlRemaining <= 15 ? 'chip-danger' : 'chip-accent'} mono" data-live-otp-sec="${otp.id}">${otp.ttlRemaining}s</span>
                        <button class="btn btn-xs btn-primary" data-action="copy-text" data-copy="${escapeHtml(otp.code)}">
                          ${icon('copy', 13)} Kopyala
                        </button>
                      </div>
                    </div>
                    <div class="progress-track">
                      <div class="progress-fill ${otp.ttlRemaining <= 15 ? 'danger' : 'accent'}" data-live-otp-bar="${otp.id}" style="width:${pct}%"></div>
                    </div>
                  </div>
                `;
                    })
                    .join('')
            }
          </div>
        </article>

        <!-- M14: BLE Proximity Lock/Unlock -->
        <article class="card">
          <div class="card-head">
            <div class="card-title-group">
              <span class="module-tag">M14</span>
              <div>
                <h3>BLE Yakınlık &amp; Biyometrik Kilit</h3>
                <span class="sublabel">Histerezis RSSI · loginctl + S24 FE parmak izi onayı</span>
              </div>
            </div>
            <span class="pill ${zoneInfo.cls}" data-live="ble-zone">${zoneInfo.label}</span>
          </div>

          <div class="rssi-meter">
            <div class="rssi-top">
              <span>Anlık / Yumuşatılmış RSSI</span>
              <strong class="mono" data-live="ble-rssi">${bleProximity.rssiDbm} dBm (EMA: ${bleProximity.smoothedRssi.toFixed(1)} dBm)</strong>
            </div>
            <div class="progress-track lg">
              <div class="progress-fill ${bleProximity.distanceZone === 'far' || bleProximity.distanceZone === 'lost' ? 'danger' : 'accent'}" data-live="ble-bar" style="width:${rssiPercent}%"></div>
            </div>
          </div>

          <div class="grid-2 compact mt-12">
            <div class="slider-row">
              <label>Otomatik Kilitleme Eşiği: <strong class="mono">${bleProximity.lockThresholdDbm} dBm</strong></label>
              <input type="range" min="-95" max="-65" step="1" value="${bleProximity.lockThresholdDbm}" data-action="m14-lock-thr" />
            </div>
            <div class="slider-row">
              <label>Kilit Açma Eşiği: <strong class="mono">${bleProximity.unlockThresholdDbm} dBm</strong></label>
              <input type="range" min="-80" max="-45" step="1" value="${bleProximity.unlockThresholdDbm}" data-action="m14-unlock-thr" />
            </div>
          </div>

          <div class="card-footer">
            <label class="switch-inline">
              <input type="checkbox" data-action="m14-bio-toggle" ${bleProximity.biometricRequired ? 'checked' : ''} />
              <span class="switch-track"></span>
              <span>Biyometrik Parmak İzi Zorunlu</span>
            </label>
            <button class="btn btn-sm ${bleProximity.sessionLocked ? 'btn-primary' : 'btn-secondary'}" data-action="m14-lock-test">
              ${icon(bleProximity.sessionLocked ? 'unlock' : 'lock', 14)}
              ${bleProximity.sessionLocked ? 'Biyometrik Aç' : 'Kilidi Test Et'}
            </button>
          </div>
        </article>
      </div>
    </div>

    <!-- M19: Local Event-Action Automation Engine -->
    <article class="card mt-16">
      <div class="card-head">
        <div class="card-title-group">
          <span class="module-tag">M19</span>
          <div>
            <h3>Yerel Olay-Eylem Otomasyon Motoru</h3>
            <span class="sublabel">Bulutsuz yerel tetikleyiciler · Çağrıda Audio Ducking, Tam Ekran DND, Pil Uyarıları</span>
          </div>
        </div>
        <button class="btn btn-sm btn-secondary" data-action="m19-test-duck">
          ${icon('zap', 14)} Çağrı Ducking Test Et
        </button>
      </div>

      <div class="grid-2">
        <div class="stack-list">
          ${automationRules
            .map(
              (rule) => `
            <div class="list-item rule-item">
              <div class="item-top">
                <div>
                  <strong>${escapeHtml(rule.name)}</strong>
                  <div class="meta-line mono">IF ${escapeHtml(rule.trigger)} → DO ${escapeHtml(rule.action)}</div>
                </div>
                <div class="btn-row">
                  <label class="switch-inline compact">
                    <input type="checkbox" data-action="m19-toggle" data-id="${rule.id}" ${rule.enabled ? 'checked' : ''} />
                    <span class="switch-track"></span>
                  </label>
                  <button class="btn btn-xs btn-ghost" data-action="m19-delete" data-id="${rule.id}" title="Kuralı Sil">${icon('trash', 13)}</button>
                </div>
              </div>
            </div>
          `,
            )
            .join('')}

          <form class="automation-form mt-10" data-form="m19-add">
            <input type="text" name="name" placeholder="Yeni otomasyon kuralı adı..." required />
            <div class="grid-2 compact">
              <select name="trigger">
                <option value="phone_incoming_call">Tetik: Gelen Çağrı</option>
                <option value="desktop_fullscreen_changed">Tetik: Tam Ekran Uygulama</option>
                <option value="phone_battery_threshold">Tetik: S24 FE Pil Eşiği</option>
                <option value="device_connected">Tetik: Cihaz Bağlandı</option>
              </select>
              <select name="action">
                <option value="pipewire_duck_and_pause">Eylem: PipeWire Ses Kıs (%15)</option>
                <option value="set_phone_dnd">Eylem: S24 FE DND Aç</option>
                <option value="desktop_notify">Eylem: Masaüstü Bildirimi</option>
                <option value="run_shell_command">Eylem: Özel Komut Çalıştır</option>
              </select>
            </div>
            <button type="submit" class="btn btn-sm btn-primary">${icon('plus', 14)} Kural Ekle</button>
          </form>
        </div>

        <div class="subcard">
          <h4 class="subcard-title">Son Tetiklenen Olaylar</h4>
          <div class="stack-list mt-8">
            ${automationLogs
              .map(
                (log) => `
              <div class="log-item">
                <div class="item-top">
                  <strong>${escapeHtml(log.ruleName)}</strong>
                  <span class="mono small muted">${escapeHtml(log.timestampLabel)}</span>
                </div>
                <div class="muted small">${escapeHtml(log.actionSummary)}</div>
                <span class="chip mt-4 mono">${escapeHtml(log.trigger)}</span>
              </div>
            `,
              )
              .join('')}
          </div>
        </div>
      </div>
    </article>
  `;
}
