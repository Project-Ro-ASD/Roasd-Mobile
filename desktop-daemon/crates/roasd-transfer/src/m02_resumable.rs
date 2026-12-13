//! Module M02: Resumable Chunked File Transfer with relative folder hierarchy preservation,
//! `.roasd.part` sidecar byte-offset resume, streaming SHA-256 verification, and multi-transfer queue.

use std::collections::HashMap;
use std::ffi::OsString;
use std::io::SeekFrom;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use async_trait::async_trait;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chrono::{DateTime, Utc};
use directories::UserDirs;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use tokio::fs::{self, File, OpenOptions};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::sync::RwLock;
use tracing::{debug, info, warn};
use uuid::Uuid;

pub const DEFAULT_CHUNK_SIZE: u32 = 256 * 1024; // 256 KiB
const HASH_READ_BUFFER: usize = 64 * 1024; // 64 KiB streaming hash buffer
const PART_SUFFIX: &str = ".roasd.part";
const META_SUFFIX: &str = ".roasd.part.meta";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransferDirection {
    Inbound,
    Outbound,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransferState {
    Queued,
    InProgress,
    Paused,
    Completed,
    Cancelled,
    Failed,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransferRecord {
    pub transfer_id: Uuid,
    pub direction: TransferDirection,
    pub relative_path: String,
    pub local_path: PathBuf,
    pub total_bytes: u64,
    pub transferred_bytes: u64,
    pub chunk_size: u32,
    pub sha256_hex: String,
    pub state: TransferState,
    pub verified_sha256: Option<bool>,
    pub error: Option<String>,
    pub created_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
}

impl TransferRecord {
    pub fn progress_percent(&self) -> f32 {
        if self.total_bytes == 0 {
            if self.state == TransferState::Completed {
                100.0
            } else {
                0.0
            }
        } else {
            ((self.transferred_bytes as f64 / self.total_bytes as f64) * 100.0).min(100.0) as f32
        }
    }
}

/// Persistent JSON sidecar written alongside `<file>.roasd.part` so interrupted transfers
/// can resume cleanly from the exact last persisted byte offset after disconnect or restart.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PartSidecarMeta {
    pub transfer_id: Uuid,
    pub relative_path: String,
    pub total_bytes: u64,
    pub chunk_size: u32,
    pub expected_sha256: String,
    pub received_bytes: u64,
    pub updated_at: DateTime<Utc>,
}

struct TransferInner {
    state: ModuleState,
    enabled: bool,
    download_dir: PathBuf,
    transfers: HashMap<Uuid, TransferRecord>,
    cancel_flags: HashMap<Uuid, Arc<AtomicBool>>,
    bytes_sent_total: u64,
    bytes_received_total: u64,
}

pub struct ResumableTransferModule {
    inner: Arc<RwLock<TransferInner>>,
}

impl Default for ResumableTransferModule {
    fn default() -> Self {
        Self::new()
    }
}

impl ResumableTransferModule {
    pub fn new() -> Self {
        Self::with_download_dir(default_download_dir())
    }

    pub fn with_download_dir(download_dir: PathBuf) -> Self {
        Self {
            inner: Arc::new(RwLock::new(TransferInner {
                state: ModuleState::Inactive,
                enabled: true,
                download_dir,
                transfers: HashMap::new(),
                cancel_flags: HashMap::new(),
                bytes_sent_total: 0,
                bytes_received_total: 0,
            })),
        }
    }

    pub async fn download_dir(&self) -> PathBuf {
        self.inner.read().await.download_dir.clone()
    }

    pub async fn get_transfer(&self, transfer_id: Uuid) -> Option<TransferRecord> {
        self.inner.read().await.transfers.get(&transfer_id).cloned()
    }

    /// Scans `download_dir` for any unfinished `.roasd.part.meta` sidecar files so they appear
    /// in the transfer queue immediately as `Paused` (resumable).
    async fn discover_resumable_sidecars(&self) -> ProtoResult<usize> {
        let root = self.inner.read().await.download_dir.clone();
        if !root.exists() {
            return Ok(0);
        }

        let mut sidecars = Vec::new();
        collect_sidecar_metas(&root, &mut sidecars).await?;

        let mut loaded = 0usize;
        let mut guard = self.inner.write().await;
        for meta_path in sidecars {
            if let Ok(bytes) = fs::read(&meta_path).await {
                if let Ok(meta) = serde_json::from_slice::<PartSidecarMeta>(&bytes) {
                    let final_path = match sanitize_relative_path(&meta.relative_path) {
                        Ok((_, rel_buf)) => guard.download_dir.join(rel_buf),
                        Err(_) => continue,
                    };
                    let part_path = part_path_for(&final_path);
                    let disk_bytes = fs::metadata(&part_path)
                        .await
                        .map(|m| m.len())
                        .unwrap_or(0);
                    let resumed = meta.received_bytes.min(disk_bytes).min(meta.total_bytes);

                    guard
                        .transfers
                        .entry(meta.transfer_id)
                        .or_insert_with(|| TransferRecord {
                            transfer_id: meta.transfer_id,
                            direction: TransferDirection::Inbound,
                            relative_path: meta.relative_path.clone(),
                            local_path: final_path,
                            total_bytes: meta.total_bytes,
                            transferred_bytes: resumed,
                            chunk_size: meta.chunk_size,
                            sha256_hex: meta.expected_sha256.clone(),
                            state: TransferState::Paused,
                            verified_sha256: None,
                            error: None,
                            created_at: meta.updated_at,
                            updated_at: meta.updated_at,
                        });
                    loaded += 1;
                }
            }
        }
        Ok(loaded)
    }

    async fn handle_offer(
        &self,
        transfer_id: Uuid,
        relative_path: &str,
        total_bytes: u64,
        chunk_size: u32,
        sha256_hex: &str,
        ctx: &ModuleContext,
    ) -> ProtoResult<Envelope> {
        let (norm_rel, rel_buf) = sanitize_relative_path(relative_path)?;
        let download_dir = self.inner.read().await.download_dir.clone();
        let final_path = download_dir.join(&rel_buf);

        if let Some(parent) = final_path.parent() {
            fs::create_dir_all(parent).await?;
        }

        let part_path = part_path_for(&final_path);
        let meta_path = meta_path_for(&final_path);
        let effective_chunk = if chunk_size == 0 {
            DEFAULT_CHUNK_SIZE
        } else {
            chunk_size
        };

        // Case 1: Final file already exists with exact size & matching SHA-256.
        if let Ok(existing_meta) = fs::metadata(&final_path).await {
            if existing_meta.is_file() && existing_meta.len() == total_bytes {
                if let Ok(existing_hash) = compute_file_sha256(&final_path).await {
                    if existing_hash.eq_ignore_ascii_case(sha256_hex) {
                        let now = Utc::now();
                        let mut guard = self.inner.write().await;
                        guard.transfers.insert(
                            transfer_id,
                            TransferRecord {
                                transfer_id,
                                direction: TransferDirection::Inbound,
                                relative_path: norm_rel,
                                local_path: final_path,
                                total_bytes,
                                transferred_bytes: total_bytes,
                                chunk_size: effective_chunk,
                                sha256_hex: sha256_hex.to_lowercase(),
                                state: TransferState::Completed,
                                verified_sha256: Some(true),
                                error: None,
                                created_at: now,
                                updated_at: now,
                            },
                        );
                        return Ok(Envelope::new(
                            ModuleId::M02ResumableTransfer,
                            &ctx.local_device.device_id,
                            Payload::TransferResumeAck {
                                transfer_id,
                                resume_offset: total_bytes,
                                accepted: true,
                            },
                        ));
                    }
                }
            }
        }

        // Case 2: Check existing `.roasd.part` + `.roasd.part.meta` sidecar for resumable offset.
        let mut resume_offset = 0u64;
        if let (Ok(meta_bytes), Ok(part_stat)) =
            (fs::read(&meta_path).await, fs::metadata(&part_path).await)
        {
            if part_stat.is_file() {
                if let Ok(existing_sidecar) = serde_json::from_slice::<PartSidecarMeta>(&meta_bytes)
                {
                    if existing_sidecar.total_bytes == total_bytes
                        && existing_sidecar
                            .expected_sha256
                            .eq_ignore_ascii_case(sha256_hex)
                    {
                        resume_offset = existing_sidecar
                            .received_bytes
                            .min(part_stat.len())
                            .min(total_bytes);
                        info!(
                            transfer_id = %transfer_id,
                            relative_path = %norm_rel,
                            resume_offset,
                            total_bytes,
                            "Resuming chunked transfer from .roasd.part sidecar"
                        );
                    }
                }
            }
        }

        if resume_offset == 0 {
            // Fresh transfer: create/truncate the `.roasd.part` file.
            File::create(&part_path).await?;
        }

        let now = Utc::now();
        let sidecar = PartSidecarMeta {
            transfer_id,
            relative_path: norm_rel.clone(),
            total_bytes,
            chunk_size: effective_chunk,
            expected_sha256: sha256_hex.to_lowercase(),
            received_bytes: resume_offset,
            updated_at: now,
        };
        write_sidecar_meta(&meta_path, &sidecar).await?;

        {
            let mut guard = self.inner.write().await;
            guard.transfers.insert(
                transfer_id,
                TransferRecord {
                    transfer_id,
                    direction: TransferDirection::Inbound,
                    relative_path: norm_rel,
                    local_path: final_path.clone(),
                    total_bytes,
                    transferred_bytes: resume_offset,
                    chunk_size: effective_chunk,
                    sha256_hex: sha256_hex.to_lowercase(),
                    state: if total_bytes == 0 {
                        TransferState::Completed
                    } else {
                        TransferState::InProgress
                    },
                    verified_sha256: None,
                    error: None,
                    created_at: now,
                    updated_at: now,
                },
            );
            guard
                .cancel_flags
                .insert(transfer_id, Arc::new(AtomicBool::new(false)));
            guard.state = ModuleState::Active;
        }

        // Handle 0-byte empty file immediately.
        if total_bytes == 0 {
            let hash = compute_file_sha256(&part_path).await?;
            let verified = hash.eq_ignore_ascii_case(sha256_hex);
            if verified {
                fs::rename(&part_path, &final_path).await?;
                let _ = fs::remove_file(&meta_path).await;
                notify_inbound_complete(&final_path);
            }
            let mut guard = self.inner.write().await;
            if let Some(rec) = guard.transfers.get_mut(&transfer_id) {
                rec.verified_sha256 = Some(verified);
                rec.state = if verified {
                    TransferState::Completed
                } else {
                    TransferState::Failed
                };
            }
        }

        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

        Ok(Envelope::new(
            ModuleId::M02ResumableTransfer,
            &ctx.local_device.device_id,
            Payload::TransferResumeAck {
                transfer_id,
                resume_offset,
                accepted: true,
            },
        ))
    }

    async fn handle_chunk(
        &self,
        transfer_id: Uuid,
        offset: u64,
        length: u32,
        data_b64: &str,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        let decoded = B64
            .decode(data_b64)
            .map_err(|e| ProtoError::Module(format!("invalid chunk base64: {}", e)))?;

        if decoded.len() != length as usize {
            return Err(ProtoError::Module(format!(
                "chunk length mismatch for {}: declared {}, decoded {}",
                transfer_id,
                length,
                decoded.len()
            )));
        }

        let record = {
            let guard = self.inner.read().await;
            guard.transfers.get(&transfer_id).cloned()
        }
        .ok_or_else(|| ProtoError::Module(format!("unknown transfer_id: {}", transfer_id)))?;

        if record.state == TransferState::Cancelled {
            debug!(transfer_id = %transfer_id, "Ignoring chunk for cancelled transfer");
            return Ok(None);
        }

        let chunk_end = offset.saturating_add(decoded.len() as u64);
        if offset > record.total_bytes || chunk_end > record.total_bytes {
            return Err(ProtoError::Module(format!(
                "chunk range {}..{} exceeds declared file size {} for {}",
                offset, chunk_end, record.total_bytes, transfer_id
            )));
        }

        let part_path = part_path_for(&record.local_path);
        let meta_path = meta_path_for(&record.local_path);

        let mut file = OpenOptions::new()
            .create(true)
            .write(true)
            .open(&part_path)
            .await?;
        file.seek(SeekFrom::Start(offset)).await?;
        file.write_all(&decoded).await?;
        file.flush().await?;

        let new_received = record
            .transferred_bytes
            .max(chunk_end)
            .min(record.total_bytes);
        let now = Utc::now();

        let sidecar = PartSidecarMeta {
            transfer_id,
            relative_path: record.relative_path.clone(),
            total_bytes: record.total_bytes,
            chunk_size: record.chunk_size,
            expected_sha256: record.sha256_hex.clone(),
            received_bytes: new_received,
            updated_at: now,
        };
        write_sidecar_meta(&meta_path, &sidecar).await?;

        {
            let mut guard = self.inner.write().await;
            guard.bytes_received_total = guard
                .bytes_received_total
                .saturating_add(decoded.len() as u64);
            if let Some(rec) = guard.transfers.get_mut(&transfer_id) {
                rec.transferred_bytes = new_received;
                rec.state = TransferState::InProgress;
                rec.updated_at = now;
            }
        }

        if new_received >= record.total_bytes {
            let computed = compute_file_sha256(&part_path).await?;
            let verified = computed.eq_ignore_ascii_case(&record.sha256_hex);

            if verified {
                if let Some(parent) = record.local_path.parent() {
                    fs::create_dir_all(parent).await?;
                }
                fs::rename(&part_path, &record.local_path).await?;
                let _ = fs::remove_file(&meta_path).await;
                info!(
                    transfer_id = %transfer_id,
                    path = %record.local_path.display(),
                    sha256 = %computed,
                    "Transfer completed and SHA-256 verified"
                );
                notify_inbound_complete(&record.local_path);
            } else {
                warn!(
                    transfer_id = %transfer_id,
                    expected = %record.sha256_hex,
                    computed = %computed,
                    "Transfer SHA-256 verification failed"
                );
            }

            {
                let mut guard = self.inner.write().await;
                if let Some(rec) = guard.transfers.get_mut(&transfer_id) {
                    rec.verified_sha256 = Some(verified);
                    rec.updated_at = Utc::now();
                    if verified {
                        rec.state = TransferState::Completed;
                    } else {
                        rec.state = TransferState::Failed;
                        rec.error = Some(format!(
                            "SHA-256 mismatch (expected {}, got {})",
                            record.sha256_hex, computed
                        ));
                    }
                }
                guard.cancel_flags.remove(&transfer_id);
                refresh_module_state(&mut guard);
            }

            let _ = ctx
                .event_tx
                .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

            return Ok(Some(Envelope::new(
                ModuleId::M02ResumableTransfer,
                &ctx.local_device.device_id,
                Payload::TransferComplete {
                    transfer_id,
                    verified_sha256: verified,
                },
            )));
        }

        Ok(None)
    }

    async fn handle_resume_ack(
        &self,
        transfer_id: Uuid,
        resume_offset: u64,
        accepted: bool,
        ctx: &ModuleContext,
    ) -> ProtoResult<()> {
        let (record, cancel_flag) = {
            let mut guard = self.inner.write().await;
            let rec = match guard.transfers.get_mut(&transfer_id) {
                Some(r) => r,
                None => return Ok(()),
            };

            if !accepted {
                rec.state = TransferState::Cancelled;
                rec.error = Some("peer rejected transfer offer".to_string());
                rec.updated_at = Utc::now();
                refresh_module_state(&mut guard);
                return Ok(());
            }

            if resume_offset >= rec.total_bytes {
                rec.transferred_bytes = rec.total_bytes;
                rec.state = TransferState::Completed;
                rec.verified_sha256 = Some(true);
                rec.updated_at = Utc::now();
                refresh_module_state(&mut guard);
                return Ok(());
            }

            rec.transferred_bytes = resume_offset;
            rec.state = TransferState::InProgress;
            rec.updated_at = Utc::now();
            let rec_clone = rec.clone();
            guard.state = ModuleState::Active;
            let flag = guard
                .cancel_flags
                .entry(transfer_id)
                .or_insert_with(|| Arc::new(AtomicBool::new(false)))
                .clone();
            (rec_clone, flag)
        };

        let inner = Arc::clone(&self.inner);
        let outbound_tx = ctx.outbound_tx.clone();
        let source_device = ctx.local_device.device_id.clone();

        tokio::spawn(async move {
            if let Err(err) = stream_outbound_chunks(
                inner.clone(),
                record,
                resume_offset,
                cancel_flag,
                outbound_tx,
                source_device,
            )
            .await
            {
                warn!(transfer_id = %transfer_id, error = %err, "Outbound chunk stream failed");
                let mut guard = inner.write().await;
                if let Some(rec) = guard.transfers.get_mut(&transfer_id) {
                    if rec.state != TransferState::Cancelled {
                        rec.state = TransferState::Failed;
                        rec.error = Some(err.to_string());
                        rec.updated_at = Utc::now();
                    }
                }
                refresh_module_state(&mut guard);
            }
        });

        Ok(())
    }

    async fn handle_complete(
        &self,
        transfer_id: Uuid,
        verified_sha256: bool,
        ctx: &ModuleContext,
    ) -> ProtoResult<()> {
        {
            let mut guard = self.inner.write().await;
            if let Some(rec) = guard.transfers.get_mut(&transfer_id) {
                rec.verified_sha256 = Some(verified_sha256);
                rec.updated_at = Utc::now();
                if verified_sha256 {
                    rec.transferred_bytes = rec.total_bytes;
                    rec.state = TransferState::Completed;
                } else {
                    rec.state = TransferState::Failed;
                    rec.error = Some("peer reported SHA-256 verification failure".to_string());
                }
            }
            guard.cancel_flags.remove(&transfer_id);
            refresh_module_state(&mut guard);
        }

        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }

    async fn queue_outbound_file(
        &self,
        local_path: PathBuf,
        relative_path: String,
        chunk_size: u32,
        ctx: &ModuleContext,
    ) -> ProtoResult<TransferRecord> {
        let (norm_rel, _) = sanitize_relative_path(&relative_path)?;
        let meta = fs::metadata(&local_path).await?;
        if !meta.is_file() {
            return Err(ProtoError::Module(format!(
                "path is not a regular file: {}",
                local_path.display()
            )));
        }

        let total_bytes = meta.len();
        let sha256_hex = compute_file_sha256(&local_path).await?;
        let transfer_id = Uuid::new_v4();
        let now = Utc::now();
        let effective_chunk = if chunk_size == 0 {
            DEFAULT_CHUNK_SIZE
        } else {
            chunk_size
        };

        let record = TransferRecord {
            transfer_id,
            direction: TransferDirection::Outbound,
            relative_path: norm_rel.clone(),
            local_path,
            total_bytes,
            transferred_bytes: 0,
            chunk_size: effective_chunk,
            sha256_hex: sha256_hex.clone(),
            state: TransferState::Queued,
            verified_sha256: None,
            error: None,
            created_at: now,
            updated_at: now,
        };

        {
            let mut guard = self.inner.write().await;
            guard.transfers.insert(transfer_id, record.clone());
            guard
                .cancel_flags
                .insert(transfer_id, Arc::new(AtomicBool::new(false)));
            guard.state = ModuleState::Active;
        }

        let offer = Envelope::new(
            ModuleId::M02ResumableTransfer,
            &ctx.local_device.device_id,
            Payload::TransferOffer {
                transfer_id,
                relative_path: norm_rel,
                total_bytes,
                chunk_size: effective_chunk,
                sha256_hex,
            },
        );
        let _ = ctx.outbound_tx.send(offer);

        Ok(record)
    }
}

#[async_trait]
impl RoasdModule for ResumableTransferModule {
    fn id(&self) -> ModuleId {
        ModuleId::M02ResumableTransfer
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        let download_dir = self.inner.read().await.download_dir.clone();
        fs::create_dir_all(&download_dir).await?;
        let resumed_count = self.discover_resumable_sidecars().await?;
        {
            let mut guard = self.inner.write().await;
            guard.state = ModuleState::Ready;
        }
        info!(
            download_dir = %download_dir.display(),
            resumed_sidecars = resumed_count,
            "M02 ResumableTransferModule started"
        );
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut guard = self.inner.write().await;
        for flag in guard.cancel_flags.values() {
            flag.store(true, Ordering::SeqCst);
        }
        for rec in guard.transfers.values_mut() {
            if rec.state == TransferState::InProgress {
                rec.state = TransferState::Paused;
                rec.updated_at = Utc::now();
            }
        }
        guard.state = ModuleState::Inactive;
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::TransferOffer {
                transfer_id,
                relative_path,
                total_bytes,
                chunk_size,
                sha256_hex,
            } => {
                let ack = self
                    .handle_offer(
                        *transfer_id,
                        relative_path,
                        *total_bytes,
                        *chunk_size,
                        sha256_hex,
                        ctx,
                    )
                    .await?;
                Ok(Some(ack))
            }
            Payload::TransferResumeAck {
                transfer_id,
                resume_offset,
                accepted,
            } => {
                self.handle_resume_ack(*transfer_id, *resume_offset, *accepted, ctx)
                    .await?;
                Ok(None)
            }
            Payload::TransferChunkMeta {
                transfer_id,
                offset,
                length,
                data_b64,
            } => {
                self.handle_chunk(*transfer_id, *offset, *length, data_b64, ctx)
                    .await
            }
            Payload::TransferComplete {
                transfer_id,
                verified_sha256,
            } => {
                self.handle_complete(*transfer_id, *verified_sha256, ctx)
                    .await?;
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let guard = self.inner.read().await;
        let active_count = guard
            .transfers
            .values()
            .filter(|t| matches!(t.state, TransferState::Queued | TransferState::InProgress))
            .count();
        let completed_count = guard
            .transfers
            .values()
            .filter(|t| t.state == TransferState::Completed)
            .count();
        let paused_count = guard
            .transfers
            .values()
            .filter(|t| t.state == TransferState::Paused)
            .count();

        let summary = if active_count > 0 {
            format!("{} aktif aktarım • {} tamamlandı", active_count, completed_count)
        } else if paused_count > 0 {
            format!("{} tamamlandı • {} devam ettirilebilir", completed_count, paused_count)
        } else if completed_count > 0 {
            format!("Hazır • {} aktarım tamamlandı", completed_count)
        } else {
            "Dosya aktarımı için hazır".to_string()
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: guard.state,
            enabled: guard.enabled,
            summary,
            metrics: json!({
                "download_dir": guard.download_dir,
                "active_transfers": active_count,
                "completed_transfers": completed_count,
                "paused_transfers": paused_count,
                "total_transfers": guard.transfers.len(),
                "bytes_sent_total": guard.bytes_sent_total,
                "bytes_received_total": guard.bytes_received_total,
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
            "send_file" => {
                let raw_path = params
                    .get("path")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                let Some(raw_path) = raw_path else {
                    return Ok(json!({
                        "queued": false,
                        "reason": "missing_path",
                        "error": "Dosya yolu belirtilmedi",
                    }));
                };
                let chunk_size = params
                    .get("chunk_size")
                    .and_then(|v| v.as_u64())
                    .map(|v| v as u32)
                    .unwrap_or(DEFAULT_CHUNK_SIZE);
                let src_path = expand_user_path(raw_path);
                let meta = match fs::metadata(&src_path).await {
                    Ok(m) => m,
                    Err(err) => {
                        return Ok(json!({
                            "queued": false,
                            "reason": "not_found",
                            "path": src_path,
                            "error": format!("Dosya bulunamadı: {}", err),
                        }));
                    }
                };

                if meta.is_file() {
                    let default_name = src_path
                        .file_name()
                        .map(|n| n.to_string_lossy().to_string())
                        .unwrap_or_else(|| "file.bin".to_string());
                    let rel = params
                        .get("relative_path")
                        .and_then(|v| v.as_str())
                        .map(str::trim)
                        .filter(|s| {
                            !s.is_empty()
                                && !s.starts_with('/')
                                && !s.starts_with('\\')
                                && !Path::new(s).is_absolute()
                                && sanitize_relative_path(s).is_ok()
                        })
                        .map(|s| s.to_string())
                        .unwrap_or(default_name);
                    let record = self
                        .queue_outbound_file(src_path, rel, chunk_size, ctx)
                        .await?;
                    let _ = ctx
                        .event_tx
                        .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                    Ok(json!({
                        "queued": true,
                        "transfer_id": record.transfer_id,
                        "record": record,
                    }))
                } else if meta.is_dir() {
                    let root_name = src_path
                        .file_name()
                        .map(|n| n.to_string_lossy().to_string())
                        .unwrap_or_else(|| "folder".to_string());
                    let mut files = Vec::new();
                    collect_files_recursively(&src_path, &src_path, &root_name, &mut files).await?;

                    let mut queued = Vec::with_capacity(files.len());
                    for (full_path, rel_path) in files {
                        let rec = self
                            .queue_outbound_file(full_path, rel_path, chunk_size, ctx)
                            .await?;
                        queued.push(rec);
                    }
                    let _ = ctx
                        .event_tx
                        .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                    Ok(json!({
                        "queued": true,
                        "queued_count": queued.len(),
                        "transfers": queued,
                    }))
                } else {
                    Ok(json!({
                        "queued": false,
                        "reason": "unsupported_file_type",
                        "error": format!("Desteklenmeyen dosya türü: {}", src_path.display()),
                    }))
                }
            }
            "list_transfers" => {
                let guard = self.inner.read().await;
                let mut list: Vec<TransferRecord> = guard.transfers.values().cloned().collect();
                list.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));
                let items: Vec<serde_json::Value> = list
                    .into_iter()
                    .map(|rec| {
                        let progress = rec.progress_percent();
                        json!({
                            "transfer_id": rec.transfer_id,
                            "direction": rec.direction,
                            "relative_path": rec.relative_path,
                            "local_path": rec.local_path,
                            "total_bytes": rec.total_bytes,
                            "transferred_bytes": rec.transferred_bytes,
                            "progress_percent": progress,
                            "chunk_size": rec.chunk_size,
                            "sha256_hex": rec.sha256_hex,
                            "state": rec.state,
                            "verified_sha256": rec.verified_sha256,
                            "error": rec.error,
                            "created_at": rec.created_at,
                            "updated_at": rec.updated_at,
                        })
                    })
                    .collect();
                Ok(json!({
                    "download_dir": guard.download_dir,
                    "transfers": items,
                }))
            }
            "cancel_transfer" => {
                let Some(id_str) = params
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                else {
                    return Ok(json!({
                        "cancelled": false,
                        "reason": "not_found",
                    }));
                };
                let Ok(transfer_id) = Uuid::parse_str(id_str) else {
                    return Ok(json!({
                        "cancelled": false,
                        "reason": "not_found",
                    }));
                };
                let cleanup = params
                    .get("cleanup")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(true);

                let cleanup_target = {
                    let mut guard = self.inner.write().await;
                    if let Some(flag) = guard.cancel_flags.remove(&transfer_id) {
                        flag.store(true, Ordering::SeqCst);
                    }
                    let target = if let Some(rec) = guard.transfers.get_mut(&transfer_id) {
                        rec.state = TransferState::Cancelled;
                        rec.updated_at = Utc::now();
                        if cleanup && rec.direction == TransferDirection::Inbound {
                            Some(rec.local_path.clone())
                        } else {
                            None
                        }
                    } else {
                        return Ok(json!({
                            "cancelled": false,
                            "reason": "not_found",
                        }));
                    };
                    refresh_module_state(&mut guard);
                    target
                };

                if let Some(final_path) = cleanup_target {
                    let _ = fs::remove_file(part_path_for(&final_path)).await;
                    let _ = fs::remove_file(meta_path_for(&final_path)).await;
                }

                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

                Ok(json!({
                    "cancelled": true,
                    "transfer_id": transfer_id,
                }))
            }
            "open_file" => {
                let resolved_path: Option<PathBuf> = if let Some(raw) = params
                    .get("path")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    Some(expand_user_path(raw))
                } else if let Some(id_str) = params
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                {
                    if let Ok(tid) = Uuid::parse_str(id_str) {
                        self.inner
                            .read()
                            .await
                            .transfers
                            .get(&tid)
                            .map(|r| r.local_path.clone())
                    } else {
                        None
                    }
                } else {
                    None
                };

                let Some(target) = resolved_path else {
                    return Ok(json!({
                        "opened": false,
                        "reason": "not_found",
                    }));
                };

                let opened = if target.exists() {
                    crate::spawn_reveal_file(&target)
                } else if let Some(parent) = target.parent().filter(|p| p.exists()) {
                    crate::spawn_open_dir(parent)
                } else {
                    let dl = self.download_dir().await;
                    let _ = fs::create_dir_all(&dl).await;
                    crate::spawn_open_dir(&dl)
                };

                Ok(json!({
                    "opened": opened,
                    "path": target,
                }))
            }
            "open_download_dir" => {
                let dir = self.download_dir().await;
                let _ = fs::create_dir_all(&dir).await;
                let opened = crate::spawn_open_dir(&dir);
                Ok(json!({
                    "opened": opened,
                    "path": dir,
                }))
            }
            other => Err(ProtoError::Module(format!(
                "unknown M02 UI action '{}'",
                other
            ))),
        }
    }
}

async fn stream_outbound_chunks(
    inner: Arc<RwLock<TransferInner>>,
    record: TransferRecord,
    start_offset: u64,
    cancel_flag: Arc<AtomicBool>,
    outbound_tx: tokio::sync::broadcast::Sender<Envelope>,
    source_device: String,
) -> ProtoResult<()> {
    let mut file = File::open(&record.local_path).await?;
    file.seek(SeekFrom::Start(start_offset)).await?;

    let chunk_size = record.chunk_size.clamp(1024, 4 * 1024 * 1024) as usize;
    let mut buf = vec![0u8; chunk_size];
    let mut offset = start_offset;
    let mut chunks_sent: u64 = 0;

    loop {
        if cancel_flag.load(Ordering::SeqCst) {
            debug!(transfer_id = %record.transfer_id, "Outbound transfer cancelled mid-stream");
            return Ok(());
        }

        let n = file.read(&mut buf).await?;
        if n == 0 {
            break;
        }

        let data_b64 = B64.encode(&buf[..n]);
        let env = Envelope::new(
            ModuleId::M02ResumableTransfer,
            &source_device,
            Payload::TransferChunkMeta {
                transfer_id: record.transfer_id,
                offset,
                length: n as u32,
                data_b64,
            },
        );
        let _ = outbound_tx.send(env);

        offset = offset.saturating_add(n as u64);
        {
            let mut guard = inner.write().await;
            guard.bytes_sent_total = guard.bytes_sent_total.saturating_add(n as u64);
            if let Some(rec) = guard.transfers.get_mut(&record.transfer_id) {
                rec.transferred_bytes = offset;
                rec.updated_at = Utc::now();
            }
        }

        chunks_sent += 1;
        if chunks_sent % 4 == 0 {
            tokio::task::yield_now().await;
        }
    }

    Ok(())
}

fn notify_inbound_complete(final_path: &Path) {
    let filename = final_path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| final_path.display().to_string());
    let body = format!("{} — Klasörde açılıyor", filename);
    crate::spawn_notify("Dosya Alındı", &body);
    crate::spawn_reveal_file(final_path);
}

