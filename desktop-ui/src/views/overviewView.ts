import { AppState } from '../state/store';
import { ROASD_PORTS, TransportKind } from '../types/protocol';
import { escapeHtml, transportLabel } from '../ui/format';
import { icon } from '../ui/icons';

const PORT_SPEC = [
  { port: ROASD_PORTS.DISCOVERY_UDP, proto: 'UDP', desc: 'Keşif (mDNS/Broadcast)' },
  { port: ROASD_PORTS.CONTROL_TLS_TCP, proto: 'TCP', desc: 'TLS 1.3 Ana Kontrol' },
  { port: ROASD_PORTS.DESKTOP_UI_HTTP, proto: 'TCP', desc: 'Yerel UI & REST/WS' },
  { port: ROASD_PORTS.WEBDAV_FS_HTTP, proto: 'TCP', desc: 'WebDAV / Tünel' },
  { port: ROASD_PORTS.SCREEN_STREAM_TCP, proto: 'TCP', desc: 'Ekran Yansıtma' },
  { port: ROASD_PORTS.WEBCAM_STREAM_UDP, proto: 'UDP', desc: 'Sanal Webcam' },
  { port: ROASD_PORTS.AUDIO_BRIDGE_UDP, proto: 'UDP', desc: 'Opus Ses Köprüsü' },
];

