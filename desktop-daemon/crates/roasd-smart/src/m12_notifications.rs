//! Module 12: Bidirectional DND Sync & Rich Notification Archive.
//!
//! - Synchronizes Do Not Disturb (DND) state between Fedora (GNOME `gsettings` / KDE D-Bus)
//!   and the paired Samsung Galaxy S24 FE.
//! - Maintains a 200-item ring buffer of rich notifications including Base64 thumbnail previews.
//! - Supports per-app mute filtering and desktop forwarding via `notify-send`.

use std::collections::{HashSet, VecDeque};
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError, ProtoResult,
    RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::process::Command;
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tokio::time::{interval, Duration};
use tracing::{debug, info, warn};

/// Maximum number of notifications retained in the in-memory ring buffer.
pub const ARCHIVE_CAPACITY: usize = 200;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ArchivedNotification {
    pub notif_id: String,
    pub app_name: String,
    pub package_name: String,
    pub title: String,
    pub body: String,
    pub thumbnail_b64: Option<String>,
    pub dismissed: bool,
    pub replied: bool,
    pub received_at: DateTime<Utc>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DesktopEnv {
    Gnome,
    Kde,
    Other,
}

#[derive(Debug)]
struct NotificationsState {
    enabled: bool,
    running: bool,
    dnd_enabled: bool,
    dnd_until_unix_ms: Option<i64>,
    archive: VecDeque<ArchivedNotification>,
    muted_apps: HashSet<String>,
    forwarded_count: u64,
    suppressed_count: u64,
}

impl Default for NotificationsState {
    fn default() -> Self {
        Self {
            enabled: true,
            running: false,
            dnd_enabled: false,
            dnd_until_unix_ms: None,
            archive: VecDeque::with_capacity(ARCHIVE_CAPACITY),
            muted_apps: HashSet::new(),
            forwarded_count: 0,
            suppressed_count: 0,
        }
    }
}

impl NotificationsState {
    fn is_muted(&self, package_name: &str, app_name: &str) -> bool {
        let pkg_lower = package_name.to_lowercase();
        let app_lower = app_name.to_lowercase();
        self.muted_apps.iter().any(|entry| {
            let e = entry.to_lowercase();
            e == pkg_lower || e == app_lower
        })
    }

    fn upsert_notification(&mut self, item: ArchivedNotification) {
        if let Some(existing) = self
            .archive
            .iter_mut()
            .find(|n| n.notif_id == item.notif_id)
        {
            *existing = item;
            return;
        }
        if self.archive.len() >= ARCHIVE_CAPACITY {
            self.archive.pop_back();
        }
        self.archive.push_front(item);
    }

    fn mark_dismissed(&mut self, notif_id: &str) -> bool {
        if let Some(existing) = self.archive.iter_mut().find(|n| n.notif_id == notif_id) {
            existing.dismissed = true;
            true
        } else {
            false
        }
    }
}

struct PollerHandle {
    shutdown_tx: watch::Sender<bool>,
    task: JoinHandle<()>,
}

pub struct SmartNotificationsModule {
    state: Arc<RwLock<NotificationsState>>,
    poller: Mutex<Option<PollerHandle>>,
}

impl SmartNotificationsModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(NotificationsState::default())),
            poller: Mutex::new(None),
        }
    }
}

impl Default for SmartNotificationsModule {
    fn default() -> Self {
        Self::new()
    }
}

fn detect_desktop_env() -> DesktopEnv {
    let desktop = std::env::var("XDG_CURRENT_DESKTOP")
        .unwrap_or_default()
        .to_lowercase();
    if desktop.contains("gnome") || desktop.contains("budgie") || desktop.contains("cinnamon") {
        DesktopEnv::Gnome
    } else if desktop.contains("kde") || desktop.contains("plasma") {
        DesktopEnv::Kde
    } else {
        DesktopEnv::Other
    }
}

/// Reads the Fedora host DND state from GNOME `gsettings` or KDE D-Bus.
async fn read_host_dnd() -> Option<bool> {
    match detect_desktop_env() {
        DesktopEnv::Gnome => read_gnome_dnd().await,
        DesktopEnv::Kde => read_kde_dnd().await,
        DesktopEnv::Other => {
            if let Some(v) = read_gnome_dnd().await {
                Some(v)
            } else {
                read_kde_dnd().await
            }
        }
    }
}

async fn read_gnome_dnd() -> Option<bool> {
    let output = Command::new("gsettings")
        .args(["get", "org.gnome.desktop.notifications", "show-banners"])
        .output()
        .await
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
    match stdout.as_str() {
        "false" => Some(true), // banners hidden => DND enabled
        "true" => Some(false),
        _ => None,
    }
}

