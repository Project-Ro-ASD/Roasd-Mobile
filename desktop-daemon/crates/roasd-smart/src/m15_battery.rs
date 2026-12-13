//! Module 15: Bidirectional Battery, Thermal & 80% Charge Guard.
//!
//! - Reads Fedora host battery metrics from `/sys/class/power_supply` (with `upower` fallback).
//! - Tracks paired Samsung Galaxy S24 FE battery percentage, charging current (mA), voltage (mV),
//!   and battery temperature (°C).
//! - Fires smart alerts when S24 FE reaches the 80% charge guard threshold, when either device
//!   overheats (>42°C), or when the Fedora laptop drops below 15% while discharging.

use std::collections::VecDeque;
use std::path::Path;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tokio::time::{interval, Duration};
use tracing::{debug, info};

use crate::{desktop_notify, run_output_timeout};

const HISTORY_LIMIT: usize = 60;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BatterySnapshot {
    pub device_role: String, // "phone" | "laptop"
    pub percent: u8,
    pub charging: bool,
    pub current_ma: i32,
    pub voltage_mv: u32,
    pub temperature_c: f32,
    pub charge_limit_percent: Option<u8>,
    pub observed_at: DateTime<Utc>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BatteryAlertConfig {
    pub phone_charge_limit_percent: u8,
    pub thermal_alert_c: f32,
    pub laptop_low_percent: u8,
    pub phone_low_percent: u8,
}

impl Default for BatteryAlertConfig {
    fn default() -> Self {
        Self {
            phone_charge_limit_percent: 80,
            thermal_alert_c: 42.0,
            laptop_low_percent: 15,
            phone_low_percent: 15,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BatteryAlert {
    pub kind: String,
    pub severity: String,
    pub title: String,
    pub message: String,
}

#[derive(Debug, Default, Clone)]
pub struct AlertFlags {
    pub phone_charge_guard_fired: bool,
    pub phone_overheat_fired: bool,
    pub laptop_overheat_fired: bool,
    pub laptop_low_fired: bool,
    pub phone_low_fired: bool,
}

/// Pure alert evaluator with hysteresis reset to prevent repetitive alert spam.
pub fn evaluate_battery_alerts(
    snapshot: &BatterySnapshot,
    config: &BatteryAlertConfig,
    flags: &mut AlertFlags,
) -> Vec<BatteryAlert> {
    let mut alerts = Vec::new();
    let is_phone = snapshot.device_role.eq_ignore_ascii_case("phone");
    let is_laptop = snapshot.device_role.eq_ignore_ascii_case("laptop");

    if is_phone {
        let limit = snapshot
            .charge_limit_percent
            .unwrap_or(config.phone_charge_limit_percent)
            .clamp(50, 100);

        if snapshot.charging && snapshot.percent >= limit {
            if !flags.phone_charge_guard_fired {
                flags.phone_charge_guard_fired = true;
                alerts.push(BatteryAlert {
                    kind: "phone_charge_guard".into(),
                    severity: "info".into(),
                    title: format!("S24 FE Charge Guard ({limit}%) Reached"),
                    message: format!(
                        "Galaxy S24 FE is at {}% while charging ({} mA, {:.1}°C). Unplug to protect battery health.",
                        snapshot.percent, snapshot.current_ma, snapshot.temperature_c
                    ),
                });
            }
        } else if !snapshot.charging || snapshot.percent <= limit.saturating_sub(3) {
            flags.phone_charge_guard_fired = false;
        }

        if snapshot.temperature_c > config.thermal_alert_c {
            if !flags.phone_overheat_fired {
                flags.phone_overheat_fired = true;
                let severity = if snapshot.temperature_c >= 46.0 {
                    "critical"
                } else {
                    "warning"
                };
                alerts.push(BatteryAlert {
                    kind: "phone_overheat".into(),
                    severity: severity.into(),
                    title: "S24 FE Thermal Warning".into(),
                    message: format!(
                        "Galaxy S24 FE battery temperature reached {:.1}°C (limit {:.1}°C).",
                        snapshot.temperature_c, config.thermal_alert_c
                    ),
                });
            }
        } else if snapshot.temperature_c <= config.thermal_alert_c - 2.0 {
            flags.phone_overheat_fired = false;
        }

        if !snapshot.charging && snapshot.percent < config.phone_low_percent {
            if !flags.phone_low_fired {
                flags.phone_low_fired = true;
                alerts.push(BatteryAlert {
                    kind: "phone_low_battery".into(),
                    severity: if snapshot.percent <= 7 {
                        "critical".into()
                    } else {
                        "warning".into()
                    },
                    title: "S24 FE Low Battery".into(),
                    message: format!(
                        "Galaxy S24 FE battery is down to {}%.",
                        snapshot.percent
                    ),
                });
            }
        } else if snapshot.charging || snapshot.percent >= config.phone_low_percent + 5 {
            flags.phone_low_fired = false;
        }
    }

    if is_laptop {
        if !snapshot.charging && snapshot.percent < config.laptop_low_percent {
            if !flags.laptop_low_fired {
                flags.laptop_low_fired = true;
                alerts.push(BatteryAlert {
                    kind: "laptop_low_battery".into(),
                    severity: if snapshot.percent <= 7 {
                        "critical".into()
                    } else {
                        "warning".into()
                    },
                    title: "Fedora Laptop Low Battery".into(),
                    message: format!(
                        "Fedora host battery is at {}% (<{}%). Connect AC power soon.",
                        snapshot.percent, config.laptop_low_percent
                    ),
                });
            }
        } else if snapshot.charging || snapshot.percent >= config.laptop_low_percent + 5 {
            flags.laptop_low_fired = false;
        }

        if snapshot.temperature_c > config.thermal_alert_c {
            if !flags.laptop_overheat_fired {
                flags.laptop_overheat_fired = true;
                alerts.push(BatteryAlert {
                    kind: "laptop_overheat".into(),
                    severity: "warning".into(),
                    title: "Fedora Host Thermal Warning".into(),
                    message: format!(
                        "Fedora battery/thermal sensor reached {:.1}°C.",
                        snapshot.temperature_c
                    ),
                });
            }
        } else if snapshot.temperature_c <= config.thermal_alert_c - 2.0 {
            flags.laptop_overheat_fired = false;
        }
    }

    alerts
}

#[derive(Debug)]
struct BatteryState {
    enabled: bool,
    running: bool,
    config: BatteryAlertConfig,
    charge_limit_overridden_by_desktop: bool,
    flags: AlertFlags,
    phone: Option<BatterySnapshot>,
    laptop: Option<BatterySnapshot>,
    phone_history: VecDeque<BatterySnapshot>,
    recent_alerts: VecDeque<BatteryAlert>,
}

impl Default for BatteryState {
    fn default() -> Self {
        Self {
            enabled: true,
            running: false,
            config: BatteryAlertConfig::default(),
            charge_limit_overridden_by_desktop: false,
            flags: AlertFlags::default(),
            phone: None,
            laptop: None,
            phone_history: VecDeque::with_capacity(HISTORY_LIMIT),
            recent_alerts: VecDeque::with_capacity(30),
        }
    }
}

struct PollerHandle {
    shutdown_tx: watch::Sender<bool>,
    task: JoinHandle<()>,
}

pub struct BatteryThermalModule {
    state: Arc<RwLock<BatteryState>>,
    poller: Mutex<Option<PollerHandle>>,
}

impl BatteryThermalModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(BatteryState::default())),
            poller: Mutex::new(None),
        }
    }

    async fn dispatch_alerts(&self, alerts: Vec<BatteryAlert>, ctx: &ModuleContext) {
        if alerts.is_empty() {
            return;
        }
        {
            let mut st = self.state.write().await;
            for alert in &alerts {
                if st.recent_alerts.len() >= 30 {
                    st.recent_alerts.pop_back();
                }
                st.recent_alerts.push_front(alert.clone());
            }
        }
        for alert in alerts {
            let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                severity: alert.severity.clone(),
                title: alert.title.clone(),
                message: alert.message.clone(),
            });
            let urgency = match alert.severity.as_str() {
                "critical" => "critical",
                "warning" => "normal",
                _ => "low",
            };
            desktop_notify(urgency, &alert.title, &alert.message).await;
        }
    }
}