fn refresh_module_state(guard: &mut TransferInner) {
    let any_active = guard
        .transfers
        .values()
        .any(|t| matches!(t.state, TransferState::Queued | TransferState::InProgress));
    if guard.state != ModuleState::Inactive {
        guard.state = if any_active {
            ModuleState::Active
        } else {
            ModuleState::Ready
        };
    }
}

/// Computes streaming SHA-256 hex digest of a file without loading the full file into memory.
pub async fn compute_file_sha256(path: &Path) -> ProtoResult<String> {
    let mut file = File::open(path).await?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; HASH_READ_BUFFER];
    loop {
        let n = file.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Validates and normalizes a relative path, blocking directory traversal (`..`) and root escapes.
pub fn sanitize_relative_path(raw: &str) -> ProtoResult<(String, PathBuf)> {
    if raw.is_empty() || raw.contains('\0') {
        return Err(ProtoError::Module("invalid empty or NUL path".to_string()));
    }
    let normalized_input = raw.replace('\\', "/");
    let candidate = Path::new(&normalized_input);

    let mut clean_parts = Vec::new();
    let mut clean_buf = PathBuf::new();
    for comp in candidate.components() {
        match comp {
            Component::Normal(seg) => {
                let s = seg.to_string_lossy();
                if s.is_empty() || s.contains(':') {
                    return Err(ProtoError::Module(format!(
                        "disallowed path segment in '{}'",
                        raw
                    )));
                }
                clean_parts.push(s.to_string());
                clean_buf.push(seg);
            }
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(ProtoError::Module(format!(
                    "path traversal or absolute path rejected: '{}'",
                    raw
                )));
            }
        }
    }

    if clean_parts.is_empty() {
        return Err(ProtoError::Module(format!(
            "path resolved to empty relative path: '{}'",
            raw
        )));
    }

    Ok((clean_parts.join("/"), clean_buf))
}