async fn read_kde_dnd() -> Option<bool> {
    for bin in ["qdbus-qt6", "qdbus", "qdbus-qt5"] {
        if let Ok(output) = Command::new(bin)
            .args([
                "org.freedesktop.Notifications",
                "/org/freedesktop/Notifications",
                "org.freedesktop.DBus.Properties.Get",
                "org.freedesktop.Notifications",
                "Inhibited",
            ])
            .output()
            .await
        {
            if output.status.success() {
                let s = String::from_utf8_lossy(&output.stdout).trim().to_lowercase();
                if s == "true" {
                    return Some(true);
                } else if s == "false" {
                    return Some(false);
                }
            }
        }
    }
    None
}

/// Applies DND state onto GNOME (`gsettings`) or KDE Plasma (`qdbus` / `dbus-send`).
async fn apply_host_dnd(enabled: bool) {
    let env = detect_desktop_env();
    match env {
        DesktopEnv::Gnome => {
            let show_banners = if enabled { "false" } else { "true" };
            match Command::new("gsettings")
                .args([
                    "set",
                    "org.gnome.desktop.notifications",
                    "show-banners",
                    show_banners,
                ])
                .status()
                .await
            {
                Ok(s) if s.success() => {
                    info!(dnd = enabled, "Applied GNOME DND via gsettings");
                }
                Ok(s) => warn!(status = %s, "gsettings exited non-zero while applying DND"),
                Err(e) => debug!(error = %e, "gsettings not available for DND sync"),
            }
        }
        DesktopEnv::Kde => {
            apply_kde_dnd(enabled).await;
        }
        DesktopEnv::Other => {
            let show_banners = if enabled { "false" } else { "true" };
            let gnome_ok = Command::new("gsettings")
                .args([
                    "set",
                    "org.gnome.desktop.notifications",
                    "show-banners",
                    show_banners,
                ])
                .status()
                .await
                .map(|s| s.success())
                .unwrap_or(false);
            if !gnome_ok {
                apply_kde_dnd(enabled).await;
            }
        }
    }
}

async fn apply_kde_dnd(enabled: bool) {
    let val = if enabled { "true" } else { "false" };
    for bin in ["qdbus-qt6", "qdbus", "qdbus-qt5"] {
        if let Ok(status) = Command::new(bin)
            .args([
                "org.freedesktop.Notifications",
                "/org/freedesktop/Notifications",
                "org.freedesktop.DBus.Properties.Set",
                "org.freedesktop.Notifications",
                "Inhibited",
                val,
            ])
            .status()
            .await
        {
            if status.success() {
                info!(dnd = enabled, tool = bin, "Applied KDE DND via qdbus");
                return;
            }
        }
    }

    // Fallback to dbus-send if qdbus is unavailable
    let variant_arg = format!("variant:boolean:{val}");
    if let Err(e) = Command::new("dbus-send")
        .args([
            "--session",
            "--type=method_call",
            "--dest=org.freedesktop.Notifications",
            "/org/freedesktop/Notifications",
            "org.freedesktop.DBus.Properties.Set",
            "string:org.freedesktop.Notifications",
            "string:Inhibited",
            &variant_arg,
        ])
        .status()
        .await
    {
        debug!(error = %e, "dbus-send failed to apply KDE DND");
    }
}

/// Forwards an incoming Android notification to the Fedora desktop via `notify-send`.
async fn forward_desktop_notification(app_name: &str, title: &str, body: &str) {
    let summary = if title.is_empty() {
        app_name.to_string()
    } else {
        format!("[{app_name}] {title}")
    };
    let result = Command::new("notify-send")
        .arg("--app-name")
        .arg("Roasd-Mobile")
        .arg("--urgency=normal")
        .arg(&summary)
        .arg(body)
        .status()
        .await;
    if let Err(e) = result {
        debug!(error = %e, "notify-send unavailable while forwarding notification");
    }
}