impl Default for BatteryThermalModule {
    fn default() -> Self {
        Self::new()
    }
}

/// Reads Fedora host battery metrics from `/sys/class/power_supply` with `upower` fallback.
pub async fn read_host_battery() -> Option<BatterySnapshot> {
    if let Some(sysfs) = read_sysfs_battery(Path::new("/sys/class/power_supply")) {
        return Some(sysfs);
    }
    read_upower_battery().await
}

fn read_sysfs_string(path: &Path) -> Option<String> {
    std::fs::read_to_string(path)
        .ok()
        .map(|s| s.trim().to_string())
}

fn read_sysfs_i64(path: &Path) -> Option<i64> {
    read_sysfs_string(path)?.parse::<i64>().ok()
}

fn read_sysfs_battery(root: &Path) -> Option<BatterySnapshot> {
    let entries = std::fs::read_dir(root).ok()?;
    for entry in entries.flatten() {
        let dir = entry.path();
        let kind = read_sysfs_string(&dir.join("type")).unwrap_or_default();
        if !kind.eq_ignore_ascii_case("battery") {
            continue;
        }

        let percent = read_sysfs_i64(&dir.join("capacity"))
            .unwrap_or(0)
            .clamp(0, 100) as u8;
        let status = read_sysfs_string(&dir.join("status")).unwrap_or_default();
        let charging = status.eq_ignore_ascii_case("charging");

        let voltage_uv = read_sysfs_i64(&dir.join("voltage_now")).unwrap_or(0).max(0);
        let voltage_mv = (voltage_uv / 1000) as u32;

        let current_ma = if let Some(curr_ua) = read_sysfs_i64(&dir.join("current_now")) {
            let abs_ma = (curr_ua.abs() / 1000) as i32;
            if charging { abs_ma } else { -abs_ma }
        } else if let Some(power_uw) = read_sysfs_i64(&dir.join("power_now")) {
            if voltage_mv > 0 {
                let abs_ma = ((power_uw.abs() / 1000) / voltage_mv as i64) as i32;
                if charging { abs_ma } else { -abs_ma }
            } else {
                0
            }
        } else {
            0
        };

        let temperature_c = if let Some(temp_tenths) = read_sysfs_i64(&dir.join("temp")) {
            temp_tenths as f32 / 10.0
        } else if let Some(tz_milli) =
            read_sysfs_i64(Path::new("/sys/class/thermal/thermal_zone0/temp"))
        {
            tz_milli as f32 / 1000.0
        } else {
            0.0
        };

        let charge_limit_percent = read_sysfs_i64(&dir.join("charge_control_end_threshold"))
            .map(|v| v.clamp(0, 100) as u8);

        return Some(BatterySnapshot {
            device_role: "laptop".into(),
            percent,
            charging,
            current_ma,
            voltage_mv,
            temperature_c,
            charge_limit_percent,
            observed_at: Utc::now(),
        });
    }
    None
}