export function renderOverviewView(state: AppState): string {
  const { diagnostics, activeTransport, transportHistory, phoneBattery, hostBattery } = state;

  const maxRtt = Math.max(5, ...transportHistory);
  const sparkBars = transportHistory
    .map((val) => {
      const pct = Math.max(12, Math.round((val / maxRtt) * 100));
      return `<span class="spark-bar" style="height:${pct}%" title="${val.toFixed(1)} ms"></span>`;
    })
    .join('');

  const transportOptions: { id: TransportKind; label: string; sub: string; iconName: 'wifi' | 'usb' | 'bluetooth' }[] = [
    { id: 'wifi_lan', label: 'Wi-Fi LAN', sub: 'UDP 47890 · TCP 47891', iconName: 'wifi' },
    { id: 'usb_adb', label: 'USB-C ADB', sub: 'adb reverse tcp:47891', iconName: 'usb' },
    { id: 'bluetooth_rfcomm', label: 'Bluetooth', sub: 'RFCOMM / BLE Yedek', iconName: 'bluetooth' },
  ];

  const phoneTempWarn = phoneBattery.temperature_c >= 42;
  const hostLowWarn = hostBattery.percent <= 15 && !hostBattery.charging;
  const phoneGuardReached =
    state.chargeGuardEnabled && phoneBattery.charging && phoneBattery.percent >= state.chargeGuardLimit;

  return `
    <div class="section-header">
      <div>
        <h2>Genel Bakış &amp; Bağlantı</h2>
        <p class="muted">Çoklu taşıyıcı yedekleme (M01), firewalld &amp; TLS 1.3 güvenlik teşhisi (M20) ve çift yönlü pil/termal koruma (M15).</p>
      </div>
      <div class="header-actions">
        <button class="btn btn-secondary" data-action="m01-scan">${icon('refresh', 16)} Ağı Tara</button>
        <button class="btn btn-primary" data-action="open-qr">${icon('qr', 16)} QR Eşleştirme</button>
      </div>
    </div>

    <div class="grid-2">
      <!-- M01: Multi-Transport -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M01</span>
            <div>
              <h3>Çoklu Taşıyıcı &amp; Failover</h3>
              <span class="sublabel">Wi-Fi LAN → USB-ADB → Bluetooth RFCOMM/BLE</span>
            </div>
          </div>
          <span class="pill pill-accent">
            ${icon(activeTransport === 'usb_adb' ? 'usb' : activeTransport === 'wifi_lan' ? 'wifi' : 'bluetooth', 14)}
            ${escapeHtml(transportLabel(activeTransport))}
          </span>
        </div>

        <div class="transport-switch-grid">
          ${transportOptions
            .map((opt) => {
              const isActive =
                activeTransport === opt.id ||
                (opt.id === 'bluetooth_rfcomm' && activeTransport === 'bluetooth_ble');
              return `
                <button
                  class="transport-tile ${isActive ? 'active' : ''}"
                  data-action="m01-switch"
                  data-transport="${opt.id}"
                >
                  <span class="tile-icon">${icon(opt.iconName, 18)}</span>
                  <span class="tile-label">${opt.label}</span>
                  <span class="tile-sub">${opt.sub}</span>
                </button>
              `;
            })
            .join('')}
        </div>

        <div class="telemetry-strip">
          <div class="metric-box">
            <span class="metric-label">Gecikme (RTT)</span>
            <strong class="metric-value mono" data-live="rtt">${diagnostics.rtt_ms.toFixed(1)} ms</strong>
          </div>
          <div class="metric-box">
            <span class="metric-label">Titreşim (Jitter)</span>
            <strong class="metric-value mono">${diagnostics.jitter_ms.toFixed(1)} ms</strong>
          </div>
          <div class="metric-box">
            <span class="metric-label">Bant Genişliği</span>
            <strong class="metric-value mono">${diagnostics.bandwidth_mbps.toFixed(1)} Mbps</strong>
          </div>
          <div class="metric-box spark-box">
            <span class="metric-label">RTT Trend</span>
            <div class="sparkline" data-live="sparkline">${sparkBars}</div>
          </div>
        </div>

        <div class="card-footer">
          <div class="peer-inline">
            ${icon('phone', 15)}
            <span><strong>${escapeHtml(state.connectedPeer.name)}</strong> · ${escapeHtml(state.connectedPeer.model)} (${escapeHtml(state.connectedPeer.os)})</span>
          </div>
          <button class="btn btn-sm btn-ghost" data-action="m01-adb-reverse">
            ${icon('usb', 14)} ADB Reverse Başlat
          </button>
        </div>
      </article>

      <!-- M20: Security & firewalld Diagnostics -->
      <article class="card">
        <div class="card-head">
          <div class="card-title-group">
            <span class="module-tag">M20</span>
            <div>
              <h3>firewalld Teşhis &amp; Ed25519 Güvenlik</h3>
              <span class="sublabel">TLS 1.3 karşılıklı doğrulama · Sabit port matrisi</span>
            </div>
          </div>
          <span class="pill ${diagnostics.firewalld_ok ? 'pill-success' : 'pill-danger'}">
            ${icon('shield', 14)}
            ${diagnostics.firewalld_ok ? 'firewalld Hazır' : 'Eksik Port Var'}
          </span>
        </div>

        <div class="port-matrix">
          ${PORT_SPEC.map((item) => {
            const open = diagnostics.open_ports.includes(item.port);
            return `
              <div class="port-chip ${open ? 'open' : 'closed'}" title="${item.desc}">
                <span class="dot ${open ? 'dot-ok' : 'dot-err'}"></span>
                <span class="mono">${item.port}</span>
                <span class="port-proto">${item.proto}</span>
              </div>
            `;
          }).join('')}
        </div>

        <div class="fingerprint-bar">
          <div>
            <span class="metric-label">Yerel Ed25519 Parmak İzi</span>
            <div class="mono small">${escapeHtml(state.localDevice.fingerprint)}</div>
          </div>
          <div>
            <span class="metric-label">Eşleştirilen S24 FE</span>
            <div class="mono small">${escapeHtml(state.connectedPeer.fingerprint)}</div>
          </div>
        </div>

        <div class="repair-box">
          <div class="repair-head">
            <span>Tek Tıkla Fedora firewalld Onarım Komutu</span>
            <button class="btn btn-xs btn-secondary" data-action="copy-text" data-copy="${escapeHtml(state.firewallRepairCmd)}">
              ${icon('copy', 13)} Kopyala
            </button>
          </div>
          <code class="mono code-line">${escapeHtml(state.firewallRepairCmd)}</code>
        </div>

        <div class="card-footer">
          <button class="btn btn-sm btn-ghost" data-action="m20-toggle-sim">
            Sorun Simüle Et / Düzelt
          </button>
          <div class="btn-row">
            <button class="btn btn-sm btn-secondary" data-action="m20-diagnose">${icon('refresh', 14)} Teşhis Çalıştır</button>
            <button class="btn btn-sm btn-primary" data-action="open-qr">${icon('qr', 14)} QR Göster</button>
          </div>
        </div>
      </article>
    </div>

    <!-- M15: Dual Battery, Thermal & 80% Charge Guard -->
    <article class="card mt-16">
      <div class="card-head">
        <div class="card-title-group">
          <span class="module-tag">M15</span>
          <div>
            <h3>Çift Yönlü Pil, Termal &amp; %80 Şarj Koruma</h3>
            <span class="sublabel">Galaxy S24 FE ve Fedora Host canlı voltaj, akım (mA) ve sıcaklık telemetrisi</span>
          </div>
        </div>
        <label class="switch-inline">
          <input type="checkbox" data-action="m15-guard-toggle" ${state.chargeGuardEnabled ? 'checked' : ''} />
          <span class="switch-track"></span>
          <span>%${state.chargeGuardLimit} Şarj Koruma Uyarısı</span>
        </label>
      </div>

      <div class="grid-2">
        <!-- Phone Battery Card -->
        <div class="subcard battery-card">
          <div class="battery-head">
            <div class="battery-device">
              ${icon('phone', 20)}
              <div>
                <strong>${escapeHtml(state.connectedPeer.name)}</strong>
                <span class="sublabel">${phoneBattery.charging ? 'Hızlı Şarj Oluyor' : 'Pil Kullanımında'}</span>
              </div>
            </div>
            <div class="battery-pct mono">${phoneBattery.percent}%</div>
          </div>
          <div class="progress-track lg">
            <div class="progress-fill ${phoneBattery.percent <= 20 ? 'danger' : phoneGuardReached ? 'warning' : 'accent'}" style="width:${phoneBattery.percent}%"></div>
            ${state.chargeGuardEnabled ? `<div class="guard-marker" style="left:${state.chargeGuardLimit}%" title="%${state.chargeGuardLimit} Koruma Eşiği"></div>` : ''}
          </div>
          <div class="battery-metrics">
            <div><span>Sıcaklık</span><strong class="mono ${phoneTempWarn ? 'text-danger' : ''}">${phoneBattery.temperature_c.toFixed(1)} °C</strong></div>
            <div><span>Akım</span><strong class="mono">${phoneBattery.current_ma > 0 ? '+' : ''}${phoneBattery.current_ma} mA</strong></div>
            <div><span>Voltaj</span><strong class="mono">${(phoneBattery.voltage_mv / 1000).toFixed(2)} V</strong></div>
            <div><span>Limit</span><strong class="mono">${state.chargeGuardEnabled ? `%${state.chargeGuardLimit}` : 'Kapalı'}</strong></div>
          </div>
          <div class="slider-row mt-10">
            <label for="charge-limit-slider">S24 FE Şarj Koruma Eşiği: <strong class="mono">%${state.chargeGuardLimit}</strong></label>
            <input
              id="charge-limit-slider"
              type="range"
              min="70"
              max="95"
              step="5"
              value="${state.chargeGuardLimit}"
              data-action="m15-guard-limit"
              ${state.chargeGuardEnabled ? '' : 'disabled'}
            />
          </div>
        </div>

        <!-- Host Battery Card -->
        <div class="subcard battery-card">
          <div class="battery-head">
            <div class="battery-device">
              ${icon('laptop', 20)}
              <div>
                <strong>${escapeHtml(state.localDevice.name)}</strong>
                <span class="sublabel">${hostBattery.charging ? 'AC Güçte Şarj Oluyor' : 'Pil / Masaüstü Güç İzleme'}</span>
              </div>
            </div>
            <div class="battery-pct mono">${hostBattery.percent}%</div>
          </div>
          <div class="progress-track lg">
            <div class="progress-fill ${hostLowWarn ? 'danger' : 'success'}" style="width:${hostBattery.percent}%"></div>
          </div>
          <div class="battery-metrics">
            <div><span>Sıcaklık</span><strong class="mono">${hostBattery.temperature_c.toFixed(1)} °C</strong></div>
            <div><span>Akım</span><strong class="mono">${hostBattery.current_ma > 0 ? '+' : ''}${hostBattery.current_ma} mA</strong></div>
            <div><span>Voltaj</span><strong class="mono">${(hostBattery.voltage_mv / 1000).toFixed(2)} V</strong></div>
            <div><span>Durum</span><strong class="mono ${hostLowWarn ? 'text-danger' : 'text-ok'}">${hostLowWarn ? 'Düşük Pil!' : 'Sağlıklı'}</strong></div>
          </div>
          <div class="alert-chips mt-10">
            <span class="chip ${phoneTempWarn ? 'chip-danger' : 'chip-ok'}">Termal Koruması (&gt;42°C)</span>
            <span class="chip ${state.chargeGuardEnabled ? 'chip-accent' : ''}">Samsung %${state.chargeGuardLimit} Koruma</span>
            <span class="chip">upower / sysfs senkron</span>
          </div>
        </div>
      </div>
    </article>
  `;
}
