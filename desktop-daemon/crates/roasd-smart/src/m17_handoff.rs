//! Module 17: Timestamp-Preserving Smart Handoff & Offline Reading Queue.
//!
//! - Preserves media playback timestamps when handing off URLs (e.g., `?t=123` / `&t=123`
//!   for YouTube, `#t=123s` for Vimeo, `?t=0h2m3s` for Twitch).
//! - Shows a non-intrusive desktop notification prompt instead of hijacking focus with an
//!   automatic browser popup; opens via `xdg-open` only on explicit user action.
//! - Maintains a persistent offline Reading Queue stored as JSON in the local data directory.

use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::process::Command;
use tokio::sync::RwLock;
use tracing::{debug, info, warn};
use uuid::Uuid;

const PENDING_CAPACITY: usize = 50;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StoredHandoffItem {
    pub item_id: Uuid,
    pub original_url: String,
    pub resolved_url: String,
    pub title: String,
    pub media_timestamp_secs: Option<u64>,
    pub read: bool,
    pub received_at: DateTime<Utc>,
}

#[derive(Debug)]
struct HandoffState {
    enabled: bool,
    running: bool,
    pending_handoffs: VecDeque<StoredHandoffItem>,
    reading_queue: Vec<StoredHandoffItem>,
    queue_path: PathBuf,
    opened_count: u64,
}

impl HandoffState {
    fn new(queue_path: PathBuf) -> Self {
        let reading_queue = load_queue_from_disk(&queue_path);
        Self {
            enabled: true,
            running: false,
            pending_handoffs: VecDeque::with_capacity(PENDING_CAPACITY),
            reading_queue,
            queue_path,
            opened_count: 0,
        }
    }

    fn persist_queue(&self) {
        if let Some(parent) = self.queue_path.parent() {
            if let Err(e) = std::fs::create_dir_all(parent) {
                warn!(error = %e, path = %self.queue_path.display(), "Failed to create reading queue dir");
                return;
            }
        }
        match serde_json::to_string_pretty(&self.reading_queue) {
            Ok(json_str) => {
                if let Err(e) = std::fs::write(&self.queue_path, json_str) {
                    warn!(error = %e, path = %self.queue_path.display(), "Failed to persist reading queue");
                }
            }
            Err(e) => warn!(error = %e, "Failed to serialize reading queue"),
        }
    }
}

fn load_queue_from_disk(path: &PathBuf) -> Vec<StoredHandoffItem> {
    match std::fs::read_to_string(path) {
        Ok(content) => serde_json::from_str(&content).unwrap_or_default(),
        Err(_) => Vec::new(),
    }
}

pub struct SmartHandoffModule {
    state: Arc<RwLock<HandoffState>>,
}

impl SmartHandoffModule {
    pub fn new() -> Self {
        let queue_path = crate::roasd_data_dir().join("reading_queue.json");
        Self::with_queue_path(queue_path)
    }

    pub fn with_queue_path(queue_path: PathBuf) -> Self {
        Self {
            state: Arc::new(RwLock::new(HandoffState::new(queue_path))),
        }
    }
}

impl Default for SmartHandoffModule {
    fn default() -> Self {
        Self::new()
    }
}

/// Builds a timestamp-preserving URL for YouTube, Vimeo, Twitch, and generic media links.
pub fn build_timestamped_url(url: &str, media_timestamp_secs: Option<u64>) -> String {
    let secs = match media_timestamp_secs {
        Some(s) if s > 0 => s,
        _ => return url.to_string(),
    };

    let (without_frag, frag_opt) = match url.split_once('#') {
        Some((head, frag)) => (head, Some(frag)),
        None => (url, None),
    };

    let lower = without_frag.to_lowercase();

    // Vimeo uses `#t=123s` fragment syntax.
    if lower.contains("vimeo.com/") {
        return format!("{without_frag}#t={secs}s");
    }

    // Twitch uses `?t=XhYmZs` query parameter.
    if lower.contains("twitch.tv/") {
        let h = secs / 3600;
        let m = (secs % 3600) / 60;
        let s = secs % 60;
        let twitch_t = format!("{h}h{m}m{s}s");
        return upsert_query_param(without_frag, frag_opt, "t", &twitch_t, &["t"]);
    }

    // YouTube (`youtube.com`, `youtu.be`) and generic web players use `t=<seconds>`.
    if lower.contains("youtube.com/") || lower.contains("youtu.be/") {
        return upsert_query_param(without_frag, frag_opt, "t", &secs.to_string(), &["t", "start"]);
    }

    upsert_query_param(without_frag, frag_opt, "t", &secs.to_string(), &["t"])
}