async fn read_upower_battery() -> Option<BatterySnapshot> {
    let list = run_output_timeout("upower", ["-e"], 3000).await?;
    if !list.status.success() {
        return None;
    }
    let devices = String::from_utf8_lossy(&list.stdout);
    let bat_path = devices
        .lines()
        .map(str::trim)
        .find(|line| line.contains("battery_BAT") || line.contains("battery"))?
        .to_string();

    let info_out = run_output_timeout("upower", ["-i", bat_path.as_str()], 3000).await?;
    if !info_out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&info_out.stdout);
    let mut percent: u8 = 0;
    let mut charging = false;
    let mut voltage_mv: u32 = 0;
    let mut temperature_c: f32 = 0.0;

    for line in text.lines() {
        let trimmed = line.trim();
        if let Some(val) = trimmed.strip_prefix("percentage:") {
            let num = val.trim().trim_end_matches('%');
            if let Ok(p) = num.parse::<f32>() {
                percent = p.clamp(0.0, 100.0) as u8;
            }
        } else if let Some(val) = trimmed.strip_prefix("state:") {
            charging = val.trim().eq_ignore_ascii_case("charging");
        } else if let Some(val) = trimmed.strip_prefix("voltage:") {
            if let Some(num) = val.split_whitespace().next() {
                if let Ok(v) = num.parse::<f32>() {
                    voltage_mv = (v * 1000.0) as u32;
                }
            }
        } else if let Some(val) = trimmed.strip_prefix("temperature:") {
            if let Some(num) = val.split_whitespace().next() {
                if let Ok(t) = num.parse::<f32>() {
                    temperature_c = t;
                }
            }
        }
    }

    Some(BatterySnapshot {
        device_role: "laptop".into(),
        percent,
        charging,
        current_ma: 0,
        voltage_mv,
        temperature_c,
        charge_limit_percent: None,
        observed_at: Utc::now(),
    })
}

