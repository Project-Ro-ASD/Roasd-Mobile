//! Module M03: Bidirectional Drop Zone Folder Sync (`~/RoasdDrop`, `~/Pictures/RoasdScreenshots`)
//! using `notify` filesystem watcher, manifest diffing (`SyncManifest`, `SyncFileChanged`),
//! and loop/echo suppression.

use std::collections::HashMap;
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use directories::UserDirs;
use notify::{Config, Event, EventKind, RecommendedWatcher, RecursiveMode, Watcher};
use roasd_proto::envelope::SyncEntry;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::fs;
use tokio::sync::{mpsc, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

use crate::m02_resumable::{compute_file_sha256, sanitize_relative_path};

const DEFAULT_ECHO_TTL_SECS: u64 = 5;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DropZoneConfig {
    pub name: String,
    pub path: PathBuf,
    pub enabled: bool,
    pub last_scan_at: Option<DateTime<Utc>>,
    pub file_count: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncConflict {
    pub relative_path: String,
    pub local_sha256: String,
    pub remote_sha256: String,
    pub modified_unix_ms: i64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ManifestDiff {
    pub to_pull: Vec<SyncEntry>,
    pub to_push: Vec<SyncEntry>,
    pub in_sync: Vec<String>,
    pub conflicts: Vec<SyncConflict>,
}

/// Computes a bidirectional diff between a local zone manifest and a remote peer manifest.
pub fn diff_manifests(local: &[SyncEntry], remote: &[SyncEntry]) -> ManifestDiff {
    let local_map: HashMap<&str, &SyncEntry> = local
        .iter()
        .map(|e| (e.relative_path.as_str(), e))
        .collect();
    let remote_map: HashMap<&str, &SyncEntry> = remote
        .iter()
        .map(|e| (e.relative_path.as_str(), e))
        .collect();

    let mut diff = ManifestDiff::default();

    for (rel, local_entry) in &local_map {
        match remote_map.get(rel) {
            None => diff.to_push.push((*local_entry).clone()),
            Some(remote_entry) => {
                if local_entry
                    .sha256_hex
                    .eq_ignore_ascii_case(&remote_entry.sha256_hex)
                {
                    diff.in_sync.push((*rel).to_string());
                } else if local_entry.modified_unix_ms > remote_entry.modified_unix_ms {
                    diff.to_push.push((*local_entry).clone());
                } else if remote_entry.modified_unix_ms > local_entry.modified_unix_ms {
                    diff.to_pull.push((*remote_entry).clone());
                } else {
                    diff.conflicts.push(SyncConflict {
                        relative_path: (*rel).to_string(),
                        local_sha256: local_entry.sha256_hex.clone(),
                        remote_sha256: remote_entry.sha256_hex.clone(),
                        modified_unix_ms: local_entry.modified_unix_ms,
                    });
                }
            }
        }
    }

    for (rel, remote_entry) in &remote_map {
        if !local_map.contains_key(rel) {
            diff.to_pull.push((*remote_entry).clone());
        }
    }

    diff.to_pull
        .sort_by(|a, b| a.relative_path.cmp(&b.relative_path));
    diff.to_push
        .sort_by(|a, b| a.relative_path.cmp(&b.relative_path));
    diff.in_sync.sort();
    diff.conflicts
        .sort_by(|a, b| a.relative_path.cmp(&b.relative_path));
    diff
}

#[derive(Debug, Clone)]
struct SuppressedEntry {
    sha256_hex: Option<String>,
    deleted: bool,
    expires_at: Instant,
}

/// Prevents bidirectional sync echo loops when remote updates are materialized on the local
/// filesystem and trigger `notify` events.
#[derive(Debug)]
pub struct EchoSuppressor {
    ttl: Duration,
    entries: HashMap<(String, String), SuppressedEntry>,
}

impl EchoSuppressor {
    pub fn new(ttl: Duration) -> Self {
        Self {
            ttl,
            entries: HashMap::new(),
        }
    }

    pub fn suppress(
        &mut self,
        zone_name: &str,
        relative_path: &str,
        sha256_hex: Option<String>,
        deleted: bool,
    ) {
        self.prune_expired(Instant::now());
        self.entries.insert(
            (zone_name.to_string(), relative_path.to_string()),
            SuppressedEntry {
                sha256_hex: sha256_hex.map(|h| h.to_lowercase()),
                deleted,
                expires_at: Instant::now() + self.ttl,
            },
        );
    }

    pub fn is_suppressed(
        &mut self,
        zone_name: &str,
        relative_path: &str,
        current_sha256: Option<&str>,
        deleted: bool,
    ) -> bool {
        let now = Instant::now();
        self.prune_expired(now);
        let key = (zone_name.to_string(), relative_path.to_string());
        if let Some(entry) = self.entries.get(&key) {
            if entry.expires_at > now && entry.deleted == deleted {
                if deleted {
                    return true;
                }
                match (&entry.sha256_hex, current_sha256) {
                    (Some(expected), Some(actual)) => {
                        return expected.eq_ignore_ascii_case(actual);
                    }
                    (None, _) => return true,
                    _ => return false,
                }
            }
        }
        false
    }

    pub fn prune_expired(&mut self, now: Instant) {
        self.entries.retain(|_, v| v.expires_at > now);
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }
}

struct DropZoneInner {
    state: ModuleState,
    enabled: bool,
    zones: HashMap<String, DropZoneConfig>,
    cached_manifests: HashMap<String, Vec<SyncEntry>>,
    last_diffs: HashMap<String, ManifestDiff>,
    last_emitted_hashes: HashMap<(String, String), String>,
    suppressor: EchoSuppressor,
    events_emitted: u64,
    events_suppressed: u64,
}

pub struct DropZoneSyncModule {
    inner: Arc<RwLock<DropZoneInner>>,
    watcher: Arc<Mutex<Option<RecommendedWatcher>>>,
    watcher_task: Arc<Mutex<Option<JoinHandle<()>>>>,
}

impl Default for DropZoneSyncModule {
    fn default() -> Self {
        Self::new()
    }
}

impl DropZoneSyncModule {
    pub fn new() -> Self {
        Self::with_zones(default_zones())
    }

    pub fn with_zones(zones_list: Vec<DropZoneConfig>) -> Self {
        let mut zones = HashMap::new();
        for z in zones_list {
            zones.insert(z.name.clone(), z);
        }
        Self {
            inner: Arc::new(RwLock::new(DropZoneInner {
                state: ModuleState::Inactive,
                enabled: true,
                zones,
                cached_manifests: HashMap::new(),
                last_diffs: HashMap::new(),
                last_emitted_hashes: HashMap::new(),
                suppressor: EchoSuppressor::new(Duration::from_secs(DEFAULT_ECHO_TTL_SECS)),
                events_emitted: 0,
                events_suppressed: 0,
            })),
            watcher: Arc::new(Mutex::new(None)),
            watcher_task: Arc::new(Mutex::new(None)),
        }
    }

    async fn rescan_zone(
        &self,
        zone_name: &str,
        ctx: &ModuleContext,
    ) -> ProtoResult<Vec<SyncEntry>> {
        let zone_path = {
            let guard = self.inner.read().await;
            guard
                .zones
                .get(zone_name)
                .map(|z| z.path.clone())
                .ok_or_else(|| ProtoError::Module(format!("unknown sync zone '{}'", zone_name)))?
        };

        fs::create_dir_all(&zone_path).await?;
        let entries = scan_zone_manifest(&zone_path).await?;

        {
            let mut guard = self.inner.write().await;
            if let Some(z) = guard.zones.get_mut(zone_name) {
                z.file_count = entries.len();
                z.last_scan_at = Some(Utc::now());
            }
            for e in &entries {
                guard.last_emitted_hashes.insert(
                    (zone_name.to_string(), e.relative_path.clone()),
                    e.sha256_hex.clone(),
                );
            }
            guard
                .cached_manifests
                .insert(zone_name.to_string(), entries.clone());
        }

        let env = Envelope::new(
            ModuleId::M03DropZoneSync,
            &ctx.local_device.device_id,
            Payload::SyncManifest {
                zone_name: zone_name.to_string(),
                entries: entries.clone(),
            },
        );
        let _ = ctx.outbound_tx.send(env);

        Ok(entries)
    }

    async fn handle_remote_manifest(
        &self,
        zone_name: &str,
        remote_entries: &[SyncEntry],
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        let zone_path = {
            let guard = self.inner.read().await;
            guard.zones.get(zone_name).map(|z| z.path.clone())
        };

        let Some(zone_path) = zone_path else {
            warn!(zone = %zone_name, "Received SyncManifest for unconfigured zone");
            return Ok(None);
        };

        fs::create_dir_all(&zone_path).await?;
        let local_entries = scan_zone_manifest(&zone_path).await?;
        let diff = diff_manifests(&local_entries, remote_entries);

        {
            let mut guard = self.inner.write().await;
            if let Some(z) = guard.zones.get_mut(zone_name) {
                z.file_count = local_entries.len();
                z.last_scan_at = Some(Utc::now());
            }
            // Pre-suppress incoming remote pulls so materializing them does not echo back.
            for pull in &diff.to_pull {
                guard.suppressor.suppress(
                    zone_name,
                    &pull.relative_path,
                    Some(pull.sha256_hex.clone()),
                    false,
                );
            }
            guard
                .cached_manifests
                .insert(zone_name.to_string(), local_entries.clone());
            guard.last_diffs.insert(zone_name.to_string(), diff.clone());
        }

        // Notify peer of local files that need to be pushed.
        for entry in &diff.to_push {
            let env = Envelope::new(
                ModuleId::M03DropZoneSync,
                &ctx.local_device.device_id,
                Payload::SyncFileChanged {
                    zone_name: zone_name.to_string(),
                    relative_path: entry.relative_path.clone(),
                    sha256_hex: entry.sha256_hex.clone(),
                    size_bytes: entry.size_bytes,
                    deleted: false,
                },
            );
            let _ = ctx.outbound_tx.send(env);
        }

        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

        Ok(Some(Envelope::new(
            ModuleId::M03DropZoneSync,
            &ctx.local_device.device_id,
            Payload::SyncManifest {
                zone_name: zone_name.to_string(),
                entries: local_entries,
            },
        )))
    }

    async fn handle_remote_file_changed(
        &self,
        zone_name: &str,
        relative_path: &str,
        sha256_hex: &str,
        size_bytes: u64,
        deleted: bool,
        ctx: &ModuleContext,
    ) -> ProtoResult<()> {
        let (norm_rel, rel_buf) = sanitize_relative_path(relative_path)?;
        let zone_path = {
            let mut guard = self.inner.write().await;
            let Some(zone_path) = guard.zones.get(zone_name).map(|z| z.path.clone()) else {
                warn!(zone = %zone_name, "Ignoring SyncFileChanged for unknown zone");
                return Ok(());
            };
            guard.suppressor.suppress(
                zone_name,
                &norm_rel,
                if deleted {
                    None
                } else {
                    Some(sha256_hex.to_string())
                },
                deleted,
            );
            zone_path
        };

        let target = zone_path.join(rel_buf);
        if deleted {
            if target.exists() {
                if let Err(err) = fs::remove_file(&target).await {
                    warn!(path = %target.display(), error = %err, "Failed to delete synced file");
                } else {
                    info!(zone = %zone_name, path = %norm_rel, "Deleted synced file per remote event");
                }
            }
            let mut guard = self.inner.write().await;
            let new_count = if let Some(list) = guard.cached_manifests.get_mut(zone_name) {
                list.retain(|e| e.relative_path != norm_rel);
                Some(list.len())
            } else {
                None
            };
            if let Some(count) = new_count {
                if let Some(z) = guard.zones.get_mut(zone_name) {
                    z.file_count = count;
                }
            }
            guard
                .last_emitted_hashes
                .remove(&(zone_name.to_string(), norm_rel));
        } else {
            debug!(
                zone = %zone_name,
                path = %norm_rel,
                sha256 = %sha256_hex,
                size_bytes,
                "Recorded remote SyncFileChanged and armed echo suppressor"
            );
        }

        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }
}

#[async_trait]
impl RoasdModule for DropZoneSyncModule {
    fn id(&self) -> ModuleId {
        ModuleId::M03DropZoneSync
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        // Ensure all configured zone directories exist and capture initial snapshots.
        let zone_paths: Vec<(String, PathBuf)> = {
            let guard = self.inner.read().await;
            guard
                .zones
                .values()
                .filter(|z| z.enabled)
                .map(|z| (z.name.clone(), z.path.clone()))
                .collect()
        };

        for (name, path) in &zone_paths {
            if let Err(err) = fs::create_dir_all(path).await {
                warn!(zone = %name, path = %path.display(), error = %err, "Failed to create drop zone directory");
                continue;
            }
            if let Ok(entries) = scan_zone_manifest(path).await {
                let mut guard = self.inner.write().await;
                if let Some(z) = guard.zones.get_mut(name) {
                    z.file_count = entries.len();
                    z.last_scan_at = Some(Utc::now());
                }
                for e in &entries {
                    guard.last_emitted_hashes.insert(
                        (name.clone(), e.relative_path.clone()),
                        e.sha256_hex.clone(),
                    );
                }
                guard.cached_manifests.insert(name.clone(), entries);
            }
        }

        let (fs_tx, mut fs_rx) = mpsc::unbounded_channel::<Event>();
        let watcher_res = RecommendedWatcher::new(
            move |res: Result<Event, notify::Error>| {
                if let Ok(event) = res {
                    let _ = fs_tx.send(event);
                }
            },
            Config::default(),
        );

        match watcher_res {
            Ok(mut w) => {
                for (name, path) in &zone_paths {
                    if let Err(err) = w.watch(path, RecursiveMode::Recursive) {
                        warn!(zone = %name, path = %path.display(), error = %err, "Failed to attach notify watcher");
                    }
                }
                *self.watcher.lock().await = Some(w);

                let inner = Arc::clone(&self.inner);
                let task_ctx = ctx.clone();
                let handle = tokio::spawn(async move {
                    while let Some(event) = fs_rx.recv().await {
                        process_notify_event(&inner, event, &task_ctx).await;
                    }
                });
                *self.watcher_task.lock().await = Some(handle);

                let mut guard = self.inner.write().await;
                guard.state = ModuleState::Active;
            }
            Err(err) => {
                warn!(error = %err, "Failed to initialize notify watcher; running in manual rescan mode");
                let mut guard = self.inner.write().await;
                guard.state = ModuleState::Degraded;
            }
        }

        info!(zones = zone_paths.len(), "M03 DropZoneSyncModule started");
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        *self.watcher.lock().await = None;
        if let Some(handle) = self.watcher_task.lock().await.take() {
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
            Payload::SyncManifest { zone_name, entries } => {
                self.handle_remote_manifest(zone_name, entries, ctx).await
            }
            Payload::SyncFileChanged {
                zone_name,
                relative_path,
                sha256_hex,
                size_bytes,
                deleted,
            } => {
                self.handle_remote_file_changed(
                    zone_name,
                    relative_path,
                    sha256_hex,
                    *size_bytes,
                    *deleted,
                    ctx,
                )
                .await?;
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let guard = self.inner.read().await;
        let total_files: usize = guard.zones.values().map(|z| z.file_count).sum();
        let active_zones = guard.zones.values().filter(|z| z.enabled).count();

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: guard.state,
            enabled: guard.enabled,
            summary: format!("{} klasör izleniyor • {} dosya", active_zones, total_files),
            metrics: json!({
                "zone_count": guard.zones.len(),
                "active_zones": active_zones,
                "tracked_files": total_files,
                "events_emitted": guard.events_emitted,
                "events_suppressed": guard.events_suppressed,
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
            "list_zones" => {
                let guard = self.inner.read().await;
                let mut list: Vec<serde_json::Value> = guard
                    .zones
                    .values()
                    .map(|z| {
                        let diff = guard.last_diffs.get(&z.name);
                        json!({
                            "name": z.name,
                            "path": z.path,
                            "enabled": z.enabled,
                            "file_count": z.file_count,
                            "last_scan_at": z.last_scan_at,
                            "pending_pull": diff.map(|d| d.to_pull.len()).unwrap_or(0),
                            "pending_push": diff.map(|d| d.to_push.len()).unwrap_or(0),
                            "conflicts": diff.map(|d| d.conflicts.len()).unwrap_or(0),
                        })
                    })
                    .collect();
                list.sort_by(|a, b| a["name"].as_str().cmp(&b["name"].as_str()));
                Ok(json!({ "zones": list }))
            }
            "add_zone" => {
                let name = params
                    .get("name")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| ProtoError::Module("missing 'name' parameter".to_string()))?
                    .to_string();
                let raw_path = params
                    .get("path")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| ProtoError::Module("missing 'path' parameter".to_string()))?;
                let path = expand_tilde_path(raw_path);
                fs::create_dir_all(&path).await?;

                let cfg = DropZoneConfig {
                    name: name.clone(),
                    path: path.clone(),
                    enabled: true,
                    last_scan_at: None,
                    file_count: 0,
                };

                {
                    let mut guard = self.inner.write().await;
                    guard.zones.insert(name.clone(), cfg);
                }

                if let Some(w) = self.watcher.lock().await.as_mut() {
                    if let Err(err) = w.watch(&path, RecursiveMode::Recursive) {
                        warn!(zone = %name, error = %err, "Failed to watch newly added zone");
                    }
                }

                let entries = self.rescan_zone(&name, ctx).await?;
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

                Ok(json!({
                    "added": true,
                    "name": name,
                    "path": path,
                    "file_count": entries.len(),
                }))
            }
            "trigger_rescan" => {
                let target_zone = params
                    .get("zone_name")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());

                let zone_names: Vec<String> = match target_zone {
                    Some(name) => vec![name],
                    None => {
                        let guard = self.inner.read().await;
                        guard
                            .zones
                            .values()
                            .filter(|z| z.enabled)
                            .map(|z| z.name.clone())
                            .collect()
                    }
                };

                let mut results = Vec::new();
                for zname in zone_names {
                    let entries = self.rescan_zone(&zname, ctx).await?;
                    results.push(json!({
                        "zone_name": zname,
                        "file_count": entries.len(),
                    }));
                }

                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

                Ok(json!({
                    "rescanned": results,
                }))
            }
            other => Err(ProtoError::Module(format!(
                "unknown M03 UI action '{}'",
                other
            ))),
        }
    }
}

async fn process_notify_event(
    inner: &Arc<RwLock<DropZoneInner>>,
    event: Event,
    ctx: &ModuleContext,
) {
    let is_remove = matches!(event.kind, EventKind::Remove(_));
    let is_upsert = matches!(event.kind, EventKind::Create(_) | EventKind::Modify(_));
    if !is_remove && !is_upsert {
        return;
    }

    let zones_snapshot: Vec<(String, PathBuf)> = {
        let guard = inner.read().await;
        guard
            .zones
            .values()
            .filter(|z| z.enabled)
            .map(|z| (z.name.clone(), z.path.clone()))
            .collect()
    };

    for path in event.paths {
        if is_ignored_sync_file(&path) {
            continue;
        }

        let Some((zone_name, rel_path)) = match_zone_path(&zones_snapshot, &path) else {
            continue;
        };

        if is_remove || !path.exists() {
            let suppressed = {
                let mut guard = inner.write().await;
                if guard
                    .suppressor
                    .is_suppressed(&zone_name, &rel_path, None, true)
                {
                    guard.events_suppressed += 1;
                    true
                } else {
                    guard
                        .last_emitted_hashes
                        .remove(&(zone_name.clone(), rel_path.clone()));
                    guard.events_emitted += 1;
                    false
                }
            };
            if suppressed {
                debug!(zone = %zone_name, path = %rel_path, "Suppressed echo delete event");
                continue;
            }

            let env = Envelope::new(
                ModuleId::M03DropZoneSync,
                &ctx.local_device.device_id,
                Payload::SyncFileChanged {
                    zone_name,
                    relative_path: rel_path,
                    sha256_hex: String::new(),
                    size_bytes: 0,
                    deleted: true,
                },
            );
            let _ = ctx.outbound_tx.send(env);
        } else {
            let meta = match fs::metadata(&path).await {
                Ok(m) if m.is_file() => m,
                _ => continue,
            };
            let sha256_hex = match compute_file_sha256(&path).await {
                Ok(h) => h,
                Err(_) => continue,
            };
            let size_bytes = meta.len();

            let should_emit = {
                let mut guard = inner.write().await;
                if guard
                    .suppressor
                    .is_suppressed(&zone_name, &rel_path, Some(&sha256_hex), false)
                {
                    guard.events_suppressed += 1;
                    false
                } else {
                    let key = (zone_name.clone(), rel_path.clone());
                    let unchanged = guard
                        .last_emitted_hashes
                        .get(&key)
                        .map(|prev| prev.eq_ignore_ascii_case(&sha256_hex))
                        .unwrap_or(false);
                    if unchanged {
                        false
                    } else {
                        guard.last_emitted_hashes.insert(key, sha256_hex.clone());
                        guard.events_emitted += 1;
                        true
                    }
                }
            };

            if !should_emit {
                debug!(zone = %zone_name, path = %rel_path, "Suppressed duplicate/echo upsert event");
                continue;
            }

            let env = Envelope::new(
                ModuleId::M03DropZoneSync,
                &ctx.local_device.device_id,
                Payload::SyncFileChanged {
                    zone_name,
                    relative_path: rel_path,
                    sha256_hex,
                    size_bytes,
                    deleted: false,
                },
            );
            let _ = ctx.outbound_tx.send(env);
        }
    }
}

fn match_zone_path(zones: &[(String, PathBuf)], abs_path: &Path) -> Option<(String, String)> {
    for (zone_name, zone_root) in zones {
        if let Ok(rel) = abs_path.strip_prefix(zone_root) {
            let norm = rel
                .components()
                .filter_map(|c| match c {
                    Component::Normal(seg) => Some(seg.to_string_lossy().to_string()),
                    _ => None,
                })
                .collect::<Vec<_>>()
                .join("/");
            if !norm.is_empty() {
                return Some((zone_name.clone(), norm));
            }
        }
    }
    None
}

/// Recursively scans a drop zone directory and computes a deterministic sorted manifest.
pub async fn scan_zone_manifest(zone_root: &Path) -> ProtoResult<Vec<SyncEntry>> {
    let mut entries = Vec::new();
    if !zone_root.exists() {
        return Ok(entries);
    }

    let mut stack = vec![zone_root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let mut rd = fs::read_dir(&dir).await?;
        while let Some(entry) = rd.next_entry().await? {
            let path = entry.path();
            if is_ignored_sync_file(&path) {
                continue;
            }
            let ft = entry.file_type().await?;
            if ft.is_dir() {
                stack.push(path);
            } else if ft.is_file() {
                let meta = entry.metadata().await?;
                let rel = path
                    .strip_prefix(zone_root)
                    .map_err(|e| ProtoError::Module(e.to_string()))?;
                let rel_norm = rel
                    .components()
                    .filter_map(|c| match c {
                        Component::Normal(s) => Some(s.to_string_lossy().to_string()),
                        _ => None,
                    })
                    .collect::<Vec<_>>()
                    .join("/");
                if rel_norm.is_empty() {
                    continue;
                }
                let sha256_hex = match compute_file_sha256(&path).await {
                    Ok(h) => h,
                    Err(err) => {
                        warn!(path = %path.display(), error = %err, "Skipping unreadable file during drop zone scan");
                        continue;
                    }
                };
                let modified_unix_ms = meta
                    .modified()
                    .ok()
                    .map(|t| DateTime::<Utc>::from(t).timestamp_millis())
                    .unwrap_or_else(|| Utc::now().timestamp_millis());

                entries.push(SyncEntry {
                    relative_path: rel_norm,
                    sha256_hex,
                    size_bytes: meta.len(),
                    modified_unix_ms,
                });
            }
        }
    }

    entries.sort_by(|a, b| a.relative_path.cmp(&b.relative_path));
    Ok(entries)
}

fn is_ignored_sync_file(path: &Path) -> bool {
    let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
        return false;
    };
    name.ends_with(".roasd.part")
        || name.ends_with(".roasd.part.meta")
        || name.ends_with(".tmp")
        || name.ends_with(".swp")
        || name.ends_with('~')
        || name.starts_with(".~")
}

fn expand_tilde_path(raw: &str) -> PathBuf {
    if let Some(rest) = raw.strip_prefix("~/") {
        if let Some(user_dirs) = UserDirs::new() {
            return user_dirs.home_dir().join(rest);
        }
    } else if raw == "~" {
        if let Some(user_dirs) = UserDirs::new() {
            return user_dirs.home_dir().to_path_buf();
        }
    }
    PathBuf::from(raw)
}

fn default_zones() -> Vec<DropZoneConfig> {
    let (drop_path, screenshots_path) = if let Some(user_dirs) = UserDirs::new() {
        let drop = user_dirs.home_dir().join("RoasdDrop");
        let pics = user_dirs
            .picture_dir()
            .map(|p| p.join("RoasdScreenshots"))
            .unwrap_or_else(|| {
                user_dirs
                    .home_dir()
                    .join("Pictures")
                    .join("RoasdScreenshots")
            });
        (drop, pics)
    } else {
        let base = std::env::temp_dir().join("roasd-zones");
        (base.join("RoasdDrop"), base.join("RoasdScreenshots"))
    };

    vec![
        DropZoneConfig {
            name: "RoasdDrop".to_string(),
            path: drop_path,
            enabled: true,
            last_scan_at: None,
            file_count: 0,
        },
        DropZoneConfig {
            name: "RoasdScreenshots".to_string(),
            path: screenshots_path,
            enabled: true,
            last_scan_at: None,
            file_count: 0,
        },
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use uuid::Uuid;

    fn entry(path: &str, hash: &str, size: u64, mtime: i64) -> SyncEntry {
        SyncEntry {
            relative_path: path.to_string(),
            sha256_hex: hash.to_string(),
            size_bytes: size,
            modified_unix_ms: mtime,
        }
    }

    #[test]
    fn test_manifest_diffing_bidirectional_and_conflicts() {
        let local = vec![
            entry("same.txt", "aaa111", 10, 1000),
            entry("local_only.md", "bbb222", 20, 1000),
            entry("newer_local.png", "ccc333", 30, 2000),
            entry("newer_remote.png", "ddd444", 40, 1000),
            entry("conflict.json", "eee555", 50, 3000),
        ];

        let remote = vec![
            entry("same.txt", "AAA111", 10, 1500),
            entry("remote_only.pdf", "fff666", 60, 1000),
            entry("newer_local.png", "ccc999", 30, 1500),
            entry("newer_remote.png", "ddd999", 42, 2500),
            entry("conflict.json", "eee999", 55, 3000),
        ];

        let diff = diff_manifests(&local, &remote);

        assert_eq!(diff.in_sync, vec!["same.txt".to_string()]);
        assert_eq!(
            diff.to_push
                .iter()
                .map(|e| e.relative_path.as_str())
                .collect::<Vec<_>>(),
            vec!["local_only.md", "newer_local.png"]
        );
        assert_eq!(
            diff.to_pull
                .iter()
                .map(|e| e.relative_path.as_str())
                .collect::<Vec<_>>(),
            vec!["newer_remote.png", "remote_only.pdf"]
        );
        assert_eq!(diff.conflicts.len(), 1);
        assert_eq!(diff.conflicts[0].relative_path, "conflict.json");
    }

    #[test]
    fn test_echo_suppressor_prevents_sync_loops() {
        let mut sup = EchoSuppressor::new(Duration::from_secs(10));
        sup.suppress("RoasdDrop", "notes/todo.txt", Some("deadbeef".into()), false);

        assert!(sup.is_suppressed("RoasdDrop", "notes/todo.txt", Some("DEADBEEF"), false));
        // Different content hash means user locally edited the file -> must NOT suppress.
        assert!(!sup.is_suppressed("RoasdDrop", "notes/todo.txt", Some("cafebabe"), false));
        // Different zone or file -> must NOT suppress.
        assert!(!sup.is_suppressed("RoasdScreenshots", "notes/todo.txt", Some("deadbeef"), false));

        // Deletion suppression works independently.
        sup.suppress("RoasdDrop", "old.png", None, true);
        assert!(sup.is_suppressed("RoasdDrop", "old.png", None, true));
        assert!(!sup.is_suppressed("RoasdDrop", "old.png", Some("abc"), false));
    }

    #[tokio::test]
    async fn test_scan_zone_manifest_skips_part_files() {
        let tmp = std::env::temp_dir().join(format!("roasd-m03-test-{}", Uuid::new_v4()));
        fs::create_dir_all(tmp.join("sub")).await.unwrap();
        fs::write(tmp.join("hello.txt"), b"roasd").await.unwrap();
        fs::write(tmp.join("sub").join("img.bin"), b"123456")
            .await
            .unwrap();
        fs::write(tmp.join("in_progress.bin.roasd.part"), b"partial")
            .await
            .unwrap();
        fs::write(tmp.join("in_progress.bin.roasd.part.meta"), b"{}")
            .await
            .unwrap();

        let entries = scan_zone_manifest(&tmp).await.unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].relative_path, "hello.txt");
        assert_eq!(entries[0].size_bytes, 5);
        assert_eq!(entries[1].relative_path, "sub/img.bin");
        assert_eq!(entries[1].size_bytes, 6);

        let _ = fs::remove_dir_all(&tmp).await;
    }
}