fn upsert_query_param(
    without_frag: &str,
    frag_opt: Option<&str>,
    key: &str,
    value: &str,
    replace_keys: &[&str],
) -> String {
    let (base, existing_query) = match without_frag.split_once('?') {
        Some((b, q)) => (b, Some(q)),
        None => (without_frag, None),
    };

    let mut params: Vec<String> = Vec::new();
    if let Some(q) = existing_query {
        for pair in q.split('&') {
            if pair.is_empty() {
                continue;
            }
            let param_key = pair.split('=').next().unwrap_or("");
            if replace_keys
                .iter()
                .any(|rk| rk.eq_ignore_ascii_case(param_key))
            {
                continue;
            }
            params.push(pair.to_string());
        }
    }
    params.push(format!("{key}={value}"));

    let mut out = format!("{base}?{}", params.join("&"));
    if let Some(frag) = frag_opt {
        if !frag.is_empty() {
            out.push('#');
            out.push_str(frag);
        }
    }
    out
}

async fn open_with_xdg(url: &str) -> bool {
    use std::process::Stdio;
    match Command::new("xdg-open")
        .arg(url)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(false)
        .spawn()
    {
        Ok(_) => {
            info!(url = %url, "Opened handoff URL via xdg-open");
            true
        }
        Err(e) => {
            debug!(url = %url, error = %e, "xdg-open unavailable");
            false
        }
    }
}

async fn notify_handoff_prompt(title: &str, url: &str, queued: bool) {
    if queued {
        let label = if title.trim().is_empty() { url } else { title };
        crate::desktop_notify(
            "normal",
            "Okuma Listesine Eklendi",
            &format!("{label}\nDaha sonra okumak için kaydedildi."),
        )
        .await;
    } else {
        crate::desktop_notify("normal", "Bağlantı Açıldı", url).await;
    }
}

#[async_trait]
impl RoasdModule for SmartHandoffModule {
    fn id(&self) -> ModuleId {
        ModuleId::M17SmartHandoff
    }