#[async_trait]
impl RoasdModule for BatteryThermalModule {
    fn id(&self) -> ModuleId {
        ModuleId::M15BatteryThermal
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        self.state.write().await.running = true;

        let mut guard = self.poller.lock().await;
        if let Some(prev) = guard.take() {
            let _ = prev.shutdown_tx.send(true);
            prev.task.abort();
        }

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state = Arc::clone(&self.state);
        let task = tokio::spawn(async move {
            let mut tick = interval(Duration::from_secs(30));
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = tick.tick() => {
                        if let Some(host_bat) = read_host_battery().await {
                            let alerts = {
                                let mut st = state.write().await;
                                if !st.running || !st.enabled {
                                    Vec::new()
                                } else {
                                    st.laptop = Some(host_bat.clone());
                                    let cfg = st.config.clone();
                                    let alerts = evaluate_battery_alerts(&host_bat, &cfg, &mut st.flags);
                                    for a in &alerts {
                                        if st.recent_alerts.len() >= 30 {
                                            st.recent_alerts.pop_back();
                                        }
                                        st.recent_alerts.push_front(a.clone());
                                    }
                                    alerts
                                }
                            };

                            for alert in alerts {
                                let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                                    severity: alert.severity.clone(),
                                    title: alert.title.clone(),
                                    message: alert.message.clone(),
                                });
                                let urgency = match alert.severity.as_str() {
                                    "critical" => "critical",
                                    "warning" => "normal",
                                    _ => "low",
                                };
                                desktop_notify(urgency, &alert.title, &alert.message).await;
                            }

                            let env = Envelope::new(
                                ModuleId::M15BatteryThermal,
                                ctx.local_device.device_id.clone(),
                                Payload::BatteryTelemetry {
                                    device_role: "laptop".into(),
                                    percent: host_bat.percent,
                                    charging: host_bat.charging,
                                    current_ma: host_bat.current_ma,
                                    voltage_mv: host_bat.voltage_mv,
                                    temperature_c: host_bat.temperature_c,
                                    charge_limit_percent: host_bat.charge_limit_percent,
                                },
                            );
                            let _ = ctx.outbound_tx.send(env);
                        } else {
                            debug!("No Fedora host battery detected (desktop or VM AC power)");
                        }
                    }
                }
            }
        });

        *guard = Some(PollerHandle { shutdown_tx, task });
        info!("M15 BatteryThermalModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        if let Some(handle) = self.poller.lock().await.take() {
            let _ = handle.shutdown_tx.send(true);
            handle.task.abort();
        }
        self.state.write().await.running = false;
        info!("M15 BatteryThermalModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::BatteryTelemetry {
                device_role,
                percent,
                charging,
                current_ma,
                voltage_mv,
                temperature_c,
                charge_limit_percent,
            } => {
                let snapshot = BatterySnapshot {
                    device_role: device_role.clone(),
                    percent: *percent,
                    charging: *charging,
                    current_ma: *current_ma,
                    voltage_mv: *voltage_mv,
                    temperature_c: *temperature_c,
                    charge_limit_percent: *charge_limit_percent,
                    observed_at: Utc::now(),
                };

                let alerts = {
                    let mut st = self.state.write().await;
                    let mut effective_snapshot = snapshot;
                    if device_role.eq_ignore_ascii_case("phone") {
                        // Never let phone's periodic 80% snapshot override an explicit desktop setting.
                        if st.charge_limit_overridden_by_desktop {
                            effective_snapshot.charge_limit_percent =
                                Some(st.config.phone_charge_limit_percent);
                        } else if let Some(limit) = effective_snapshot.charge_limit_percent {
                            st.config.phone_charge_limit_percent = limit.clamp(50, 100);
                        }
                        st.phone = Some(effective_snapshot.clone());
                        if st.phone_history.len() >= HISTORY_LIMIT {
                            st.phone_history.pop_back();
                        }
                        st.phone_history.push_front(effective_snapshot.clone());
                    } else {
                        st.laptop = Some(effective_snapshot.clone());
                    }
                    let cfg = st.config.clone();
                    evaluate_battery_alerts(&effective_snapshot, &cfg, &mut st.flags)
                };

                self.dispatch_alerts(alerts, ctx).await;
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let state = if !st.running {
            ModuleState::Inactive
        } else if st.enabled {
            ModuleState::Active
        } else {
            ModuleState::Ready
        };
        let phone_str = st
            .phone
            .as_ref()
            .map(|p| format!("Telefon %{}", p.percent))
            .unwrap_or_else(|| "Telefon pili bekleniyor".into());
        let laptop_str = st
            .laptop
            .as_ref()
            .map(|l| format!("Bilgisayar %{}", l.percent))
            .unwrap_or_else(|| "Bilgisayar fişte".into());
        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state,
            enabled: st.enabled,
            summary: format!(
                "{phone_str} • {laptop_str} • Şarj sınırı %{}",
                st.config.phone_charge_limit_percent
            ),
            metrics: json!({
                "phone": st.phone,
                "laptop": st.laptop,
                "config": st.config,
                "recent_alerts": st.recent_alerts.iter().take(10).cloned().collect::<Vec<_>>(),
                "phone_history_count": st.phone_history.len(),
            }),
        }
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "set_charge_limit" => {
                let enabled = params.get("enabled").and_then(|v| v.as_bool());
                let raw_limit = if enabled == Some(false) {
                    100u64
                } else {
                    params
                        .get("percent")
                        .or_else(|| params.get("limit_percent"))
                        .and_then(|v| v.as_u64())
                        .unwrap_or(80)
                };
                let limit = raw_limit.clamp(50, 100) as u8;
                let phone_snap = {
                    let mut st = self.state.write().await;
                    st.config.phone_charge_limit_percent = limit;
                    st.charge_limit_overridden_by_desktop = true;
                    st.flags.phone_charge_guard_fired = false;
                    if let Some(ref mut p) = st.phone {
                        p.charge_limit_percent = Some(limit);
                    }
                    st.phone.clone()
                };
                // Sync updated charge limit back to phone.
                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::BatteryTelemetry {
                        device_role: "phone".into(),
                        percent: phone_snap.as_ref().map(|p| p.percent).unwrap_or(0),
                        charging: phone_snap.as_ref().map(|p| p.charging).unwrap_or(false),
                        current_ma: phone_snap.as_ref().map(|p| p.current_ma).unwrap_or(0),
                        voltage_mv: phone_snap.as_ref().map(|p| p.voltage_mv).unwrap_or(0),
                        temperature_c: phone_snap.as_ref().map(|p| p.temperature_c).unwrap_or(0.0),
                        charge_limit_percent: Some(limit),
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(json!({
                    "ok": true,
                    "phone_charge_limit_percent": limit,
                    "enabled": enabled.unwrap_or(limit < 100),
                }))
            }
            "set_thermal_threshold" => {
                let temp = params
                    .get("temperature_c")
                    .and_then(|v| v.as_f64())
                    .ok_or_else(|| ProtoError::Module("missing 'temperature_c'".into()))?
                    as f32;
                let clamped = temp.clamp(35.0, 55.0);
                let mut st = self.state.write().await;
                st.config.thermal_alert_c = clamped;
                Ok(json!({ "thermal_alert_c": clamped }))
            }
            "set_laptop_low_threshold" => {
                let pct = params
                    .get("percent")
                    .and_then(|v| v.as_u64())
                    .ok_or_else(|| ProtoError::Module("missing 'percent'".into()))?
                    .clamp(5, 50) as u8;
                self.state.write().await.config.laptop_low_percent = pct;
                Ok(json!({ "laptop_low_percent": pct }))
            }
            "poll_now" => {
                let host = read_host_battery().await;
                if let Some(ref snap) = host {
                    let alerts = {
                        let mut st = self.state.write().await;
                        st.laptop = Some(snap.clone());
                        let cfg = st.config.clone();
                        evaluate_battery_alerts(snap, &cfg, &mut st.flags)
                    };
                    self.dispatch_alerts(alerts, ctx).await;
                }
                Ok(json!({ "laptop": host }))
            }
            "get_telemetry" => {
                let st = self.state.read().await;
                Ok(json!({
                    "phone": st.phone,
                    "laptop": st.laptop,
                    "config": st.config,
                    "phone_history": st.phone_history.iter().cloned().collect::<Vec<_>>(),
                    "recent_alerts": st.recent_alerts.iter().cloned().collect::<Vec<_>>(),
                }))
            }
            _ => Err(ProtoError::Module(format!("unknown M15 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_snapshot(
        role: &str,
        percent: u8,
        charging: bool,
        temp_c: f32,
        limit: Option<u8>,
    ) -> BatterySnapshot {
        BatterySnapshot {
            device_role: role.into(),
            percent,
            charging,
            current_ma: if charging { 1850 } else { -420 },
            voltage_mv: 4120,
            temperature_c: temp_c,
            charge_limit_percent: limit,
            observed_at: Utc::now(),
        }
    }

    #[test]
    fn fires_80_percent_charge_guard_once_with_hysteresis_reset() {
        let cfg = BatteryAlertConfig::default();
        let mut flags = AlertFlags::default();

        // At 79% charging -> no alert
        let a0 = evaluate_battery_alerts(
            &sample_snapshot("phone", 79, true, 33.5, Some(80)),
            &cfg,
            &mut flags,
        );
        assert!(a0.is_empty());

        // Hits 80% while charging -> fires charge guard alert
        let a1 = evaluate_battery_alerts(
            &sample_snapshot("phone", 80, true, 34.0, Some(80)),
            &cfg,
            &mut flags,
        );
        assert_eq!(a1.len(), 1);
        assert_eq!(a1[0].kind, "phone_charge_guard");

        // Still 81% charging -> deduplicated (does not spam)
        let a2 = evaluate_battery_alerts(
            &sample_snapshot("phone", 81, true, 34.2, Some(80)),
            &cfg,
            &mut flags,
        );
        assert!(a2.is_empty());

        // Unplugged -> resets guard flag
        let _ = evaluate_battery_alerts(
            &sample_snapshot("phone", 80, false, 33.0, Some(80)),
            &cfg,
            &mut flags,
        );
        assert!(!flags.phone_charge_guard_fired);
    }

    #[test]
    fn fires_overheat_and_fedora_low_battery_alerts() {
        let cfg = BatteryAlertConfig::default();
        let mut flags = AlertFlags::default();

        let hot = evaluate_battery_alerts(
            &sample_snapshot("phone", 55, true, 43.4, None),
            &cfg,
            &mut flags,
        );
        assert!(hot.iter().any(|a| a.kind == "phone_overheat"));

        let low = evaluate_battery_alerts(
            &sample_snapshot("laptop", 12, false, 31.0, None),
            &cfg,
            &mut flags,
        );
        assert_eq!(low.len(), 1);
        assert_eq!(low[0].kind, "laptop_low_battery");
    }
}
