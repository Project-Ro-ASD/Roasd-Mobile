//! Module 19: Local Event-Action Automation Engine.
//!
//! - Evaluates local rules in response to internal [`DaemonEvent`]s and wire triggers:
//!   - Incoming S24 FE call -> duck Fedora PipeWire sink to 15% (`wpctl`) & pause MPRIS (`playerctl`).
//!   - Call hangup -> restore previous PipeWire volume & resume MPRIS playback.
//!   - Fedora fullscreen presentation/game -> enable S24 FE DND (and disable on exit).
//!   - Device connected -> optional user-defined shell command.
//! - Persists automation rules as JSON and exposes full CRUD via UI actions.

use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::envelope::AutomationRule;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::process::Command;
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};
use uuid::Uuid;

const EXECUTION_LOG_CAPACITY: usize = 100;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AutomationExecutionRecord {
    pub id: Uuid,
    pub rule_id: String,
    pub rule_name: String,
    pub trigger: String,
    pub action: String,
    pub summary: String,
    pub executed_at: DateTime<Utc>,
}

/// Returns the built-in default rules shipped with Roasd-Mobile.
pub fn default_automation_rules() -> Vec<AutomationRule> {
    vec![
        AutomationRule {
            id: "rule_call_duck_audio".into(),
            name: "Incoming Call -> Duck PipeWire Audio (15%) & Pause Media".into(),
            enabled: true,
            trigger: "incoming_call".into(),
            action: "duck_audio_and_pause_media".into(),
            params: json!({
                "volume_percent": 15,
                "pause_mpris": true
            }),
        },
        AutomationRule {
            id: "rule_call_restore_audio".into(),
            name: "Call Ended -> Restore PipeWire Audio & Resume Media".into(),
            enabled: true,
            trigger: "call_ended".into(),
            action: "restore_audio_and_resume_media".into(),
            params: json!({
                "resume_mpris": true
            }),
        },
        AutomationRule {
            id: "rule_fullscreen_dnd_on".into(),
            name: "Fedora Fullscreen App -> Enable S24 FE DND".into(),
            enabled: true,
            trigger: "fullscreen_entered".into(),
            action: "set_phone_dnd".into(),
            params: json!({
                "enabled": true
            }),
        },
        AutomationRule {
            id: "rule_fullscreen_dnd_off".into(),
            name: "Fedora Fullscreen Exit -> Disable S24 FE DND".into(),
            enabled: true,
            trigger: "fullscreen_exited".into(),
            action: "set_phone_dnd".into(),
            params: json!({
                "enabled": false
            }),
        },
        AutomationRule {
            id: "rule_device_connected_cmd".into(),
            name: "S24 FE Connected -> Run Custom Command".into(),
            enabled: false,
            trigger: "device_connected".into(),
            action: "run_command".into(),
            params: json!({
                "command": "notify-send 'Roasd-Mobile' 'Samsung Galaxy S24 FE connected'"
            }),
        },
    ]
}

/// Normalize trigger aliases across Android, Desktop UI, and Rust into canonical trigger names.
pub fn normalize_trigger(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "phone_call_started" | "phone_incoming_call" | "incoming_call" | "call_started" => {
            "incoming_call".to_string()
        }
        "phone_call_ended" | "call_hangup" | "call_ended" => "call_ended".to_string(),
        "fullscreen_start" | "fullscreen_entered" | "pc_fullscreen_entered" => {
            "fullscreen_entered".to_string()
        }
        "fullscreen_exit" | "fullscreen_exited" | "pc_fullscreen_exited" => {
            "fullscreen_exited".to_string()
        }
        "connected" | "device_connected" | "phone_connected" => "device_connected".to_string(),
        "disconnected" | "device_disconnected" | "phone_disconnected" => {
            "device_disconnected".to_string()
        }
        other => other.to_string(),
    }
}

