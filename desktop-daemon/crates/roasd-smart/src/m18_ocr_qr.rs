//! Module 18: Offline On-Device OCR & QR/Barcode Active-Window Injector.
//!
//! - Receives on-device OCR/QR/barcode/PDF scans from the S24 FE (`Payload::OcrQrResult`).
//! - Optionally injects scanned text directly into the currently focused Fedora Wayland window
//!   via `wtype` (or `ydotool` fallback), falling back cleanly to `wl-copy` clipboard.
//! - Maintains a searchable local scan history ring buffer.

use std::collections::VecDeque;
use std::process::Stdio;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::io::AsyncWriteExt;
use tokio::process::Command;
use tokio::sync::RwLock;
use tracing::{debug, info};
use uuid::Uuid;

const SCAN_HISTORY_CAPACITY: usize = 200;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ScanHistoryEntry {
    pub id: Uuid,
    pub kind: String, // ocr_text | qr_code | barcode | pdf_scan
    pub content: String,
    pub injected: bool,
    pub injection_method: String,
    pub received_at: DateTime<Utc>,
}

#[derive(Debug)]
struct OcrQrState {
    enabled: bool,
    running: bool,
    auto_inject_enabled: bool,
    history: VecDeque<ScanHistoryEntry>,
    injected_count: u64,
}

impl Default for OcrQrState {
    fn default() -> Self {
        Self {
            enabled: true,
            running: false,
            auto_inject_enabled: true,
            history: VecDeque::with_capacity(SCAN_HISTORY_CAPACITY),
            injected_count: 0,
        }
    }
}

pub struct OfflineOcrQrModule {
    state: Arc<RwLock<OcrQrState>>,
}

impl OfflineOcrQrModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(OcrQrState::default())),
        }
    }
}

impl Default for OfflineOcrQrModule {
    fn default() -> Self {
        Self::new()
    }
}

/// Pure case-insensitive search across local OCR/QR scan history.
pub fn search_scan_history<'a>(
    entries: impl Iterator<Item = &'a ScanHistoryEntry>,
    query: &str,
    kind_filter: Option<&str>,
) -> Vec<ScanHistoryEntry> {
    let q = query.trim().to_lowercase();
    let kind_norm = kind_filter.map(|k| k.trim().to_lowercase());
    entries
        .filter(|entry| {
            let kind_ok = match &kind_norm {
                Some(k) if !k.is_empty() => entry.kind.to_lowercase() == *k,
                _ => true,
            };
            let query_ok = if q.is_empty() {
                true
            } else {
                entry.content.to_lowercase().contains(&q) || entry.kind.to_lowercase().contains(&q)
            };
            kind_ok && query_ok
        })
        .cloned()
        .collect()
}

/// Attempts direct Wayland keystroke injection (`wtype` -> `ydotool`) with `wl-copy` fallback.
async fn inject_or_copy(content: &str, should_inject: bool) -> (&'static str, bool) {
    if should_inject {
        // 1. Native Wayland virtual keyboard via wtype
        if let Ok(status) = Command::new("wtype").args(["--", content]).status().await {
            if status.success() {
                info!(len = content.len(), "Injected OCR/QR text via wtype");
                return ("wtype", true);
            }
        }

        // 2. uinput fallback via ydotool (works on GNOME Wayland & XWayland)
        if let Ok(status) = Command::new("ydotool")
            .args(["type", "--", content])
            .status()
            .await
        {
            if status.success() {
                info!(len = content.len(), "Injected OCR/QR text via ydotool");
                return ("ydotool", true);
            }
        }

        // 3. Fallback to Wayland clipboard so the scan is never lost
        let _ = copy_to_clipboard(content).await;
        debug!("wtype/ydotool unavailable; copied OCR/QR scan to clipboard fallback");
        return ("clipboard_fallback", false);
    }

    let _ = copy_to_clipboard(content).await;
    ("clipboard", false)
}

async fn copy_to_clipboard(text: &str) -> std::io::Result<()> {
    if let Ok(mut child) = Command::new("wl-copy")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    {
        if let Some(mut stdin) = child.stdin.take() {
            stdin.write_all(text.as_bytes()).await?;
            stdin.shutdown().await?;
        }
        let status = child.wait().await?;
        if status.success() {
            return Ok(());
        }
    }

    let mut child = Command::new("xclip")
        .args(["-selection", "clipboard"])
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()?;
    if let Some(mut stdin) = child.stdin.take() {
        stdin.write_all(text.as_bytes()).await?;
        stdin.shutdown().await?;
    }
    let _ = child.wait().await?;
    Ok(())
}

#[async_trait]
impl RoasdModule for OfflineOcrQrModule {
    fn id(&self) -> ModuleId {
        ModuleId::M18OfflineOcrQr
    }