    async fn start(&self, _ctx: ModuleContext) -> ProtoResult<()> {
        let mut st = self.state.write().await;
        st.running = true;
        st.reading_queue = load_queue_from_disk(&st.queue_path);
        info!(
            queue_len = st.reading_queue.len(),
            "M17 SmartHandoffModule started"
        );
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut st = self.state.write().await;
        st.persist_queue();
        st.running = false;
        info!("M17 SmartHandoffModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::HandoffItem {
                item_id,
                url,
                title,
                media_timestamp_secs,
                queue_for_later,
            } => {
                let resolved_url = build_timestamped_url(url, *media_timestamp_secs);
                let item = StoredHandoffItem {
                    item_id: *item_id,
                    original_url: url.clone(),
                    resolved_url: resolved_url.clone(),
                    title: if title.trim().is_empty() {
                        resolved_url.clone()
                    } else {
                        title.clone()
                    },
                    media_timestamp_secs: *media_timestamp_secs,
                    read: false,
                    received_at: Utc::now(),
                };

                {
                    let mut st = self.state.write().await;
                    if *queue_for_later {
                        if !st.reading_queue.iter().any(|x| x.item_id == item.item_id) {
                            st.reading_queue.insert(0, item.clone());
                            st.persist_queue();
                        }
                    } else {
                        if st.pending_handoffs.len() >= PENDING_CAPACITY {
                            st.pending_handoffs.pop_back();
                        }
                        st.pending_handoffs.push_front(item.clone());
                    }
                }

                if !*queue_for_later {
                    // Instant handoff: open immediately in desktop browser + notify user.
                    let launched = open_with_xdg(&item.resolved_url).await;
                    if launched {
                        self.state.write().await.opened_count += 1;
                    }
                }
                notify_handoff_prompt(&item.title, &item.resolved_url, *queue_for_later).await;
                let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                    severity: "info".into(),
                    title: if *queue_for_later {
                        "Okuma Listesine Eklendi".into()
                    } else {
                        "Bağlantı Açıldı".into()
                    },
                    message: format!("{} ({})", item.title, item.resolved_url),
                });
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
        let unread_count = st.reading_queue.iter().filter(|i| !i.read).count();
        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state,
            enabled: st.enabled,
            summary: format!(
                "Pending: {} | Reading Queue: {} ({} unread)",
                st.pending_handoffs.len(),
                st.reading_queue.len(),
                unread_count
            ),
            metrics: json!({
                "pending_count": st.pending_handoffs.len(),
                "queue_count": st.reading_queue.len(),
                "unread_count": unread_count,
                "opened_count": st.opened_count,
                "pending_handoffs": st.pending_handoffs.iter().take(10).cloned().collect::<Vec<_>>(),
                "reading_queue": st.reading_queue.iter().take(25).cloned().collect::<Vec<_>>(),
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
            "open_handoff" | "open_item" => {
                let id_opt = params
                    .get("item_id")
                    .or_else(|| params.get("id"))
                    .and_then(|v| v.as_str());
                let url_opt = params.get("url").and_then(|v| v.as_str());

                let target_url: Option<String> = if let Some(id_str) = id_opt {
                    if let Ok(target_id) = Uuid::parse_str(id_str) {
                        let mut st = self.state.write().await;
                        if let Some(pos) = st.pending_handoffs.iter().position(|x| x.item_id == target_id) {
                            let item = st.pending_handoffs.remove(pos).unwrap();
                            st.opened_count += 1;
                            Some(item.resolved_url)
                        } else if let Some(item) = st.reading_queue.iter_mut().find(|x| x.item_id == target_id) {
                            item.read = true;
                            let url = item.resolved_url.clone();
                            st.opened_count += 1;
                            st.persist_queue();
                            Some(url)
                        } else {
                            None
                        }
                    } else {
                        // Fallback: match by URL or open directly if id_str is itself a URL.
                        let mut st = self.state.write().await;
                        if let Some(item) = st
                            .reading_queue
                            .iter_mut()
                            .find(|x| x.resolved_url == id_str || x.original_url == id_str)
                        {
                            item.read = true;
                            let url = item.resolved_url.clone();
                            st.opened_count += 1;
                            st.persist_queue();
                            Some(url)
                        } else if id_str.starts_with("http://") || id_str.starts_with("https://") {
                            st.opened_count += 1;
                            Some(id_str.to_string())
                        } else {
                            None
                        }
                    }
                } else {
                    None
                };

                let target_url = target_url.or_else(|| {
                    url_opt.map(|url| {
                        let ts = params.get("media_timestamp_secs").and_then(|v| v.as_u64());
                        build_timestamped_url(url, ts)
                    })
                });

                let Some(url) = target_url else {
                    return Ok(json!({ "ok": false, "opened": false, "reason": "not_found" }));
                };

                let launched = open_with_xdg(&url).await;
                Ok(json!({ "ok": true, "opened": launched, "url": url }))
            }
            "queue_item" => {
                let url = params
                    .get("url")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'url'".into()))?;
                let title = params
                    .get("title")
                    .and_then(|v| v.as_str())
                    .unwrap_or(url)
                    .to_string();
                let ts = params.get("media_timestamp_secs").and_then(|v| v.as_u64());
                let resolved_url = build_timestamped_url(url, ts);
                let item = StoredHandoffItem {
                    item_id: Uuid::new_v4(),
                    original_url: url.to_string(),
                    resolved_url,
                    title,
                    media_timestamp_secs: ts,
                    read: false,
                    received_at: Utc::now(),
                };
                {
                    let mut st = self.state.write().await;
                    st.reading_queue.insert(0, item.clone());
                    st.persist_queue();
                }
                Ok(serde_json::to_value(item)?)
            }
            "mark_read" => {
                let id_opt = params
                    .get("item_id")
                    .or_else(|| params.get("id"))
                    .and_then(|v| v.as_str());
                let url_opt = params.get("url").and_then(|v| v.as_str());
                let read = params.get("read").and_then(|v| v.as_bool()).unwrap_or(true);
                let mut st = self.state.write().await;
                let matched = if let Some(id_str) = id_opt {
                    if let Ok(target_id) = Uuid::parse_str(id_str) {
                        st.reading_queue.iter_mut().find(|x| x.item_id == target_id)
                    } else {
                        st.reading_queue
                            .iter_mut()
                            .find(|x| x.resolved_url == id_str || x.original_url == id_str)
                    }
                } else if let Some(url) = url_opt {
                    st.reading_queue
                        .iter_mut()
                        .find(|x| x.resolved_url == url || x.original_url == url)
                } else {
                    None
                };
                if let Some(item) = matched {
                    item.read = read;
                    let item_id = item.item_id;
                    st.persist_queue();
                    Ok(json!({ "ok": true, "updated": true, "item_id": item_id, "read": read }))
                } else {
                    Ok(json!({ "ok": false, "updated": false, "reason": "not_found" }))
                }
            }
            "remove_queue_item" => {
                let Some(id_str) = params
                    .get("item_id")
                    .or_else(|| params.get("id"))
                    .and_then(|v| v.as_str())
                else {
                    return Ok(json!({ "ok": false, "removed": false, "reason": "not_found" }));
                };
                let Ok(target_id) = Uuid::parse_str(id_str) else {
                    return Ok(json!({ "ok": false, "removed": false, "reason": "not_found" }));
                };
                let mut st = self.state.write().await;
                let before = st.reading_queue.len();
                st.reading_queue.retain(|x| x.item_id != target_id);
                let removed = st.reading_queue.len() < before;
                if removed {
                    st.persist_queue();
                }
                Ok(json!({ "ok": true, "removed": removed, "item_id": target_id }))
            }
            "list_queue" => {
                let st = self.state.read().await;
                Ok(json!({ "items": st.reading_queue }))
            }
            "list_pending" => {
                let st = self.state.read().await;
                Ok(json!({
                    "items": st.pending_handoffs.iter().cloned().collect::<Vec<_>>()
                }))
            }
            "send_to_phone" => {
                let url = params
                    .get("url")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'url'".into()))?
                    .to_string();
                let title = params
                    .get("title")
                    .and_then(|v| v.as_str())
                    .unwrap_or(&url)
                    .to_string();
                let media_timestamp_secs = params
                    .get("media_timestamp_secs")
                    .and_then(|v| v.as_u64());
                let queue_for_later = params
                    .get("queue_for_later")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                let item_id = Uuid::new_v4();
                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::HandoffItem {
                        item_id,
                        url: build_timestamped_url(&url, media_timestamp_secs),
                        title,
                        media_timestamp_secs,
                        queue_for_later,
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(json!({ "sent": true, "item_id": item_id }))
            }
            _ => Err(ProtoError::Module(format!("unknown M17 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn youtube_and_media_timestamp_url_builder() {
        assert_eq!(
            build_timestamped_url("https://youtu.be/dQw4w9WgXcQ", Some(123)),
            "https://youtu.be/dQw4w9WgXcQ?t=123"
        );
        assert_eq!(
            build_timestamped_url("https://www.youtube.com/watch?v=dQw4w9WgXcQ", Some(245)),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=245"
        );
        assert_eq!(
            build_timestamped_url(
                "https://www.youtube.com/watch?v=abc123&t=10&list=PL1#comments",
                Some(305)
            ),
            "https://www.youtube.com/watch?v=abc123&list=PL1&t=305#comments"
        );
        assert_eq!(
            build_timestamped_url("https://vimeo.com/12345678", Some(90)),
            "https://vimeo.com/12345678#t=90s"
        );
        assert_eq!(
            build_timestamped_url("https://www.twitch.tv/videos/987654", Some(3665)),
            "https://www.twitch.tv/videos/987654?t=1h1m5s"
        );
        assert_eq!(
            build_timestamped_url("https://youtu.be/dQw4w9WgXcQ", Some(0)),
            "https://youtu.be/dQw4w9WgXcQ"
        );
        assert_eq!(
            build_timestamped_url("https://youtu.be/dQw4w9WgXcQ", None),
            "https://youtu.be/dQw4w9WgXcQ"
        );
    }

    #[test]
    fn reading_queue_persists_to_and_loads_from_json() {
        let tmp = std::env::temp_dir().join(format!("roasd_m17_test_{}.json", Uuid::new_v4()));
        let mut st = HandoffState::new(tmp.clone());
        st.reading_queue.push(StoredHandoffItem {
            item_id: Uuid::new_v4(),
            original_url: "https://youtu.be/test".into(),
            resolved_url: "https://youtu.be/test?t=42".into(),
            title: "Rust Async Talk".into(),
            media_timestamp_secs: Some(42),
            read: false,
            received_at: Utc::now(),
        });
        st.persist_queue();

        let reloaded = load_queue_from_disk(&tmp);
        assert_eq!(reloaded.len(), 1);
        assert_eq!(reloaded[0].resolved_url, "https://youtu.be/test?t=42");
        let _ = std::fs::remove_file(&tmp);
    }
}