/// Normalize action aliases across Android, Desktop UI, and Rust into canonical action names.
pub fn normalize_action(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "duck_pipewire_audio"
        | "pipewire_duck_and_pause"
        | "duck_audio_and_pause_media"
        | "duck_audio" => "duck_audio_and_pause_media".to_string(),
        "restore_pipewire_audio"
        | "pipewire_restore_and_resume"
        | "restore_audio_and_resume_media"
        | "restore_audio" => "restore_audio_and_resume_media".to_string(),
        "phone_dnd" | "toggle_phone_dnd" | "set_phone_dnd" | "enable_phone_dnd" => {
            "set_phone_dnd".to_string()
        }
        "shell_command" | "exec" | "run_command" => "run_command".to_string(),
        other => other.to_string(),
    }
}

/// Pure rule evaluator returning all enabled rules matching a given trigger name (with alias normalization).
pub fn evaluate_matching_rules(rules: &[AutomationRule], trigger: &str) -> Vec<AutomationRule> {
    let target = normalize_trigger(trigger);
    rules
        .iter()
        .filter(|r| r.enabled && normalize_trigger(&r.trigger) == target)
        .cloned()
        .collect()
}

/// Parses `wpctl get-volume @DEFAULT_AUDIO_SINK@` output (e.g., `"Volume: 0.72"` or `"Volume: 0.50 [MUTED]"`).
pub fn parse_wpctl_volume(output: &str) -> Option<f32> {
    let after = output.trim().strip_prefix("Volume:")?.trim();
    let first_token = after.split_whitespace().next()?;
    first_token.parse::<f32>().ok()
}

#[derive(Debug)]
struct AudioDuckState {
    saved_volume: Option<f32>,
    paused_mpris: bool,
}

impl Default for AudioDuckState {
    fn default() -> Self {
        Self {
            saved_volume: None,
            paused_mpris: false,
        }
    }
}

#[derive(Debug)]
struct AutomationState {
    enabled: bool,
    running: bool,
    rules: Vec<AutomationRule>,
    rules_path: PathBuf,
    audio_duck: AudioDuckState,
    execution_log: VecDeque<AutomationExecutionRecord>,
    total_executions: u64,
}

impl AutomationState {
    fn new(rules_path: PathBuf) -> Self {
        let rules = load_rules_from_disk(&rules_path).unwrap_or_else(default_automation_rules);
        Self {
            enabled: true,
            running: false,
            rules,
            rules_path,
            audio_duck: AudioDuckState::default(),
            execution_log: VecDeque::with_capacity(EXECUTION_LOG_CAPACITY),
            total_executions: 0,
        }
    }

    fn persist_rules(&self) {
        if let Some(parent) = self.rules_path.parent() {
            if let Err(e) = std::fs::create_dir_all(parent) {
                warn!(error = %e, path = %self.rules_path.display(), "Failed to create automation rules dir");
                return;
            }
        }
        match serde_json::to_string_pretty(&self.rules) {
            Ok(json_str) => {
                if let Err(e) = std::fs::write(&self.rules_path, json_str) {
                    warn!(error = %e, path = %self.rules_path.display(), "Failed to persist automation rules");
                }
            }
            Err(e) => warn!(error = %e, "Failed to serialize automation rules"),
        }
    }
}

fn load_rules_from_disk(path: &PathBuf) -> Option<Vec<AutomationRule>> {
    let content = std::fs::read_to_string(path).ok()?;
    let parsed: Vec<AutomationRule> = serde_json::from_str(&content).ok()?;
    if parsed.is_empty() {
        None
    } else {
        Some(parsed)
    }
}

struct ListenerHandle {
    shutdown_tx: watch::Sender<bool>,
    task: JoinHandle<()>,
}

pub struct AutomationEngineModule {
    state: Arc<RwLock<AutomationState>>,
    listener: Mutex<Option<ListenerHandle>>,
}

impl AutomationEngineModule {
    pub fn new() -> Self {
        let rules_path = crate::roasd_data_dir().join("automation_rules.json");
        Self::with_rules_path(rules_path)
    }

    pub fn with_rules_path(rules_path: PathBuf) -> Self {
        Self {
            state: Arc::new(RwLock::new(AutomationState::new(rules_path))),
            listener: Mutex::new(None),
        }
    }

    async fn fire_trigger(&self, trigger: &str, ctx: &ModuleContext) -> Vec<AutomationExecutionRecord> {
        execute_trigger_for_state(Arc::clone(&self.state), trigger, ctx).await
    }
}

impl Default for AutomationEngineModule {
    fn default() -> Self {
        Self::new()
    }
}

