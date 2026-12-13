//! Module M05: Smart Rich Clipboard & Privacy Filter — text + PNG/JPEG images,
//! 20-entry local ring-buffer history, Wayland `wl-copy`/`wl-paste` (and X11 `xclip` fallback),
//! and privacy filtering blocking Android `EXTRA_IS_SENSITIVE`, password managers, and secret patterns.

use std::collections::{HashMap, VecDeque};
use std::process::Stdio;
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use async_trait::async_trait;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chrono::{DateTime, Utc};
use regex::Regex;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt;
use tokio::process::Command;
use tokio::sync::{Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};
use uuid::Uuid;

pub const MAX_HISTORY_ENTRIES: usize = 20;
const MAX_CLIPBOARD_IMAGE_BYTES: usize = 10 * 1024 * 1024; // 10 MiB
const POLL_INTERVAL_MS: u64 = 800;

const BLOCKED_PASSWORD_APPS: &[&str] = &[
    "keepassxc",
    "keepass",
    "keepassdx",
    "bitwarden",
    "1password",
    "onepassword",
    "enpass",
    "dashlane",
    "lastpass",
    "protonpass",
    "proton-pass",
    "nordpass",
    "vaultwarden",
    "gnome-keyring",
    "kwallet",
    "seahorse",
    "samsungpass",
    "samsung.android.samsungpass",
    "gopass",
    "keychain",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ClipboardBackend {
    Wayland,
    X11,
    Unavailable,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "decision", rename_all = "snake_case")]
pub enum PrivacyDecision {
    Allow,
    Block { reason: String },
}

impl PrivacyDecision {
    pub fn is_blocked(&self) -> bool {
        matches!(self, Self::Block { .. })
    }
}

/// Evaluates clipboard payloads to stop passwords, API keys, private keys, and Android
/// `EXTRA_IS_SENSITIVE` items from crossing the network or leaking into history.
#[derive(Debug, Clone)]
pub struct PrivacyFilter {
    pub enabled: bool,
    pub extra_blocked_apps: Vec<String>,
}

impl Default for PrivacyFilter {
    fn default() -> Self {
        Self::new()
    }
}

impl PrivacyFilter {
    pub fn new() -> Self {
        Self {
            enabled: true,
            extra_blocked_apps: Vec::new(),
        }
    }

    pub fn evaluate(
        &self,
        sensitive_flag: bool,
        source_app: Option<&str>,
        text: Option<&str>,
    ) -> PrivacyDecision {
        // Android EXTRA_IS_SENSITIVE is always respected regardless of heuristic toggle.
        if sensitive_flag {
            return PrivacyDecision::Block {
                reason: "Android EXTRA_IS_SENSITIVE flag set".to_string(),
            };
        }

        if !self.enabled {
            return PrivacyDecision::Allow;
        }

        if let Some(app) = source_app {
            let lowered = app.to_ascii_lowercase();
            for blocked in BLOCKED_PASSWORD_APPS {
                if lowered.contains(blocked) {
                    return PrivacyDecision::Block {
                        reason: format!("blocked password manager source app '{}'", app),
                    };
                }
            }
            for blocked in &self.extra_blocked_apps {
                let b = blocked.to_ascii_lowercase();
                if !b.is_empty() && lowered.contains(&b) {
                    return PrivacyDecision::Block {
                        reason: format!("blocked custom source app '{}'", app),
                    };
                }
            }
        }

        if let Some(content) = text {
            let trimmed = content.trim();
            if trimmed.is_empty() {
                return PrivacyDecision::Allow;
            }

            for (label, re) in secret_patterns() {
                if re.is_match(trimmed) {
                    return PrivacyDecision::Block {
                        reason: format!("matched secret pattern: {}", label),
                    };
                }
            }

            if looks_like_high_entropy_password(trimmed) {
                return PrivacyDecision::Block {
                    reason: "detected high-entropy password token".to_string(),
                };
            }
        }

        PrivacyDecision::Allow
    }
}