    async fn start(&self, _ctx: ModuleContext) -> ProtoResult<()> {
        self.state.write().await.running = true;
        info!("M18 OfflineOcrQrModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        self.state.write().await.running = false;
        info!("M18 OfflineOcrQrModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::OcrQrResult {
                kind,
                content,
                inject_into_active_window,
            } => {
                let allow_inject = {
                    let st = self.state.read().await;
                    if !st.enabled {
                        return Ok(None);
                    }
                    *inject_into_active_window && st.auto_inject_enabled
                };

                let (method, injected) = inject_or_copy(content, allow_inject).await;

                let entry = ScanHistoryEntry {
                    id: Uuid::new_v4(),
                    kind: kind.clone(),
                    content: content.clone(),
                    injected,
                    injection_method: method.to_string(),
                    received_at: Utc::now(),
                };

                {
                    let mut st = self.state.write().await;
                    if injected {
                        st.injected_count += 1;
                    }
                    if st.history.len() >= SCAN_HISTORY_CAPACITY {
                        st.history.pop_back();
                    }
                    st.history.push_front(entry.clone());
                }

                let preview: String = content.chars().take(80).collect();
                let _ = Command::new("notify-send")
                    .args([
                        "--app-name",
                        "Roasd-Mobile",
                        "--urgency=low",
                        &format!("Scan Received ({kind})"),
                        &format!("{preview} [{method}]"),
                    ])
                    .status()
                    .await;

                let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                    severity: "info".into(),
                    title: format!("OCR/QR Scan ({kind})"),
                    message: format!("Processed via {method}: {preview}"),
                });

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
        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state,
            enabled: st.enabled,
            summary: format!(
                "Auto-inject: {} | Scans: {} | Injected: {}",
                if st.auto_inject_enabled { "ON" } else { "OFF" },
                st.history.len(),
                st.injected_count
            ),
            metrics: json!({
                "auto_inject_enabled": st.auto_inject_enabled,
                "history_count": st.history.len(),
                "injected_count": st.injected_count,
                "recent_scans": st.history.iter().take(15).cloned().collect::<Vec<_>>(),
            }),
        }
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        _ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "search_history" => {
                let query = params.get("query").and_then(|v| v.as_str()).unwrap_or("");
                let kind = params.get("kind").and_then(|v| v.as_str());
                let st = self.state.read().await;
                let matches = search_scan_history(st.history.iter(), query, kind);
                Ok(json!({ "items": matches, "count": matches.len() }))
            }
            "list_history" => {
                let limit = params.get("limit").and_then(|v| v.as_u64()).unwrap_or(50) as usize;
                let st = self.state.read().await;
                let items: Vec<ScanHistoryEntry> = st.history.iter().take(limit).cloned().collect();
                Ok(json!({ "items": items, "total": st.history.len() }))
            }
            "reinject" => {
                let id_str = params
                    .get("id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'id'".into()))?;
                let id = Uuid::parse_str(id_str)
                    .map_err(|e| ProtoError::Module(format!("invalid scan UUID: {e}")))?;
                let content = {
                    let st = self.state.read().await;
                    st.history
                        .iter()
                        .find(|e| e.id == id)
                        .map(|e| e.content.clone())
                        .ok_or_else(|| ProtoError::Module("scan entry not found".into()))?
                };
                let (method, injected) = inject_or_copy(&content, true).await;
                Ok(json!({ "injected": injected, "method": method }))
            }
            "copy_item" => {
                let id_str = params
                    .get("id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'id'".into()))?;
                let id = Uuid::parse_str(id_str)
                    .map_err(|e| ProtoError::Module(format!("invalid scan UUID: {e}")))?;
                let content = {
                    let st = self.state.read().await;
                    st.history
                        .iter()
                        .find(|e| e.id == id)
                        .map(|e| e.content.clone())
                        .ok_or_else(|| ProtoError::Module("scan entry not found".into()))?
                };
                let ok = copy_to_clipboard(&content).await.is_ok();
                Ok(json!({ "copied": ok }))
            }
            "delete_item" => {
                let id_str = params
                    .get("id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'id'".into()))?;
                let id = Uuid::parse_str(id_str)
                    .map_err(|e| ProtoError::Module(format!("invalid scan UUID: {e}")))?;
                let mut st = self.state.write().await;
                let before = st.history.len();
                st.history.retain(|e| e.id != id);
                Ok(json!({ "deleted": st.history.len() < before }))
            }
            "clear_history" => {
                let mut st = self.state.write().await;
                let cleared = st.history.len();
                st.history.clear();
                Ok(json!({ "cleared": cleared }))
            }
            "set_auto_inject" => {
                let enabled = params
                    .get("enabled")
                    .and_then(|v| v.as_bool())
                    .ok_or_else(|| ProtoError::Module("missing boolean 'enabled'".into()))?;
                self.state.write().await.auto_inject_enabled = enabled;
                Ok(json!({ "auto_inject_enabled": enabled }))
            }
            _ => Err(ProtoError::Module(format!("unknown M18 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn search_scan_history_filters_by_query_and_kind() {
        let entries = vec![
            ScanHistoryEntry {
                id: Uuid::new_v4(),
                kind: "qr_code".into(),
                content: "https://fedora.example.local:47892".into(),
                injected: false,
                injection_method: "clipboard".into(),
                received_at: Utc::now(),
            },
            ScanHistoryEntry {
                id: Uuid::new_v4(),
                kind: "ocr_text".into(),
                content: "IBAN TR33 0006 1005 1978".into(),
                injected: true,
                injection_method: "wtype".into(),
                received_at: Utc::now(),
            },
        ];

        let q1 = search_scan_history(entries.iter(), "iban", None);
        assert_eq!(q1.len(), 1);
        assert_eq!(q1[0].kind, "ocr_text");

        let q2 = search_scan_history(entries.iter(), "fedora", Some("qr_code"));
        assert_eq!(q2.len(), 1);

        let q3 = search_scan_history(entries.iter(), "fedora", Some("ocr_text"));
        assert!(q3.is_empty());
    }
}