async fn execute_trigger_for_state(
    state: Arc<RwLock<AutomationState>>,
    trigger: &str,
    ctx: &ModuleContext,
) -> Vec<AutomationExecutionRecord> {
    let matching = {
        let st = state.read().await;
        if !st.enabled {
            return Vec::new();
        }
        evaluate_matching_rules(&st.rules, trigger)
    };

    let mut records = Vec::new();
    for rule in matching {
        let summary = execute_rule_action(&state, &rule, ctx).await;
        let record = AutomationExecutionRecord {
            id: Uuid::new_v4(),
            rule_id: rule.id.clone(),
            rule_name: rule.name.clone(),
            trigger: trigger.to_string(),
            action: rule.action.clone(),
            summary: summary.clone(),
            executed_at: Utc::now(),
        };

        {
            let mut st = state.write().await;
            st.total_executions += 1;
            if st.execution_log.len() >= EXECUTION_LOG_CAPACITY {
                st.execution_log.pop_back();
            }
            st.execution_log.push_front(record.clone());
        }

        let env = Envelope::new(
            ModuleId::M19AutomationEngine,
            ctx.local_device.device_id.clone(),
            Payload::AutomationTriggerFired {
                rule_id: rule.id.clone(),
                trigger: trigger.to_string(),
                action_summary: summary,
            },
        );
        let _ = ctx.outbound_tx.send(env);
        records.push(record);
    }

    records
}

async fn execute_rule_action(
    state: &Arc<RwLock<AutomationState>>,
    rule: &AutomationRule,
    ctx: &ModuleContext,
) -> String {
    let canonical_action = normalize_action(&rule.action);
    match canonical_action.as_str() {
        "duck_audio_and_pause_media" => {
            let volume_pct = rule
                .params
                .get("volume_percent")
                .and_then(|v| v.as_f64())
                .unwrap_or(15.0)
                .clamp(0.0, 100.0) as f32;
            let pause_mpris = rule
                .params
                .get("pause_mpris")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);

            // Capture current PipeWire default sink volume before ducking.
            let current_vol = get_pipewire_volume().await;
            let mut paused = false;
            if pause_mpris && is_mpris_playing().await {
                let _ = Command::new("playerctl").arg("pause").status().await;
                paused = true;
            }
            set_pipewire_volume(volume_pct / 100.0).await;

            {
                let mut st = state.write().await;
                if st.audio_duck.saved_volume.is_none() {
                    st.audio_duck.saved_volume = current_vol;
                }
                if paused {
                    st.audio_duck.paused_mpris = true;
                }
            }

            info!(volume_pct, paused_mpris = paused, "Ducked PipeWire audio for call");
            format!(
                "Ducked PipeWire sink to {:.0}%{}",
                volume_pct,
                if paused { " and paused MPRIS" } else { "" }
            )
        }
        "restore_audio_and_resume_media" => {
            let resume_mpris = rule
                .params
                .get("resume_mpris")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);
            let (saved_vol, should_resume) = {
                let mut st = state.write().await;
                let vol = st.audio_duck.saved_volume.take();
                let was_paused = st.audio_duck.paused_mpris;
                st.audio_duck.paused_mpris = false;
                (vol, resume_mpris && was_paused)
            };

            if let Some(vol) = saved_vol {
                set_pipewire_volume(vol).await;
            }
            if should_resume {
                let _ = Command::new("playerctl").arg("play").status().await;
            }

            info!(
                restored_volume = ?saved_vol,
                resumed_mpris = should_resume,
                "Restored PipeWire audio after call"
            );
            format!(
                "Restored PipeWire volume ({}){}",
                saved_vol
                    .map(|v| format!("{:.0}%", v * 100.0))
                    .unwrap_or_else(|| "unchanged".into()),
                if should_resume { " and resumed MPRIS" } else { "" }
            )
        }
        "set_phone_dnd" => {
            let enabled = rule
                .params
                .get("enabled")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);
            let env = Envelope::new(
                ModuleId::M12SmartNotifications,
                ctx.local_device.device_id.clone(),
                Payload::DndState {
                    enabled,
                    until_unix_ms: None,
                },
            );
            let _ = ctx.outbound_tx.send(env);
            info!(dnd = enabled, "Sent phone DND toggle from M19 automation");
            format!("Set S24 FE DND to {}", if enabled { "ON" } else { "OFF" })
        }
        "run_command" => {
            if let Some(cmd) = rule.params.get("command").and_then(|v| v.as_str()) {
                if !cmd.trim().is_empty() {
                    match Command::new("sh").args(["-c", cmd]).status().await {
                        Ok(s) => format!("Executed command (exit {})", s),
                        Err(e) => format!("Command failed to spawn: {e}"),
                    }
                } else {
                    "Skipped empty command".into()
                }
            } else {
                "Missing 'command' parameter".into()
            }
        }
        other => {
            debug!(action = other, "Custom or unrecognized automation action");
            format!("Dispatched custom action '{other}'")
        }
    }
}