pub fn part_path_for(final_path: &Path) -> PathBuf {
    let mut os = OsString::from(final_path.as_os_str());
    os.push(PART_SUFFIX);
    PathBuf::from(os)
}

pub fn meta_path_for(final_path: &Path) -> PathBuf {
    let mut os = OsString::from(final_path.as_os_str());
    os.push(META_SUFFIX);
    PathBuf::from(os)
}

async fn write_sidecar_meta(path: &Path, meta: &PartSidecarMeta) -> ProtoResult<()> {
    let json_bytes = serde_json::to_vec_pretty(meta)?;
    fs::write(path, json_bytes).await?;
    Ok(())
}

async fn collect_sidecar_metas(root: &Path, out: &mut Vec<PathBuf>) -> ProtoResult<()> {
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let mut rd = match fs::read_dir(&dir).await {
            Ok(rd) => rd,
            Err(_) => continue,
        };
        while let Some(entry) = rd.next_entry().await? {
            let path = entry.path();
            let ft = entry.file_type().await?;
            if ft.is_dir() {
                stack.push(path);
            } else if ft.is_file() {
                if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
                    if name.ends_with(META_SUFFIX) {
                        out.push(path);
                    }
                }
            }
        }
    }
    Ok(())
}

async fn collect_files_recursively(
    base_dir: &Path,
    current_dir: &Path,
    prefix: &str,
    out: &mut Vec<(PathBuf, String)>,
) -> ProtoResult<()> {
    let mut stack = vec![current_dir.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let mut rd = fs::read_dir(&dir).await?;
        while let Some(entry) = rd.next_entry().await? {
            let path = entry.path();
            let ft = entry.file_type().await?;
            if ft.is_dir() {
                stack.push(path);
            } else if ft.is_file() {
                let rel = path
                    .strip_prefix(base_dir)
                    .map_err(|e| ProtoError::Module(e.to_string()))?;
                let rel_norm = rel
                    .components()
                    .filter_map(|c| match c {
                        Component::Normal(s) => Some(s.to_string_lossy().to_string()),
                        _ => None,
                    })
                    .collect::<Vec<_>>()
                    .join("/");
                let full_rel = if prefix.is_empty() {
                    rel_norm
                } else {
                    format!("{}/{}", prefix, rel_norm)
                };
                out.push((path, full_rel));
            }
        }
    }
    out.sort_by(|a, b| a.1.cmp(&b.1));
    Ok(())
}