fn secret_patterns() -> &'static Vec<(&'static str, Regex)> {
    static PATTERNS: OnceLock<Vec<(&'static str, Regex)>> = OnceLock::new();
    PATTERNS.get_or_init(|| {
        let defs: &[(&str, &str)] = &[
            (
                "pem_private_key",
                r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----",
            ),
            ("aws_access_key", r"\bAKIA[0-9A-Z]{16}\b"),
            (
                "github_token",
                r"\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{22,})\b",
            ),
            (
                "api_secret_key",
                r"\b(?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{20,}|sk_(?:live|test)_[A-Za-z0-9]{16,})\b",
            ),
            ("slack_token", r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b"),
            ("google_api_key", r"\bAIza[0-9A-Za-z\-_]{35}\b"),
            (
                "jwt_token",
                r"\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b",
            ),
            (
                "credential_assignment",
                r"(?i)\b(?:password|passwd|pwd|secret_key|api_key|apikey|access_token|auth_token|private_key)\s*[:=]\s*\S{6,}",
            ),
            (
                "database_uri_credentials",
                r"(?i)\b(?:postgres|postgresql|mysql|mongodb(?:\+srv)?|redis|amqp)://[^:\s/@]+:[^@\s/]+@",
            ),
        ];
        defs.iter()
            .filter_map(|(name, pat)| Regex::new(pat).ok().map(|re| (*name, re)))
            .collect()
    })
}

fn looks_like_high_entropy_password(token: &str) -> bool {
    let char_count = token.chars().count();
    if !(12..=128).contains(&char_count) {
        return false;
    }
    if token.chars().any(char::is_whitespace) {
        return false;
    }

    // Exclude URLs, file paths, UUIDs, and standard hex digests to prevent false positives.
    let lower = token.to_ascii_lowercase();
    if lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("dav://")
        || lower.starts_with("file://")
        || lower.starts_with("ssh://")
        || token.starts_with('/')
        || token.starts_with("~/")
    {
        return false;
    }
    if Uuid::parse_str(token).is_ok() {
        return false;
    }
    if matches!(token.len(), 32 | 40 | 64 | 128) && token.bytes().all(|b| b.is_ascii_hexdigit()) {
        return false;
    }

    let has_upper = token.chars().any(|c| c.is_ascii_uppercase());
    let has_lower = token.chars().any(|c| c.is_ascii_lowercase());
    let has_digit = token.chars().any(|c| c.is_ascii_digit());
    let has_symbol = token
        .chars()
        .any(|c| c.is_ascii_punctuation() && !matches!(c, '/' | '\\'));

    let classes = [has_upper, has_lower, has_digit, has_symbol]
        .iter()
        .filter(|&&b| b)
        .count();

    if classes < 3 || !has_symbol {
        return false;
    }

    shannon_entropy(token) >= 3.5
}

fn shannon_entropy(s: &str) -> f64 {
    let mut freq: HashMap<char, usize> = HashMap::new();
    let mut total = 0usize;
    for ch in s.chars() {
        *freq.entry(ch).or_insert(0) += 1;
        total += 1;
    }
    if total == 0 {
        return 0.0;
    }
    let total_f = total as f64;
    freq.values().fold(0.0, |acc, &count| {
        let p = count as f64 / total_f;
        acc - p * p.log2()
    })
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClipboardHistoryEntry {
    pub entry_id: Uuid,
    pub mime_type: String,
    pub text: Option<String>,
    pub image_b64: Option<String>,
    pub preview: String,
    pub source_device: String,
    pub source_app: Option<String>,
    pub sensitive: bool,
    pub blocked_reason: Option<String>,
    pub content_hash: String,
    pub created_at: DateTime<Utc>,
}

struct ClipboardInner {
    state: ModuleState,
    enabled: bool,
    backend: ClipboardBackend,
    enable_system_monitor: bool,
    filter: PrivacyFilter,
    history: VecDeque<ClipboardHistoryEntry>,
    last_synced_hash: Option<String>,
    synced_count: u64,
    blocked_count: u64,
}

pub struct SmartClipboardModule {
    inner: Arc<RwLock<ClipboardInner>>,
    monitor_task: Arc<Mutex<Option<JoinHandle<()>>>>,
}

impl Default for SmartClipboardModule {
    fn default() -> Self {
        Self::new()
    }
}

impl SmartClipboardModule {
    pub fn new() -> Self {
        Self::with_system_monitor(true)
    }

    pub fn with_system_monitor(enable_system_monitor: bool) -> Self {
        Self {
            inner: Arc::new(RwLock::new(ClipboardInner {
                state: ModuleState::Inactive,
                enabled: true,
                backend: ClipboardBackend::Unavailable,
                enable_system_monitor,
                filter: PrivacyFilter::new(),
                history: VecDeque::with_capacity(MAX_HISTORY_ENTRIES),
                last_synced_hash: None,
                synced_count: 0,
                blocked_count: 0,
            })),
            monitor_task: Arc::new(Mutex::new(None)),
        }
    }

    pub async fn history_snapshot(&self) -> Vec<ClipboardHistoryEntry> {
        self.inner.read().await.history.iter().cloned().collect()
    }

    /// Evaluates an outbound/local clipboard item, updates ring buffer, and broadcasts if safe.
    pub async fn ingest_local_item(
        &self,
        mime_type: String,
        text: Option<String>,
        image_b64: Option<String>,
        sensitive: bool,
        source_app: Option<String>,
        ctx: &ModuleContext,
    ) -> ProtoResult<(PrivacyDecision, ClipboardHistoryEntry)> {
        let decision = {
            let guard = self.inner.read().await;
            guard
                .filter
                .evaluate(sensitive, source_app.as_deref(), text.as_deref())
        };

        let entry_id = Uuid::new_v4();
        let now = Utc::now();

        match decision.clone() {
            PrivacyDecision::Block { reason } => {
                let redacted_hash = compute_content_hash(entry_id.as_bytes());
                let entry = ClipboardHistoryEntry {
                    entry_id,
                    mime_type,
                    text: None,
                    image_b64: None,
                    preview: "•••••••• (blocked by privacy filter)".to_string(),
                    source_device: ctx.local_device.device_id.clone(),
                    source_app,
                    sensitive: true,
                    blocked_reason: Some(reason),
                    content_hash: redacted_hash,
                    created_at: now,
                };
                {
                    let mut guard = self.inner.write().await;
                    guard.blocked_count += 1;
                    push_ring_entry(&mut guard.history, entry.clone());
                }
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok((decision, entry))
            }
            PrivacyDecision::Allow => {
                let raw_bytes = decode_clipboard_bytes(text.as_deref(), image_b64.as_deref())?;
                let content_hash = compute_content_hash(&raw_bytes);
                let preview = build_preview(&mime_type, text.as_deref(), raw_bytes.len());

                let entry = ClipboardHistoryEntry {
                    entry_id,
                    mime_type: mime_type.clone(),
                    text: text.clone(),
                    image_b64: image_b64.clone(),
                    preview,
                    source_device: ctx.local_device.device_id.clone(),
                    source_app: source_app.clone(),
                    sensitive: false,
                    blocked_reason: None,
                    content_hash: content_hash.clone(),
                    created_at: now,
                };

                let backend = {
                    let mut guard = self.inner.write().await;
                    guard.last_synced_hash = Some(content_hash);
                    guard.synced_count += 1;
                    push_ring_entry(&mut guard.history, entry.clone());
                    guard.backend
                };

                if backend != ClipboardBackend::Unavailable {
                    if let Err(err) =
                        write_system_clipboard(backend, &mime_type, &raw_bytes).await
                    {
                        debug!(error = %err, "Best-effort write to system clipboard failed");
                    }
                }

                let env = Envelope::new(
                    ModuleId::M05SmartClipboard,
                    &ctx.local_device.device_id,
                    Payload::ClipboardUpdate {
                        entry_id,
                        mime_type,
                        text,
                        image_b64,
                        sensitive: false,
                        source_app,
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

                Ok((decision, entry))
            }
        }
    }
}

#[async_trait]
impl RoasdModule for SmartClipboardModule {
    fn id(&self) -> ModuleId {
        ModuleId::M05SmartClipboard
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        let enable_monitor = self.inner.read().await.enable_system_monitor;
        let backend = if enable_monitor {
            detect_clipboard_backend().await
        } else {
            ClipboardBackend::Unavailable
        };

        {
            let mut guard = self.inner.write().await;
            guard.backend = backend;
            guard.state = if backend == ClipboardBackend::Unavailable && enable_monitor {
                ModuleState::Ready
            } else {
                ModuleState::Active
            };
        }

        if enable_monitor && backend != ClipboardBackend::Unavailable {
            let inner = Arc::clone(&self.inner);
            let task_ctx = ctx.clone();
            let handle = tokio::spawn(async move {
                clipboard_poll_loop(inner, backend, task_ctx).await;
            });
            *self.monitor_task.lock().await = Some(handle);
        }

        info!(backend = ?backend, "M05 SmartClipboardModule started");
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        if let Some(handle) = self.monitor_task.lock().await.take() {
            handle.abort();
        }
        let mut guard = self.inner.write().await;
        guard.state = ModuleState::Inactive;
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::ClipboardUpdate {
                entry_id,
                mime_type,
                text,
                image_b64,
                sensitive,
                source_app,
            } => {
                let decision = {
                    let guard = self.inner.read().await;
                    guard
                        .filter
                        .evaluate(*sensitive, source_app.as_deref(), text.as_deref())
                };

                if let PrivacyDecision::Block { reason } = decision {
                    info!(
                        entry_id = %entry_id,
                        reason = %reason,
                        "Blocked incoming sensitive clipboard item"
                    );
                    let entry = ClipboardHistoryEntry {
                        entry_id: *entry_id,
                        mime_type: mime_type.clone(),
                        text: None,
                        image_b64: None,
                        preview: "•••••••• (blocked sensitive item)".to_string(),
                        source_device: envelope.source_device.clone(),
                        source_app: source_app.clone(),
                        sensitive: true,
                        blocked_reason: Some(reason),
                        content_hash: compute_content_hash(entry_id.as_bytes()),
                        created_at: Utc::now(),
                    };
                    {
                        let mut guard = self.inner.write().await;
                        guard.blocked_count += 1;
                        push_ring_entry(&mut guard.history, entry);
                    }
                    let _ = ctx
                        .event_tx
                        .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                    return Ok(None);
                }

                let raw_bytes = decode_clipboard_bytes(text.as_deref(), image_b64.as_deref())?;
                if raw_bytes.len() > MAX_CLIPBOARD_IMAGE_BYTES {
                    return Err(ProtoError::Module(format!(
                        "clipboard payload exceeds {} byte limit",
                        MAX_CLIPBOARD_IMAGE_BYTES
                    )));
                }
                let content_hash = compute_content_hash(&raw_bytes);
                let preview = build_preview(mime_type, text.as_deref(), raw_bytes.len());
                let notif_preview = preview.clone();

                let entry = ClipboardHistoryEntry {
                    entry_id: *entry_id,
                    mime_type: mime_type.clone(),
                    text: text.clone(),
                    image_b64: image_b64.clone(),
                    preview,
                    source_device: envelope.source_device.clone(),
                    source_app: source_app.clone(),
                    sensitive: false,
                    blocked_reason: None,
                    content_hash: content_hash.clone(),
                    created_at: Utc::now(),
                };

                let backend = {
                    let mut guard = self.inner.write().await;
                    guard.last_synced_hash = Some(content_hash);
                    guard.synced_count += 1;
                    push_ring_entry(&mut guard.history, entry);
                    guard.backend
                };

                if backend != ClipboardBackend::Unavailable {
                    if let Err(err) =
                        write_system_clipboard(backend, mime_type, &raw_bytes).await
                    {
                        warn!(error = %err, "Failed to apply remote clipboard item to system clipboard");
                    }
                }

                if !notif_preview.is_empty() {
                    crate::spawn_notify("Ortak Pano", &notif_preview);
                }

                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let guard = self.inner.read().await;
        build_clipboard_status(&guard)
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "list_history" | "history" => {
                let guard = self.inner.read().await;
                let entries: Vec<ClipboardHistoryEntry> = guard.history.iter().cloned().collect();
                Ok(json!({
                    "backend": guard.backend,
                    "privacy_filter_enabled": guard.filter.enabled,
                    "capacity": MAX_HISTORY_ENTRIES,
                    "blocked_count": guard.blocked_count,
                    "entries": entries,
                }))
            }
            "copy" | "push_clipboard" => {
                let text = params
                    .get("text")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                let image_b64 = params
                    .get("image_b64")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                if text.is_none() && image_b64.is_none() {
                    return Err(ProtoError::Module(
                        "either 'text' or 'image_b64' must be provided".to_string(),
                    ));
                }
                let mime_type = params
                    .get("mime_type")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| {
                        if image_b64.is_some() {
                            "image/png".to_string()
                        } else {
                            "text/plain".to_string()
                        }
                    });
                let sensitive = params
                    .get("sensitive")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                let source_app = params
                    .get("source_app")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());

                let (decision, entry) = self
                    .ingest_local_item(mime_type, text, image_b64, sensitive, source_app, ctx)
                    .await?;
                Ok(json!({
                    "blocked": decision.is_blocked(),
                    "decision": decision,
                    "entry": entry,
                }))
            }
            "restore" => {
                let id_str = params
                    .get("entry_id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'entry_id' parameter".to_string()))?;
                let target_id = Uuid::parse_str(id_str)
                    .map_err(|e| ProtoError::Module(format!("invalid entry_id: {}", e)))?;

                let found = {
                    let guard = self.inner.read().await;
                    guard
                        .history
                        .iter()
                        .find(|e| e.entry_id == target_id)
                        .cloned()
                }
                .ok_or_else(|| ProtoError::Module(format!("entry not found: {}", target_id)))?;

                if found.sensitive {
                    return Err(ProtoError::Module(
                        "cannot restore redacted sensitive clipboard entry".to_string(),
                    ));
                }

                let raw = decode_clipboard_bytes(found.text.as_deref(), found.image_b64.as_deref())?;
                let backend = {
                    let mut guard = self.inner.write().await;
                    guard.last_synced_hash = Some(found.content_hash.clone());
                    guard.backend
                };

                if backend != ClipboardBackend::Unavailable {
                    let _ = write_system_clipboard(backend, &found.mime_type, &raw).await;
                }

                let env = Envelope::new(
                    ModuleId::M05SmartClipboard,
                    &ctx.local_device.device_id,
                    Payload::ClipboardUpdate {
                        entry_id: Uuid::new_v4(),
                        mime_type: found.mime_type.clone(),
                        text: found.text.clone(),
                        image_b64: found.image_b64.clone(),
                        sensitive: false,
                        source_app: Some("roasd-history".to_string()),
                    },
                );
                let _ = ctx.outbound_tx.send(env);

                Ok(json!({
                    "restored": true,
                    "entry_id": target_id,
                }))
            }
            "clear_history" => {
                {
                    let mut guard = self.inner.write().await;
                    guard.history.clear();
                }
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(json!({ "cleared": true }))
            }
            "set_privacy_filter" => {
                let enabled = params
                    .get("enabled")
                    .and_then(|v| v.as_bool())
                    .ok_or_else(|| {
                        ProtoError::Module("missing boolean 'enabled' parameter".to_string())
                    })?;
                {
                    let mut guard = self.inner.write().await;
                    guard.filter.enabled = enabled;
                }
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(json!({ "privacy_filter_enabled": enabled }))
            }
            other => Err(ProtoError::Module(format!(
                "unknown M05 UI action '{}'",
                other
            ))),
        }
    }
}

fn build_clipboard_status(guard: &ClipboardInner) -> ModuleStatus {
    let id = ModuleId::M05SmartClipboard;
    ModuleStatus {
        id,
        number: id.number(),
        title: id.title().to_string(),
        state: guard.state,
        enabled: guard.enabled,
        summary: format!(
            "{} öğe geçmişte • {} hassas içerik korundu",
            guard.history.len(),
            guard.blocked_count
        ),
        metrics: json!({
            "backend": guard.backend,
            "history_count": guard.history.len(),
            "history_capacity": MAX_HISTORY_ENTRIES,
            "privacy_filter_enabled": guard.filter.enabled,
            "synced_count": guard.synced_count,
            "blocked_count": guard.blocked_count,
        }),
    }
}

pub fn push_ring_entry(history: &mut VecDeque<ClipboardHistoryEntry>, entry: ClipboardHistoryEntry) {
    // Deduplicate identical consecutive non-sensitive content.
    if !entry.sensitive {
        if let Some(front) = history.front() {
            if !front.sensitive && front.content_hash == entry.content_hash {
                return;
            }
        }
    }
    history.push_front(entry);
    while history.len() > MAX_HISTORY_ENTRIES {
        history.pop_back();
    }
}

fn decode_clipboard_bytes(text: Option<&str>, image_b64: Option<&str>) -> ProtoResult<Vec<u8>> {
    if let Some(img) = image_b64 {
        B64.decode(img)
            .map_err(|e| ProtoError::Module(format!("invalid clipboard image_b64: {}", e)))
    } else if let Some(t) = text {
        Ok(t.as_bytes().to_vec())
    } else {
        Ok(Vec::new())
    }
}

fn compute_content_hash(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

fn build_preview(mime_type: &str, text: Option<&str>, byte_len: usize) -> String {
    if let Some(t) = text {
        let single_line = t.replace('\n', " ");
        let trimmed = single_line.trim();
        let mut preview: String = trimmed.chars().take(80).collect();
        if trimmed.chars().count() > 80 {
            preview.push_str("...");
        }
        preview
    } else {
        format!("[{} • {} bytes]", mime_type, byte_len)
    }
}

async fn clipboard_poll_loop(
    inner: Arc<RwLock<ClipboardInner>>,
    backend: ClipboardBackend,
    ctx: ModuleContext,
) {
    let mut interval = tokio::time::interval(Duration::from_millis(POLL_INTERVAL_MS));
    loop {
        interval.tick().await;
        let Some((mime, bytes)) = read_system_clipboard(backend).await else {
            continue;
        };
        if bytes.is_empty() || bytes.len() > MAX_CLIPBOARD_IMAGE_BYTES {
            continue;
        }
        let hash = compute_content_hash(&bytes);
        let already_seen = {
            let guard = inner.read().await;
            guard.last_synced_hash.as_deref() == Some(hash.as_str())
        };
        if already_seen {
            continue;
        }

        let is_image = mime.starts_with("image/");
        let text = if is_image {
            None
        } else {
            String::from_utf8(bytes.clone()).ok()
        };
        let image_b64 = if is_image {
            Some(B64.encode(&bytes))
        } else {
            None
        };

        let decision = {
            let guard = inner.read().await;
            guard.filter.evaluate(false, None, text.as_deref())
        };

        let entry_id = Uuid::new_v4();
        let now = Utc::now();

        match decision {
            PrivacyDecision::Block { reason } => {
                debug!(reason = %reason, "Local clipboard item blocked by privacy filter");
                let status = {
                    let mut guard = inner.write().await;
                    guard.last_synced_hash = Some(hash);
                    guard.blocked_count += 1;
                    push_ring_entry(
                        &mut guard.history,
                        ClipboardHistoryEntry {
                            entry_id,
                            mime_type: mime,
                            text: None,
                            image_b64: None,
                            preview: "•••••••• (blocked local secret)".to_string(),
                            source_device: ctx.local_device.device_id.clone(),
                            source_app: None,
                            sensitive: true,
                            blocked_reason: Some(reason),
                            content_hash: compute_content_hash(entry_id.as_bytes()),
                            created_at: now,
                        },
                    );
                    build_clipboard_status(&guard)
                };
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(status));
            }
            PrivacyDecision::Allow => {
                let preview = build_preview(&mime, text.as_deref(), bytes.len());
                let status = {
                    let mut guard = inner.write().await;
                    guard.last_synced_hash = Some(hash.clone());
                    guard.synced_count += 1;
                    push_ring_entry(
                        &mut guard.history,
                        ClipboardHistoryEntry {
                            entry_id,
                            mime_type: mime.clone(),
                            text: text.clone(),
                            image_b64: image_b64.clone(),
                            preview,
                            source_device: ctx.local_device.device_id.clone(),
                            source_app: None,
                            sensitive: false,
                            blocked_reason: None,
                            content_hash: hash,
                            created_at: now,
                        },
                    );
                    build_clipboard_status(&guard)
                };

                let env = Envelope::new(
                    ModuleId::M05SmartClipboard,
                    &ctx.local_device.device_id,
                    Payload::ClipboardUpdate {
                        entry_id,
                        mime_type: mime,
                        text,
                        image_b64,
                        sensitive: false,
                        source_app: None,
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(status));
            }
        }
    }
}

async fn detect_clipboard_backend() -> ClipboardBackend {
    let has_wayland = std::env::var_os("WAYLAND_DISPLAY").is_some();
    if has_wayland && command_available("wl-copy", &["--version"]).await {
        return ClipboardBackend::Wayland;
    }

    let has_x11 = std::env::var_os("DISPLAY").is_some();
    if has_x11 && command_available("xclip", &["-version"]).await {
        return ClipboardBackend::X11;
    }

    // Fallback check even if env var is inherited oddly under systemd user units.
    if command_available("wl-copy", &["--version"]).await {
        return ClipboardBackend::Wayland;
    }
    if command_available("xclip", &["-version"]).await {
        return ClipboardBackend::X11;
    }

    ClipboardBackend::Unavailable
}

async fn command_available(bin: &str, args: &[&str]) -> bool {
    let mut cmd = Command::new(bin);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    matches!(
        tokio::time::timeout(Duration::from_millis(1500), cmd.status()).await,
        Ok(Ok(_))
    )
}

async fn run_clipboard_output(bin: &str, args: &[&str]) -> Option<Vec<u8>> {
    let mut cmd = Command::new(bin);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    match tokio::time::timeout(Duration::from_millis(2000), cmd.output()).await {
        Ok(Ok(out)) if out.status.success() => Some(out.stdout),
        _ => None,
    }
}

async fn read_system_clipboard(backend: ClipboardBackend) -> Option<(String, Vec<u8>)> {
    match backend {
        ClipboardBackend::Wayland => {
            let types_bytes = run_clipboard_output("wl-paste", &["--list-types"]).await?;
            let types_str = String::from_utf8_lossy(&types_bytes);
            let mime = choose_preferred_mime(&types_str)?;

            let mut args: Vec<&str> = Vec::with_capacity(3);
            if !mime.starts_with("image/") {
                args.push("--no-newline");
            }
            args.push("--type");
            args.push(&mime);
            let data = run_clipboard_output("wl-paste", &args).await?;
            Some((normalize_mime(&mime), data))
        }
        ClipboardBackend::X11 => {
            let types_bytes =
                run_clipboard_output("xclip", &["-selection", "clipboard", "-o", "-t", "TARGETS"])
                    .await?;
            let types_str = String::from_utf8_lossy(&types_bytes);
            let target = choose_preferred_x11_target(&types_str)?;
            let data =
                run_clipboard_output("xclip", &["-selection", "clipboard", "-o", "-t", &target])
                    .await?;
            let mime = if target == "UTF8_STRING" || target == "STRING" {
                "text/plain".to_string()
            } else {
                normalize_mime(&target)
            };
            Some((mime, data))
        }
        ClipboardBackend::Unavailable => None,
    }
}

async fn write_system_clipboard(
    backend: ClipboardBackend,
    mime_type: &str,
    bytes: &[u8],
) -> ProtoResult<()> {
    // IMPORTANT: On Wayland (and X11), `wl-copy` / `xclip` stay alive in the background to serve
    // clipboard selection requests. Never set `kill_on_drop(true)` and never kill or wait on
    // exit after closing stdin — otherwise the clipboard is wiped immediately!
    let mut child = match backend {
        ClipboardBackend::Wayland => Command::new("wl-copy")
            .arg("--type")
            .arg(mime_type)
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(false)
            .spawn()?,
        ClipboardBackend::X11 => {
            let target = if mime_type.starts_with("text/plain") {
                "UTF8_STRING"
            } else {
                mime_type
            };
            Command::new("xclip")
                .args(["-selection", "clipboard", "-i", "-t", target])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .kill_on_drop(false)
                .spawn()?
        }
        ClipboardBackend::Unavailable => return Ok(()),
    };

    let write_res = tokio::time::timeout(Duration::from_millis(2000), async {
        if let Some(mut stdin) = child.stdin.take() {
            stdin.write_all(bytes).await?;
            stdin.flush().await?;
            stdin.shutdown().await?;
            drop(stdin);
        }
        Ok::<(), std::io::Error>(())
    })
    .await;

    // Reap the detached clipboard owner asynchronously whenever another app replaces the selection.
    tokio::spawn(async move {
        let _ = child.wait().await;
    });

    match write_res {
        Ok(Ok(())) => Ok(()),
        Ok(Err(e)) => Err(ProtoError::Io(e)),
        Err(_) => {
            warn!(?backend, "Timed out writing bytes to system clipboard stdin");
            Ok(())
        }
    }
}

fn choose_preferred_mime(list_output: &str) -> Option<String> {
    let types: Vec<&str> = list_output.lines().map(str::trim).collect();
    for candidate in [
        "image/png",
        "image/jpeg",
        "text/plain;charset=utf-8",
        "text/plain",
    ] {
        if types.iter().any(|t| t.eq_ignore_ascii_case(candidate)) {
            return Some(candidate.to_string());
        }
    }
    None
}

fn choose_preferred_x11_target(targets_output: &str) -> Option<String> {
    let types: Vec<&str> = targets_output.lines().map(str::trim).collect();
    for candidate in ["image/png", "image/jpeg", "UTF8_STRING", "text/plain", "STRING"] {
        if types.iter().any(|t| *t == candidate) {
            return Some(candidate.to_string());
        }
    }
    None
}

fn normalize_mime(mime: &str) -> String {
    if mime.to_ascii_lowercase().starts_with("text/plain") {
        "text/plain".to_string()
    } else {
        mime.to_ascii_lowercase()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use roasd_proto::DeviceInfo;
    use tokio::sync::broadcast;

    fn test_ctx() -> ModuleContext {
        let (outbound_tx, _) = broadcast::channel(32);
        let (event_tx, _) = broadcast::channel(32);
        ModuleContext {
            local_device: DeviceInfo {
                device_id: "fedora-test".to_string(),
                name: "Fedora".to_string(),
                os: "linux".to_string(),
                model: "VM".to_string(),
                public_key_b64: "AAAA".to_string(),
                fingerprint: "00:11".to_string(),
                protocol_version: 1,
            },
            outbound_tx,
            event_tx,
        }
    }

    #[test]
    fn test_privacy_filter_blocks_sensitive_apps_and_secret_patterns() {
        let filter = PrivacyFilter::new();

        // 1. Android EXTRA_IS_SENSITIVE flag must always block.
        assert!(filter
            .evaluate(true, Some("com.android.chrome"), Some("regular text"))
            .is_blocked());

        // 2. Known password managers must block.
        assert!(filter
            .evaluate(false, Some("KeePassXC"), Some("mysecret"))
            .is_blocked());
        assert!(filter
            .evaluate(false, Some("com.x8bit.bitwarden"), Some("hunter2"))
            .is_blocked());
        assert!(filter
            .evaluate(false, Some("1Password"), Some("anything"))
            .is_blocked());
        assert!(filter
            .evaluate(false, Some("com.samsung.android.samsungpass"), Some("pin"))
            .is_blocked());

        // 3. Known secret patterns must block.
        assert!(filter
            .evaluate(
                false,
                None,
                Some("-----BEGIN OPENSSH PRIVATE KEY-----\nabc123")
            )
            .is_blocked());
        assert!(filter
            .evaluate(false, None, Some("AKIAIOSFODNN7EXAMPLE"))
            .is_blocked());
        assert!(filter
            .evaluate(false, None, Some("ghp_1234567890abcdefghijklmnopQRSTUV"))
            .is_blocked());
        assert!(filter
            .evaluate(
                false,
                None,
                Some("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U")
            )
            .is_blocked());
        assert!(filter
            .evaluate(false, None, Some("password=SuperSecretValue99"))
            .is_blocked());

        // 4. High-entropy generated password must block.
        assert!(filter
            .evaluate(false, None, Some("K9$mP2!xQ7@vL4#n"))
            .is_blocked());

        // 5. Normal user text, URLs, paths, UUIDs, and SHA-256 hex digests must be allowed.
        assert_eq!(
            filter.evaluate(false, Some("firefox"), Some("Meeting at 14:30 in Room B!")),
            PrivacyDecision::Allow
        );
        assert_eq!(
            filter.evaluate(
                false,
                Some("firefox"),
                Some("https://fedoraproject.org/workstation/")
            ),
            PrivacyDecision::Allow
        );
        assert_eq!(
            filter.evaluate(false, None, Some("550e8400-e29b-41d4-a716-446655440000")),
            PrivacyDecision::Allow
        );
        assert_eq!(
            filter.evaluate(
                false,
                None,
                Some("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
            ),
            PrivacyDecision::Allow
        );
    }

    #[tokio::test]
    async fn test_ring_buffer_capacity_and_sensitive_redaction() {
        let ctx = test_ctx();
        let mut outbound_rx = ctx.outbound_tx.subscribe();
        let module = SmartClipboardModule::with_system_monitor(false);
        module.start(ctx.clone()).await.unwrap();

        // Push 25 regular entries -> ring buffer must retain only the 20 newest.
        for i in 0..25 {
            let (decision, _) = module
                .ingest_local_item(
                    "text/plain".to_string(),
                    Some(format!("clipboard item #{}", i)),
                    None,
                    false,
                    Some("gedit".to_string()),
                    &ctx,
                )
                .await
                .unwrap();
            assert_eq!(decision, PrivacyDecision::Allow);
        }

        let hist = module.history_snapshot().await;
        assert_eq!(hist.len(), MAX_HISTORY_ENTRIES);
        assert_eq!(hist[0].text.as_deref(), Some("clipboard item #24"));
        assert_eq!(hist[19].text.as_deref(), Some("clipboard item #5"));

        // Drain outbound queue before testing sensitive block.
        while outbound_rx.try_recv().is_ok() {}

        // Ingest a sensitive password from KeePassXC -> must be blocked and NOT broadcast!
        let (decision, entry) = module
            .ingest_local_item(
                "text/plain".to_string(),
                Some("TopSecretPass!42".to_string()),
                None,
                false,
                Some("KeePassXC".to_string()),
                &ctx,
            )
            .await
            .unwrap();
        assert!(decision.is_blocked());
        assert!(entry.sensitive);
        assert!(entry.text.is_none());
        assert!(outbound_rx.try_recv().is_err());

        // Incoming Android EXTRA_IS_SENSITIVE envelope must also be redacted & not store plaintext.
        let sensitive_env = Envelope::new(
            ModuleId::M05SmartClipboard,
            "s24-fe",
            Payload::ClipboardUpdate {
                entry_id: Uuid::new_v4(),
                mime_type: "text/plain".to_string(),
                text: Some("987654".to_string()),
                image_b64: None,
                sensitive: true,
                source_app: Some("com.android.systemui".to_string()),
            },
        );
        module.handle_envelope(&sensitive_env, &ctx).await.unwrap();
        let latest = module.history_snapshot().await;
        assert!(latest[0].sensitive);
        assert!(latest[0].text.is_none());
    }
}