async fn get_pipewire_volume() -> Option<f32> {
    let output = crate::run_output_timeout("wpctl", ["get-volume", "@DEFAULT_AUDIO_SINK@"], 2000).await?;
    if !output.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&output.stdout);
    parse_wpctl_volume(&text)
}

async fn set_pipewire_volume(ratio: f32) {
    let clamped = ratio.clamp(0.0, 1.5);
    let vol_arg = format!("{clamped:.2}");
    let _ = crate::run_status_timeout("wpctl", ["set-volume", "@DEFAULT_AUDIO_SINK@", &vol_arg], 2000).await;
}

async fn is_mpris_playing() -> bool {
    match Command::new("playerctl").arg("status").output().await {
        Ok(out) if out.status.success() => {
            String::from_utf8_lossy(&out.stdout)
                .trim()
                .eq_ignore_ascii_case("playing")
        }
        _ => false,
    }
}

#[async_trait]
impl RoasdModule for AutomationEngineModule {
    fn id(&self) -> ModuleId {
        ModuleId::M19AutomationEngine
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        {
            let mut st = self.state.write().await;
            st.running = true;
            if let Some(disk_rules) = load_rules_from_disk(&st.rules_path) {
                st.rules = disk_rules;
            }
        }

        let mut guard = self.listener.lock().await;
        if let Some(prev) = guard.take() {
            let _ = prev.shutdown_tx.send(true);
            prev.task.abort();
        }

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let mut event_rx = ctx.event_tx.subscribe();
        let state = Arc::clone(&self.state);
        let task = tokio::spawn(async move {
            let mut last_peer_connected = false;
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    evt = event_rx.recv() => {
                        match evt {
                            Ok(DaemonEvent::CallStateChanged { in_call, .. }) => {
                                let trigger = if in_call { "incoming_call" } else { "call_ended" };
                                let _ = execute_trigger_for_state(Arc::clone(&state), trigger, &ctx).await;
                            }
                            Ok(DaemonEvent::FullscreenAppChanged { fullscreen, .. }) => {
                                let trigger = if fullscreen { "fullscreen_entered" } else { "fullscreen_exited" };
                                let _ = execute_trigger_for_state(Arc::clone(&state), trigger, &ctx).await;
                            }
                            Ok(DaemonEvent::TransportChanged { peer_id, .. }) => {
                                let connected = peer_id.is_some();
                                if connected && !last_peer_connected {
                                    let _ = execute_trigger_for_state(Arc::clone(&state), "device_connected", &ctx).await;
                                } else if !connected && last_peer_connected {
                                    let _ = execute_trigger_for_state(Arc::clone(&state), "device_disconnected", &ctx).await;
                                }
                                last_peer_connected = connected;
                            }
                            Ok(_) => {}
                            Err(tokio::sync::broadcast::error::RecvError::Lagged(n)) => {
                                debug!(lagged = n, "M19 automation event receiver lagged");
                            }
                            Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                        }
                    }
                }
            }
        });

        *guard = Some(ListenerHandle { shutdown_tx, task });
        info!("M19 AutomationEngineModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        if let Some(handle) = self.listener.lock().await.take() {
            let _ = handle.shutdown_tx.send(true);
            handle.task.abort();
        }
        let mut st = self.state.write().await;
        st.persist_rules();
        st.running = false;
        info!("M19 AutomationEngineModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::AutomationRuleSync { rules } => {
                {
                    let mut st = self.state.write().await;
                    st.rules = rules.clone();
                    st.persist_rules();
                }
                info!(count = rules.len(), "Synced automation rules from peer");
                Ok(None)
            }
            Payload::AutomationTriggerFired { trigger, .. } => {
                // Allow S24 FE triggers (e.g. "incoming_call", "call_ended") to execute Fedora rules.
                let _ = self.fire_trigger(trigger, ctx).await;
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let enabled_rules = st.rules.iter().filter(|r| r.enabled).count();
        let state = if !st.running {
            ModuleState::Inactive
        } else if st.enabled {
            ModuleState::Active
        } else {
            ModuleState::Ready
        };
        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state,
            enabled: st.enabled,
            summary: format!(
                "Rules: {}/{} enabled | Executions: {}",
                enabled_rules,
                st.rules.len(),
                st.total_executions
            ),
            metrics: json!({
                "rules": st.rules,
                "enabled_rules": enabled_rules,
                "total_executions": st.total_executions,
                "recent_executions": st.execution_log.iter().take(15).cloned().collect::<Vec<_>>(),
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
            "list_rules" => {
                let st = self.state.read().await;
                Ok(json!({ "rules": st.rules }))
            }
            "upsert_rule" => {
                let raw = params.get("rule").cloned().unwrap_or(params);
                let rule = parse_forgiving_rule(&raw);
                let mut st = self.state.write().await;
                if let Some(existing) = st.rules.iter_mut().find(|r| r.id == rule.id) {
                    *existing = rule.clone();
                } else {
                    st.rules.push(rule.clone());
                }
                st.persist_rules();
                Ok(json!({ "ok": true, "rule": rule, "rules": st.rules }))
            }
            "create_rule" => {
                let raw = params.get("rule").cloned().unwrap_or(params);
                let rule = parse_forgiving_rule(&raw);
                let mut st = self.state.write().await;
                if let Some(existing) = st.rules.iter_mut().find(|r| r.id == rule.id) {
                    *existing = rule.clone();
                } else {
                    st.rules.push(rule.clone());
                }
                st.persist_rules();
                Ok(serde_json::to_value(rule)?)
            }
            "update_rule" => {
                let raw = params.get("rule").cloned().unwrap_or(params);
                let updated = parse_forgiving_rule(&raw);
                let mut st = self.state.write().await;
                if let Some(existing) = st.rules.iter_mut().find(|r| r.id == updated.id) {
                    *existing = updated.clone();
                    st.persist_rules();
                    Ok(serde_json::to_value(updated)?)
                } else {
                    Ok(json!({ "ok": false, "reason": "not_found", "id": updated.id }))
                }
            }
            "delete_rule" => {
                let Some(id) = params
                    .get("id")
                    .or_else(|| params.get("rule_id"))
                    .and_then(|v| v.as_str())
                else {
                    return Ok(json!({ "ok": false, "deleted": false, "reason": "missing_id" }));
                };
                let mut st = self.state.write().await;
                let before = st.rules.len();
                st.rules.retain(|r| r.id != id);
                let deleted = st.rules.len() < before;
                if deleted {
                    st.persist_rules();
                }
                Ok(json!({ "ok": deleted, "deleted": deleted, "id": id }))
            }
            "toggle_rule" => {
                let Some(id) = params
                    .get("id")
                    .or_else(|| params.get("rule_id"))
                    .and_then(|v| v.as_str())
                else {
                    return Ok(json!({ "ok": false, "reason": "missing_id" }));
                };
                let explicit_enabled = params.get("enabled").and_then(|v| v.as_bool());
                let mut st = self.state.write().await;
                if let Some(rule) = st.rules.iter_mut().find(|r| r.id == id) {
                    rule.enabled = explicit_enabled.unwrap_or(!rule.enabled);
                    let enabled = rule.enabled;
                    st.persist_rules();
                    Ok(json!({ "ok": true, "id": id, "enabled": enabled }))
                } else {
                    Ok(json!({ "ok": false, "reason": "not_found", "id": id }))
                }
            }
            "trigger_test" => {
                let trigger = params
                    .get("trigger")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'trigger'".into()))?;
                let records = self.fire_trigger(trigger, ctx).await;
                Ok(json!({ "executed": records.len(), "records": records }))
            }
            "sync_to_phone" => {
                let rules = self.state.read().await.rules.clone();
                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::AutomationRuleSync {
                        rules: rules.clone(),
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(json!({ "synced_count": rules.len() }))
            }
            "reset_defaults" => {
                let mut st = self.state.write().await;
                st.rules = default_automation_rules();
                st.persist_rules();
                Ok(json!({ "rules": st.rules }))
            }
            "execution_log" => {
                let st = self.state.read().await;
                Ok(json!({
                    "total_executions": st.total_executions,
                    "records": st.execution_log.iter().cloned().collect::<Vec<_>>(),
                }))
            }
            _ => Err(ProtoError::Module(format!("unknown M19 action: {action}"))),
        }
    }
}

/// Build an [`AutomationRule`] forgivingly from partial UI JSON payloads with sensible defaults.
fn parse_forgiving_rule(v: &serde_json::Value) -> AutomationRule {
    let raw_id = v
        .get("id")
        .or_else(|| v.get("rule_id"))
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let id = raw_id
        .map(ToString::to_string)
        .unwrap_or_else(|| format!("rule_{}", Uuid::new_v4().simple()));
    let trigger = normalize_trigger(
        v.get("trigger")
            .and_then(|x| x.as_str())
            .unwrap_or("incoming_call"),
    );
    let action = normalize_action(
        v.get("action")
            .and_then(|x| x.as_str())
            .unwrap_or("duck_audio_and_pause_media"),
    );
    let name = v
        .get("name")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .unwrap_or_else(|| format!("{trigger} -> {action}"));
    let enabled = v.get("enabled").and_then(|x| x.as_bool()).unwrap_or(true);
    let params = v.get("params").cloned().unwrap_or_else(|| json!({}));

    AutomationRule {
        id,
        name,
        enabled,
        trigger,
        action,
        params,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evaluates_enabled_automation_rules_by_trigger() {
        let mut rules = default_automation_rules();

        let call_matches = evaluate_matching_rules(&rules, "incoming_call");
        assert_eq!(call_matches.len(), 1);
        assert_eq!(call_matches[0].action, "duck_audio_and_pause_media");

        let hangup_matches = evaluate_matching_rules(&rules, "call_ended");
        assert_eq!(hangup_matches.len(), 1);
        assert_eq!(hangup_matches[0].action, "restore_audio_and_resume_media");

        let fs_matches = evaluate_matching_rules(&rules, "fullscreen_entered");
        assert_eq!(fs_matches.len(), 1);
        assert_eq!(fs_matches[0].action, "set_phone_dnd");

        // Opt-in device_connected command rule is disabled by default.
        assert!(evaluate_matching_rules(&rules, "device_connected").is_empty());

        // Enabling it causes evaluation to match.
        if let Some(r) = rules.iter_mut().find(|r| r.id == "rule_device_connected_cmd") {
            r.enabled = true;
        }
        assert_eq!(evaluate_matching_rules(&rules, "device_connected").len(), 1);
    }

    #[test]
    fn parses_pipewire_wpctl_volume_output() {
        assert_eq!(parse_wpctl_volume("Volume: 0.75\n"), Some(0.75));
        assert_eq!(parse_wpctl_volume("Volume: 0.15 [MUTED]"), Some(0.15));
        assert_eq!(parse_wpctl_volume("unexpected"), None);
    }

    #[test]
    fn rules_persist_to_and_reload_from_json() {
        let tmp = std::env::temp_dir().join(format!("roasd_m19_test_{}.json", Uuid::new_v4()));
        let mut st = AutomationState::new(tmp.clone());
        st.rules.push(AutomationRule {
            id: "rule_custom_test".into(),
            name: "Custom Test".into(),
            enabled: true,
            trigger: "custom_event".into(),
            action: "run_command".into(),
            params: json!({ "command": "echo hi" }),
        });
        st.persist_rules();

        let reloaded = load_rules_from_disk(&tmp).expect("rules should reload");
        assert!(reloaded.iter().any(|r| r.id == "rule_custom_test"));
        let _ = std::fs::remove_file(&tmp);
    }
}
