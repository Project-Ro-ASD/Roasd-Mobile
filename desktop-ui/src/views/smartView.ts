import { AppState } from '../state/store';
import { escapeHtml } from '../ui/format';
import { icon } from '../ui/icons';

function distanceLabel(zone: AppState['bleProximity']['distanceZone']): string {
  switch (zone) {
    case 'immediate':
    case 'near':
      return 'Telefon yakında';
    case 'far':
      return 'Telefon uzaklaştı';
    case 'lost':
      return 'Sinyal yok';
  }
}

export function renderSmartView(state: AppState): string {
  const selectedTunnel = state.tunnels.find((t) => t.id === state.selectedTunnelId) ?? null;

  return `
    <article class="card">
      <div class="card-head">
        <div>
          <h2>${icon('bell', 18)} Rahatsız Etme ve Bildirimler</h2>
          <p class="card-subtitle">Telefon ve bilgisayar sessiz modu birlikte çalışır</p>
        </div>
        <label>
          <input
            type="checkbox"
            role="switch"
            data-action="dnd-toggle"
            ${state.dndEnabled ? 'checked' : ''}
          />
          <span>Rahatsız Etme</span>
        </label>
      </div>

      ${
        state.notifications.length === 0
          ? `<p class="empty-note">Yeni telefon bildirimi yok.</p>`
          : `<div class="item-list">
              ${state.notifications
                .map(
                  (n) => `
                  <div class="item-row" style="align-items:flex-start">
                    <div class="item-main">
                      <span class="item-title">${escapeHtml(n.appName)} · ${escapeHtml(n.title)}</span>
                      <span class="item-sub">${escapeHtml(n.body)}</span>
                      ${
                        n.repliedText
                          ? `<span class="item-sub">Yanıtlandı: ${escapeHtml(n.repliedText)}</span>`
                          : `<form class="reply-form" data-form="notif-reply" data-id="${escapeHtml(n.id)}">
                               <input type="text" name="reply" placeholder="Hızlı yanıt yaz…" />
                               <button type="submit" class="small outline">Gönder</button>
                             </form>`
                      }
                    </div>
                    <button
                      class="small ghost"
                      data-action="notif-dismiss"
                      data-id="${escapeHtml(n.id)}"
                      aria-label="Kapat"
                    >
                      ${icon('close', 14)}
                    </button>
                  </div>
                `,
                )
                .join('')}
            </div>`
      }
    </article>

    <div class="two-col">
      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('key', 18)} Doğrulama Kodları (2FA)</h2>
            <p class="card-subtitle">Gelen kodlar otomatik kopyalanır ve ${state.otpDefaultTtlSecs} sn sonra silinir</p>
          </div>
          <button class="small outline" data-action="otp-wipe">
            Panoyu Temizle
          </button>
        </div>

        ${
          state.otpFeed.length === 0
            ? `<p class="empty-note">Aktif doğrulama kodu yok.</p>`
            : `<div class="item-list">
                ${state.otpFeed
                  .map((otp) => {
                    const pct = Math.max(0, Math.round((otp.ttlRemaining / Math.max(1, otp.ttlTotal)) * 100));
                    return `
                      <div class="item-row" data-live-otp="${escapeHtml(otp.id)}">
                        <div class="item-main">
                          <span class="otp-code">${escapeHtml(otp.code)}</span>
                          <span class="item-sub">
                            ${escapeHtml(otp.issuer)} · <span data-live-otp-sec="${escapeHtml(otp.id)}">${otp.ttlRemaining} sn</span>
                          </span>
                          <progress max="100" value="${pct}" data-live-otp-bar="${escapeHtml(otp.id)}" style="margin-top:0.3rem"></progress>
                        </div>
                        <button class="small outline" data-action="copy-text" data-copy="${escapeHtml(otp.code)}">
                          Kopyala
                        </button>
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
            <h2>${icon('lock', 18)} Yakınlık Kilidi</h2>
            <p class="card-subtitle">${escapeHtml(distanceLabel(state.bleProximity.distanceZone))}</p>
          </div>
          <span class="badge" data-variant="${state.bleProximity.enabled ? 'success' : 'secondary'}">
            ${state.bleProximity.enabled ? 'Açık' : 'Kapalı'}
          </span>
        </div>

        <div class="setting-row">
          <div class="setting-label">
            <strong>Uzaklaşınca Kilitle</strong>
            <small>Telefon uzaklaştığında bilgisayarı otomatik kilitler</small>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Uzaklaşınca Kilitle"
            data-action="ble-enabled"
            ${state.bleProximity.enabled ? 'checked' : ''}
          />
        </div>

        <div class="setting-row">
          <div class="setting-label">
            <strong>Parmak İzi ile Kilit Aç</strong>
            <small>Telefon onayıyla hızlı oturum açma</small>
          </div>
          <input
            type="checkbox"
            role="switch"
            aria-label="Parmak İzi ile Kilit Aç"
            data-action="ble-bio"
            ${state.bleProximity.biometricRequired ? 'checked' : ''}
          />
        </div>

        <div class="setting-row" style="padding-bottom:0">
          <div class="setting-label">
            <strong>Anında Kilitle</strong>
            <small>Bilgisayar oturumunu hemen kilitler</small>
          </div>
          <button class="small outline" data-action="ble-lock-now">
            ${icon('lock', 13)} Şimdi Kilitle
          </button>
        </div>
      </article>
    </div>

    <div class="two-col">
      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('globe', 18)} Yerel Site Önizleme</h2>
            <p class="card-subtitle">Bilgisayardaki yerel siteleri telefonunuzdan açın</p>
          </div>
        </div>

        <div class="chip-row">
          <button type="button" class="small outline" data-action="tunnel-quick" data-port="3000">:3000</button>
          <button type="button" class="small outline" data-action="tunnel-quick" data-port="5173">:5173</button>
          <button type="button" class="small outline" data-action="tunnel-quick" data-port="8080">:8080</button>
        </div>

        <form class="inline-form" data-form="tunnel-open">
          <input type="number" name="port" min="1" max="65535" placeholder="Port numarası" required />
          <button type="submit">Aç</button>
        </form>

        ${
          state.tunnels.length === 0
            ? `<p class="empty-note">Açık önizleme bağlantısı yok.</p>`
            : `<div class="item-list">
                ${state.tunnels
                  .map(
                    (tun) => `
                    <div class="item-row">
                      <div class="item-main">
                        <span class="item-title">${escapeHtml(tun.label)}</span>
                        <span class="item-sub">Port ${tun.localPort}</span>
                      </div>
                      <div class="item-actions">
                        <button class="small outline" data-action="tunnel-select" data-id="${escapeHtml(tun.id)}">
                          ${icon('qr', 13)}
                        </button>
                        <button class="small outline" data-action="copy-text" data-copy="${escapeHtml(tun.previewUrl)}">
                          ${icon('copy', 13)}
                        </button>
                        <button class="small ghost" data-action="tunnel-close" data-id="${escapeHtml(tun.id)}" aria-label="Kapat">
                          ${icon('close', 14)}
                        </button>
                      </div>
                    </div>
                  `,
                  )
                  .join('')}
              </div>`
        }

        ${
          selectedTunnel
            ? `<div class="qr-inline-box">
                <div class="qr-inline-slot" id="tunnel-qr-slot" data-qr-url="${escapeHtml(selectedTunnel.previewUrl)}"></div>
                <div class="item-main">
                  <span class="item-title">${escapeHtml(selectedTunnel.label)}</span>
                  <span class="item-sub">Telefonunuzla okutarak tarayıcıda açın</span>
                </div>
              </div>`
            : ''
        }
      </article>

      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('bookmark', 18)} Okuma Listesi</h2>
            <p class="card-subtitle">Bağlantıları diğer cihazınızda kaldığınız yerden açın</p>
          </div>
        </div>

        <form class="inline-form" data-form="handoff-add">
          <input type="url" name="url" placeholder="https://…" required />
          <button type="submit">Ekle</button>
        </form>

        ${
          state.handoffItems.length === 0
            ? `<p class="empty-note">Okuma listesi boş.</p>`
            : `<div class="item-list">
                ${state.handoffItems
                  .map(
                    (item) => `
                    <div class="item-row">
                      <div class="item-main">
                        <span class="item-title">${escapeHtml(item.title)}</span>
                        <span class="item-sub">${escapeHtml(item.sourceDevice)} · ${escapeHtml(item.addedAtLabel)}</span>
                      </div>
                      <div class="item-actions">
                        <button class="small outline" data-action="handoff-open" data-id="${escapeHtml(item.id)}">Aç</button>
                        <button class="small ghost" data-action="handoff-remove" data-id="${escapeHtml(item.id)}" aria-label="Sil">
                          ${icon('close', 14)}
                        </button>
                      </div>
                    </div>
                  `,
                  )
                  .join('')}
              </div>`
        }
      </article>
    </div>

    <div class="two-col">
      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('scan', 18)} Belge ve QR Tarayıcı</h2>
            <p class="card-subtitle">Telefonla taranan metin ve kodlar</p>
          </div>
          <label>
            <input
              type="checkbox"
              role="switch"
              data-action="ocr-autotype"
              ${state.ocrAutoType ? 'checked' : ''}
            />
            <span>Otomatik yaz</span>
          </label>
        </div>

        ${
          state.ocrInbox.length === 0
            ? `<p class="empty-note">Henüz taranan belge veya kod yok.</p>`
            : `<div class="item-list">
                ${state.ocrInbox
                  .map(
                    (item) => `
                    <div class="item-row">
                      <div class="item-main">
                        <span class="item-title">${escapeHtml(item.content)}</span>
                        <span class="item-sub">${escapeHtml(item.timestampLabel)}</span>
                      </div>
                      <div class="item-actions">
                        <button class="small outline" data-action="ocr-inject" data-id="${escapeHtml(item.id)}">Yaz</button>
                        <button class="small outline" data-action="copy-text" data-copy="${escapeHtml(item.content)}">
                          ${icon('copy', 13)}
                        </button>
                      </div>
                    </div>
                  `,
                  )
                  .join('')}
              </div>`
        }
      </article>

      <article class="card">
        <div class="card-head">
          <div>
            <h2>${icon('zap', 18)} Otomasyon Kuralları</h2>
            <p class="card-subtitle">Otomatik çalışan günlük kolaylıklar</p>
          </div>
        </div>

        <div class="item-list">
          ${state.automationRules
            .map(
              (rule) => `
              <div class="setting-row">
                <div class="setting-label">
                  <strong>${escapeHtml(rule.name)}</strong>
                </div>
                <div class="item-actions">
                  <input
                    type="checkbox"
                    role="switch"
                    aria-label="${escapeHtml(rule.name)}"
                    data-action="rule-toggle"
                    data-id="${escapeHtml(rule.id)}"
                    ${rule.enabled ? 'checked' : ''}
                  />
                  <button
                    class="small ghost"
                    data-action="rule-delete"
                    data-id="${escapeHtml(rule.id)}"
                    aria-label="Kuralı Sil"
                  >
                    ${icon('trash', 14)}
                  </button>
                </div>
              </div>
            `,
            )
            .join('')}
        </div>

        <details class="subtle-disclosure">
          <summary>Kural Ekle</summary>
          <form data-form="rule-add">
            <input type="text" name="name" placeholder="Kural açıklaması" required />
            <select name="trigger" aria-label="Tetikleyici">
              <option value="incoming_call">Telefon çaldığında</option>
              <option value="fullscreen_entered">Tam ekran açıldığında</option>
              <option value="wifi_home_connected">Ev Wi-Fi ağına bağlandığında</option>
              <option value="battery_below_20">Pil %20 altına düştüğünde</option>
              <option value="battery_charge_limit_reached">Pil %80 olduğunda</option>
            </select>
            <select name="action" aria-label="Eylem">
              <option value="duck_audio_and_pause_media">Bilgisayar sesini kıs</option>
              <option value="set_phone_dnd">Telefonu sessize al</option>
              <option value="desktop_notify">Bilgisayarda bildirim göster</option>
            </select>
            <button type="submit" class="small">Ekle</button>
          </form>
        </details>
      </article>
    </div>
  `;
}