#[async_trait]
impl RoasdModule for SmartNotificationsModule {
    fn id(&self) -> ModuleId {
        ModuleId::M12SmartNotifications
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        {
            let mut st = self.state.write().await;
            st.running = true;
            if let Some(host_dnd) = read_host_dnd().await {
                st.dnd_enabled = host_dnd;
            }
        }

        let mut poller_guard = self.poller.lock().await;
        if let Some(prev) = poller_guard.take() {
            let _ = prev.shutdown_tx.send(true);
            prev.task.abort();
        }

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state = Arc::clone(&self.state);
        let task = tokio::spawn(async move {
            let mut tick = interval(Duration::from_secs(5));
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = tick.tick() => {
                        if let Some(host_dnd) = read_host_dnd().await {
                            let changed = {
                                let mut st = state.write().await;
                                if st.running && st.dnd_enabled != host_dnd {
                                    st.dnd_enabled = host_dnd;
                                    if !host_dnd {
                                        st.dnd_until_unix_ms = None;
                                    }
                                    true
                                } else {
                                    false
                                }
                            };
                            if changed {
                                info!(dnd = host_dnd, "Fedora host DND changed; syncing to S24 FE");
                                let env = Envelope::new(
                                    ModuleId::M12SmartNotifications,
                                    ctx.local_device.device_id.clone(),
                                    Payload::DndState {
                                        enabled: host_dnd,
                                        until_unix_ms: None,
                                    },
                                );
                                let _ = ctx.outbound_tx.send(env);
                            }
                        }
                    }
                }
            }
        });

        *poller_guard = Some(PollerHandle { shutdown_tx, task });
        info!("M12 SmartNotificationsModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        if let Some(handle) = self.poller.lock().await.take() {
            let _ = handle.shutdown_tx.send(true);
            handle.task.abort();
        }
        self.state.write().await.running = false;
        info!("M12 SmartNotificationsModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        _ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::DndState {
                enabled,
                until_unix_ms,
            } => {
                {
                    let mut st = self.state.write().await;
                    st.dnd_enabled = *enabled;
                    st.dnd_until_unix_ms = *until_unix_ms;
                }
                apply_host_dnd(*enabled).await;
                info!(dnd = *enabled, "Synced DND state from S24 FE to Fedora");
                Ok(None)
            }
            Payload::NotificationEvent {
                notif_id,
                app_name,
                package_name,
                title,
                body,
                thumbnail_b64,
                dismissed,
            } => {
                if *dismissed {
                    self.state.write().await.mark_dismissed(notif_id);
                    return Ok(None);
                }

                let should_forward = {
                    let mut st = self.state.write().await;
                    let muted = st.is_muted(package_name, app_name);
                    let dnd = st.dnd_enabled;
                    st.upsert_notification(ArchivedNotification {
                        notif_id: notif_id.clone(),
                        app_name: app_name.clone(),
                        package_name: package_name.clone(),
                        title: title.clone(),
                        body: body.clone(),
                        thumbnail_b64: thumbnail_b64.clone(),
                        dismissed: false,
                        replied: false,
                        received_at: Utc::now(),
                    });

                    if muted || dnd || !st.enabled {
                        st.suppressed_count += 1;
                        false
                    } else {
                        st.forwarded_count += 1;
                        true
                    }
                };

                if should_forward {
                    forward_desktop_notification(app_name, title, body).await;
                }
                Ok(None)
            }
            Payload::NotificationReply {
                notif_id,
                reply_text,
            } => {
                let mut st = self.state.write().await;
                if let Some(item) = st.archive.iter_mut().find(|n| n.notif_id == *notif_id) {
                    item.replied = true;
                }
                debug!(notif_id = %notif_id, len = reply_text.len(), "Recorded notification reply");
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
        let recent: Vec<ArchivedNotification> = st.archive.iter().take(20).cloned().collect();
        let muted: Vec<String> = st.muted_apps.iter().cloned().collect();
        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state,
            enabled: st.enabled,
            summary: format!(
                "DND: {} | Archive: {}/{} | Muted apps: {}",
                if st.dnd_enabled { "ON" } else { "OFF" },
                st.archive.len(),
                ARCHIVE_CAPACITY,
                st.muted_apps.len()
            ),
            metrics: json!({
                "dnd_enabled": st.dnd_enabled,
                "dnd_until_unix_ms": st.dnd_until_unix_ms,
                "archive_count": st.archive.len(),
                "archive_capacity": ARCHIVE_CAPACITY,
                "muted_apps": muted,
                "forwarded_count": st.forwarded_count,
                "suppressed_count": st.suppressed_count,
                "recent_notifications": recent,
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
            "set_dnd" => {
                let enabled = params
                    .get("enabled")
                    .and_then(|v| v.as_bool())
                    .ok_or_else(|| ProtoError::Module("missing boolean 'enabled'".into()))?;
                let until_unix_ms = params.get("until_unix_ms").and_then(|v| v.as_i64());

                {
                    let mut st = self.state.write().await;
                    st.dnd_enabled = enabled;
                    st.dnd_until_unix_ms = until_unix_ms;
                }
                apply_host_dnd(enabled).await;

                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::DndState {
                        enabled,
                        until_unix_ms,
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(json!({ "dnd_enabled": enabled, "until_unix_ms": until_unix_ms }))
            }
            "get_archive" => {
                let limit = params
                    .get("limit")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(50) as usize;
                let include_dismissed = params
                    .get("include_dismissed")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(true);
                let st = self.state.read().await;
                let items: Vec<ArchivedNotification> = st
                    .archive
                    .iter()
                    .filter(|n| include_dismissed || !n.dismissed)
                    .take(limit)
                    .cloned()
                    .collect();
                Ok(json!({ "items": items, "total": st.archive.len() }))
            }
            "dismiss" => {
                let notif_id = params
                    .get("notif_id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'notif_id'".into()))?
                    .to_string();
                let found = {
                    let mut st = self.state.write().await;
                    let existed = st.mark_dismissed(&notif_id);
                    let meta = st
                        .archive
                        .iter()
                        .find(|n| n.notif_id == notif_id)
                        .map(|n| (n.app_name.clone(), n.package_name.clone()));
                    (existed, meta)
                };
                let (app_name, package_name) = found.1.unwrap_or_default();
                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::NotificationEvent {
                        notif_id: notif_id.clone(),
                        app_name,
                        package_name,
                        title: String::new(),
                        body: String::new(),
                        thumbnail_b64: None,
                        dismissed: true,
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(json!({ "dismissed": true, "existed": found.0, "notif_id": notif_id }))
            }
            "reply" => {
                let notif_id = params
                    .get("notif_id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'notif_id'".into()))?
                    .to_string();
                let reply_text = params
                    .get("reply_text")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'reply_text'".into()))?
                    .to_string();

                {
                    let mut st = self.state.write().await;
                    if let Some(item) = st.archive.iter_mut().find(|n| n.notif_id == notif_id) {
                        item.replied = true;
                    }
                }
                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::NotificationReply {
                        notif_id: notif_id.clone(),
                        reply_text,
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(json!({ "sent": true, "notif_id": notif_id }))
            }
            "mute_app" => {
                let target = params
                    .get("package_name")
                    .or_else(|| params.get("app"))
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'package_name' or 'app'".into()))?
                    .trim()
                    .to_string();
                if target.is_empty() {
                    return Err(ProtoError::Module("mute target cannot be empty".into()));
                }
                let mut st = self.state.write().await;
                st.muted_apps.insert(target.clone());
                let muted: Vec<String> = st.muted_apps.iter().cloned().collect();
                Ok(json!({ "muted": target, "muted_apps": muted }))
            }
            "unmute_app" => {
                let target = params
                    .get("package_name")
                    .or_else(|| params.get("app"))
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'package_name' or 'app'".into()))?
                    .trim()
                    .to_string();
                let mut st = self.state.write().await;
                let removed = st.muted_apps.remove(&target);
                let muted: Vec<String> = st.muted_apps.iter().cloned().collect();
                Ok(json!({ "removed": removed, "muted_apps": muted }))
            }
            "list_muted" => {
                let st = self.state.read().await;
                let muted: Vec<String> = st.muted_apps.iter().cloned().collect();
                Ok(json!({ "muted_apps": muted }))
            }
            "clear_archive" => {
                let mut st = self.state.write().await;
                let cleared = st.archive.len();
                st.archive.clear();
                Ok(json!({ "cleared": cleared }))
            }
            _ => Err(ProtoError::Module(format!("unknown M12 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn archive_ring_buffer_caps_at_200_items() {
        let mut st = NotificationsState::default();
        for i in 0..250 {
            st.upsert_notification(ArchivedNotification {
                notif_id: format!("n-{i}"),
                app_name: "Messages".into(),
                package_name: "com.samsung.android.messaging".into(),
                title: format!("Title {i}"),
                body: "Body".into(),
                thumbnail_b64: Some("iVBORw0KGgo=".into()),
                dismissed: false,
                replied: false,
                received_at: Utc::now(),
            });
        }
        assert_eq!(st.archive.len(), ARCHIVE_CAPACITY);
        assert_eq!(st.archive.front().unwrap().notif_id, "n-249");
        assert_eq!(st.archive.back().unwrap().notif_id, "n-50");
    }

    #[test]
    fn mute_filter_matches_package_and_app_case_insensitively() {
        let mut st = NotificationsState::default();
        st.muted_apps.insert("com.noisy.game".into());
        st.muted_apps.insert("PromoApp".into());

        assert!(st.is_muted("com.noisy.game", "Noisy Game"));
        assert!(st.is_muted("com.other.pkg", "promoapp"));
        assert!(!st.is_muted("com.whatsapp", "WhatsApp"));
    }
}