fn expand_user_path(raw: &str) -> PathBuf {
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

fn default_download_dir() -> PathBuf {
    if let Some(user_dirs) = UserDirs::new() {
        if let Some(dl) = user_dirs.download_dir() {
            return dl.join("RoasdTransfers");
        }
        return user_dirs.home_dir().join("RoasdTransfers");
    }
    std::env::temp_dir().join("roasd-transfers")
}

#[cfg(test)]
mod tests {
    use super::*;
    use roasd_proto::DeviceInfo;
    use tokio::sync::broadcast;

    fn test_context() -> ModuleContext {
        let (outbound_tx, _) = broadcast::channel(64);
        let (event_tx, _) = broadcast::channel(64);
        ModuleContext {
            local_device: DeviceInfo {
                device_id: "fedora-test".to_string(),
                name: "Fedora Test".to_string(),
                os: "linux".to_string(),
                model: "TestBook".to_string(),
                public_key_b64: "AAAA".to_string(),
                fingerprint: "00:11".to_string(),
                protocol_version: 1,
            },
            outbound_tx,
            event_tx,
        }
    }

    #[tokio::test]
    async fn test_chunked_resume_and_sha256_verification() {
        let tmp_dir = std::env::temp_dir().join(format!("roasd-m02-test-{}", Uuid::new_v4()));
        fs::create_dir_all(&tmp_dir).await.unwrap();

        let original_data: Vec<u8> = (0..10_000u32).map(|i| (i % 251) as u8).collect();
        let expected_sha256 = hex::encode(Sha256::digest(&original_data));
        let rel_path = "photos/2026/s24fe/sample.bin";
        let chunk_size = 3000u32;

        let ctx = test_context();
        let transfer_id_1 = Uuid::new_v4();

        // Session 1: receive first 2 chunks (6000 bytes), then simulate disconnect.
        {
            let module = ResumableTransferModule::with_download_dir(tmp_dir.clone());
            module.start(ctx.clone()).await.unwrap();

            let offer = Envelope::new(
                ModuleId::M02ResumableTransfer,
                "s24-fe",
                Payload::TransferOffer {
                    transfer_id: transfer_id_1,
                    relative_path: rel_path.to_string(),
                    total_bytes: original_data.len() as u64,
                    chunk_size,
                    sha256_hex: expected_sha256.clone(),
                },
            );
            let ack = module
                .handle_envelope(&offer, &ctx)
                .await
                .unwrap()
                .expect("expected resume ack");
            match ack.payload {
                Payload::TransferResumeAck {
                    resume_offset,
                    accepted,
                    ..
                } => {
                    assert!(accepted);
                    assert_eq!(resume_offset, 0);
                }
                other => panic!("unexpected payload: {:?}", other),
            }

            // Send chunk 0 (0..3000) and chunk 1 (3000..6000)
            for offset in [0usize, 3000usize] {
                let slice = &original_data[offset..offset + 3000];
                let chunk_env = Envelope::new(
                    ModuleId::M02ResumableTransfer,
                    "s24-fe",
                    Payload::TransferChunkMeta {
                        transfer_id: transfer_id_1,
                        offset: offset as u64,
                        length: slice.len() as u32,
                        data_b64: B64.encode(slice),
                    },
                );
                let resp = module.handle_envelope(&chunk_env, &ctx).await.unwrap();
                assert!(resp.is_none());
            }

            // Verify `.roasd.part` and sidecar exist on disk before disconnect.
            let final_path = tmp_dir.join("photos").join("2026").join("s24fe").join("sample.bin");
            assert!(part_path_for(&final_path).exists());
            assert!(meta_path_for(&final_path).exists());
            assert!(!final_path.exists());
            module.stop().await.unwrap();
        }

        // Session 2 (after simulated restart/disconnect): re-offer same file, must resume at 6000!
        {
            let module = ResumableTransferModule::with_download_dir(tmp_dir.clone());
            module.start(ctx.clone()).await.unwrap();

            let transfer_id_2 = Uuid::new_v4();
            let offer = Envelope::new(
                ModuleId::M02ResumableTransfer,
                "s24-fe",
                Payload::TransferOffer {
                    transfer_id: transfer_id_2,
                    relative_path: rel_path.to_string(),
                    total_bytes: original_data.len() as u64,
                    chunk_size,
                    sha256_hex: expected_sha256.clone(),
                },
            );
            let ack = module
                .handle_envelope(&offer, &ctx)
                .await
                .unwrap()
                .expect("expected resume ack");
            let resumed_from = match ack.payload {
                Payload::TransferResumeAck {
                    resume_offset,
                    accepted,
                    ..
                } => {
                    assert!(accepted);
                    resume_offset
                }
                other => panic!("unexpected payload: {:?}", other),
            };
            assert_eq!(resumed_from, 6000);

            // Send remaining bytes: 6000..9000 and 9000..10000
            for (offset, end) in [(6000usize, 9000usize), (9000usize, 10_000usize)] {
                let slice = &original_data[offset..end];
                let chunk_env = Envelope::new(
                    ModuleId::M02ResumableTransfer,
                    "s24-fe",
                    Payload::TransferChunkMeta {
                        transfer_id: transfer_id_2,
                        offset: offset as u64,
                        length: slice.len() as u32,
                        data_b64: B64.encode(slice),
                    },
                );
                let resp = module.handle_envelope(&chunk_env, &ctx).await.unwrap();
                if end == 10_000 {
                    let complete = resp.expect("expected TransferComplete on final chunk");
                    match complete.payload {
                        Payload::TransferComplete {
                            verified_sha256, ..
                        } => assert!(verified_sha256),
                        other => panic!("unexpected payload: {:?}", other),
                    }
                } else {
                    assert!(resp.is_none());
                }
            }

            let final_path = tmp_dir.join("photos").join("2026").join("s24fe").join("sample.bin");
            assert!(final_path.exists());
            assert!(!part_path_for(&final_path).exists());
            assert!(!meta_path_for(&final_path).exists());

            let written = fs::read(&final_path).await.unwrap();
            assert_eq!(written, original_data);

            let rec = module.get_transfer(transfer_id_2).await.unwrap();
            assert_eq!(rec.state, TransferState::Completed);
            assert_eq!(rec.verified_sha256, Some(true));
        }

        let _ = fs::remove_dir_all(&tmp_dir).await;
    }

    #[tokio::test]
    async fn test_corrupted_chunk_fails_sha256() {
        let tmp_dir = std::env::temp_dir().join(format!("roasd-m02-bad-{}", Uuid::new_v4()));
        fs::create_dir_all(&tmp_dir).await.unwrap();

        let ctx = test_context();
        let module = ResumableTransferModule::with_download_dir(tmp_dir.clone());
        module.start(ctx.clone()).await.unwrap();

        let transfer_id = Uuid::new_v4();
        let good_bytes = b"hello world roasd";
        let expected_sha = hex::encode(Sha256::digest(good_bytes));

        let offer = Envelope::new(
            ModuleId::M02ResumableTransfer,
            "s24-fe",
            Payload::TransferOffer {
                transfer_id,
                relative_path: "corrupt.txt".to_string(),
                total_bytes: good_bytes.len() as u64,
                chunk_size: 1024,
                sha256_hex: expected_sha,
            },
        );
        module.handle_envelope(&offer, &ctx).await.unwrap();

        let bad_bytes = b"hello XXXXX roasd";
        let chunk = Envelope::new(
            ModuleId::M02ResumableTransfer,
            "s24-fe",
            Payload::TransferChunkMeta {
                transfer_id,
                offset: 0,
                length: bad_bytes.len() as u32,
                data_b64: B64.encode(bad_bytes),
            },
        );
        let resp = module
            .handle_envelope(&chunk, &ctx)
            .await
            .unwrap()
            .expect("expected TransferComplete");
        match resp.payload {
            Payload::TransferComplete {
                verified_sha256, ..
            } => assert!(!verified_sha256),
            other => panic!("unexpected payload: {:?}", other),
        }

        let rec = module.get_transfer(transfer_id).await.unwrap();
        assert_eq!(rec.state, TransferState::Failed);
        assert_eq!(rec.verified_sha256, Some(false));

        let _ = fs::remove_dir_all(&tmp_dir).await;
    }

    #[test]
    fn test_sanitize_relative_path_rejects_traversal() {
        assert!(sanitize_relative_path("../../etc/passwd").is_err());
        assert!(sanitize_relative_path("/etc/passwd").is_err());
        assert!(sanitize_relative_path("a/../../b").is_err());
        assert!(sanitize_relative_path("").is_err());

        let (norm, buf) = sanitize_relative_path("DCIM\\Camera\\IMG_001.jpg").unwrap();
        assert_eq!(norm, "DCIM/Camera/IMG_001.jpg");
        assert_eq!(buf, PathBuf::from("DCIM").join("Camera").join("IMG_001.jpg"));
    }

    #[tokio::test]
    async fn test_forgiving_cancel_and_absolute_relative_path() {
        let tmp_dir = std::env::temp_dir().join(format!("roasd-m02-forgive-{}", Uuid::new_v4()));
        fs::create_dir_all(&tmp_dir).await.unwrap();
        let sample = tmp_dir.join("notes.txt");
        fs::write(&sample, b"hello").await.unwrap();

        let ctx = test_context();
        let module = ResumableTransferModule::with_download_dir(tmp_dir.clone());
        module.start(ctx.clone()).await.unwrap();

        // Invalid UUID cancel returns clean JSON, never Err
        let res = module
            .handle_ui_action("cancel_transfer", json!({ "transfer_id": "not-a-uuid" }), &ctx)
            .await
            .unwrap();
        assert_eq!(res["cancelled"], json!(false));
        assert_eq!(res["reason"], json!("not_found"));

        // send_file with absolute relative_path defaults to file_name() instead of failing
        let send_res = module
            .handle_ui_action(
                "send_file",
                json!({ "path": sample, "relative_path": "/abs/path/ignored.txt" }),
                &ctx,
            )
            .await
            .unwrap();
        assert_eq!(send_res["queued"], json!(true));
        assert_eq!(send_res["record"]["relative_path"], json!("notes.txt"));

        let _ = fs::remove_dir_all(&tmp_dir).await;
    }
}
