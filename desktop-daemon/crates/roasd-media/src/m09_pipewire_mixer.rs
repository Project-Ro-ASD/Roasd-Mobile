//! Module 09: Live Per-Application PipeWire Audio Mixer & Audio Ducking.
//!
//! Parses live per-application audio streams on Fedora PipeWire via `pactl list sink-inputs`
//! (with `wpctl status` fallback) into [`AudioAppStream`] snapshots, executes per-app volume
//! (`0.0..=1.5`) and mute changes, and provides reversible audio ducking (e.g., automatically
//! lowering desktop media during incoming S24 FE phone calls).

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use roasd_proto::envelope::AudioAppStream;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info};

use crate::m06_screen_mirror::command_in_path;
use crate::{run_cmd_output_timeout, run_cmd_status_timeout};

/// Minimum and maximum allowed per-application volume gain (`0.0..=1.5`, i.e. 0%–150%).
pub const MIN_VOLUME: f32 = 0.0;
pub const MAX_VOLUME: f32 = 1.5;

/// Parse Fedora PipeWire (`pipewire-pulse`) `pactl list sink-inputs` output into [`AudioAppStream`]s.
pub fn parse_pactl_sink_inputs(output: &str) -> Vec<AudioAppStream> {
    let mut streams = Vec::new();

    let mut current_id: Option<u32> = None;
    let mut app_name: Option<String> = None;
    let mut process_binary: Option<String> = None;
    let mut node_name: Option<String> = None;
    let mut media_name: Option<String> = None;
    let mut volume: f32 = 1.0;
    let mut muted = false;

    let flush = |streams: &mut Vec<AudioAppStream>,
                 id_opt: &mut Option<u32>,
                 app: &mut Option<String>,
                 bin: &mut Option<String>,
                 node: &mut Option<String>,
                 media: &mut Option<String>,
                 vol: &mut f32,
                 is_muted: &mut bool| {
        if let Some(stream_id) = id_opt.take() {
            let resolved_app = app
                .take()
                .or_else(|| bin.take())
                .or_else(|| node.take())
                .unwrap_or_else(|| format!("Stream #{stream_id}"));
            let resolved_media = media.take().unwrap_or_default();
            streams.push(AudioAppStream {
                stream_id,
                app_name: resolved_app,
                media_name: resolved_media,
                volume: vol.clamp(MIN_VOLUME, MAX_VOLUME),
                muted: *is_muted,
            });
        }
        *app = None;
        *bin = None;
        *node = None;
        *media = None;
        *vol = 1.0;
        *is_muted = false;
    };

    for raw_line in output.lines() {
        let trimmed = raw_line.trim();
        if let Some(rest) = trimmed.strip_prefix("Sink Input #") {
            flush(
                &mut streams,
                &mut current_id,
                &mut app_name,
                &mut process_binary,
                &mut node_name,
                &mut media_name,
                &mut volume,
                &mut muted,
            );
            current_id = rest.trim().parse::<u32>().ok();
            continue;
        }

        if current_id.is_none() {
            continue;
        }

        if let Some(rest) = trimmed.strip_prefix("Mute:") {
            muted = rest.trim().eq_ignore_ascii_case("yes");
        } else if let Some(rest) = trimmed.strip_prefix("Volume:") {
            if let Some(parsed_vol) = extract_pactl_volume_ratio(rest) {
                volume = parsed_vol;
            }
        } else if let Some((key, val)) = trimmed.split_once('=') {
            let k = key.trim();
            let v = unquote_property(val.trim());
            match k {
                "application.name" if !v.is_empty() => app_name = Some(v),
                "application.process.binary" if !v.is_empty() => process_binary = Some(v),
                "node.name" if !v.is_empty() => node_name = Some(v),
                "media.name" if !v.is_empty() => media_name = Some(v),
                _ => {}
            }
        }
    }

    flush(
        &mut streams,
        &mut current_id,
        &mut app_name,
        &mut process_binary,
        &mut node_name,
        &mut media_name,
        &mut volume,
        &mut muted,
    );

    streams
}

/// Extract average percentage across channels from a `pactl` `Volume:` line and clamp to `0.0..=1.5`.
fn extract_pactl_volume_ratio(volume_line: &str) -> Option<f32> {
    let mut sum = 0.0f32;
    let mut count = 0u32;

    for token in volume_line.split_whitespace() {
        let cleaned = token.trim_matches(|c: char| c == ',' || c == '/');
        if let Some(pct_str) = cleaned.strip_suffix('%') {
            if let Ok(pct) = pct_str.parse::<f32>() {
                sum += pct / 100.0;
                count += 1;
            }
        }
    }

    if count > 0 {
        Some((sum / count as f32).clamp(MIN_VOLUME, MAX_VOLUME))
    } else {
        None
    }
}

fn unquote_property(raw: &str) -> String {
    let s = raw.trim();
    if s.len() >= 2 && s.starts_with('"') && s.ends_with('"') {
        s[1..s.len() - 1].replace("\\\"", "\"")
    } else {
        s.to_string()
    }
}

/// Fallback parser for WirePlumber `wpctl status` `Streams:` section.
pub fn parse_wpctl_streams(output: &str) -> Vec<AudioAppStream> {
    let mut streams = Vec::new();
    let mut in_audio = false;
    let mut in_streams = false;

    for line in output.lines() {
        let trimmed = line.trim();
        if trimmed == "Audio" {
            in_audio = true;
            in_streams = false;
            continue;
        }
        if matches!(trimmed, "Video" | "Settings") {
            in_audio = false;
            in_streams = false;
            continue;
        }
        if !in_audio {
            continue;
        }

        let cleaned = trimmed
            .trim_start_matches(|c: char| {
                matches!(c, '│' | '├' | '└' | '─' | '*' | ' ' | '\t')
            })
            .trim();

        if cleaned == "Streams:" {
            in_streams = true;
            continue;
        }
        if cleaned.ends_with(':') {
            in_streams = false;
            continue;
        }
        if !in_streams || cleaned.is_empty() || cleaned.contains('>') {
            continue;
        }

        if let Some((id_part, rest)) = cleaned.split_once('.') {
            if let Ok(stream_id) = id_part.trim().parse::<u32>() {
                let mut name = rest.trim().to_string();
                let mut volume = 1.0f32;
                let mut muted = false;

                if let Some(bracket_idx) = name.find('[') {
                    let meta = name[bracket_idx..].trim().to_string();
                    name = name[..bracket_idx].trim().to_string();
                    muted = meta.to_ascii_uppercase().contains("MUTED");
                    if let Some(vol_idx) = meta.find("vol:") {
                        let after = meta[vol_idx + 4..].trim();
                        if let Some(num_tok) = after.split_whitespace().next() {
                            let num_clean = num_tok.trim_end_matches(']');
                            if let Ok(v) = num_clean.parse::<f32>() {
                                volume = v.clamp(MIN_VOLUME, MAX_VOLUME);
                            }
                        }
                    }
                }

                if !name.is_empty() {
                    streams.push(AudioAppStream {
                        stream_id,
                        app_name: name,
                        media_name: String::new(),
                        volume,
                        muted,
                    });
                }
            }
        }
    }

    streams
}

struct MixerState {
    enabled: bool,
    lifecycle: ModuleState,
    cached_streams: Vec<AudioAppStream>,
    ducked: bool,
    duck_factor: f32,
    auto_duck_on_call: bool,
    pre_duck_volumes: HashMap<u32, f32>,
    pactl_available: bool,
    wpctl_available: bool,
}

struct MixerRuntime {
    shutdown_tx: Option<watch::Sender<bool>>,
    event_task: Option<JoinHandle<()>>,
}

/// Module M09: Per-App PipeWire Audio Mixer (`PipeWireMixerModule`).
pub struct PipeWireMixerModule {
    state: Arc<RwLock<MixerState>>,
    runtime: Arc<Mutex<MixerRuntime>>,
}

impl Default for PipeWireMixerModule {
    fn default() -> Self {
        Self::new()
    }
}

impl PipeWireMixerModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(MixerState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                cached_streams: Vec::new(),
                ducked: false,
                duck_factor: 0.25,
                auto_duck_on_call: true,
                pre_duck_volumes: HashMap::new(),
                pactl_available: command_in_path("pactl"),
                wpctl_available: command_in_path("wpctl"),
            })),
            runtime: Arc::new(Mutex::new(MixerRuntime {
                shutdown_tx: None,
                event_task: None,
            })),
        }
    }

    /// Query live PipeWire application streams using `pactl`, falling back to `wpctl`.
    pub async fn query_streams(&self) -> ProtoResult<Vec<AudioAppStream>> {
        let mut streams = Vec::new();
        let mut queried = false;

        if command_in_path("pactl") {
            match run_cmd_output_timeout("pactl", ["list", "sink-inputs"], 2000).await {
                Some(out) if out.status.success() => {
                    let stdout = String::from_utf8_lossy(&out.stdout);
                    streams = parse_pactl_sink_inputs(&stdout);
                    queried = true;
                }
                Some(out) => {
                    debug!(
                        stderr = %String::from_utf8_lossy(&out.stderr).trim(),
                        "M09 pactl list sink-inputs returned non-zero"
                    );
                }
                None => {
                    debug!("M09 pactl list sink-inputs timed out or unavailable");
                }
            }
        }

        if !queried && command_in_path("wpctl") {
            if let Some(out) = run_cmd_output_timeout("wpctl", ["status"], 2000).await {
                if out.status.success() {
                    let stdout = String::from_utf8_lossy(&out.stdout);
                    streams = parse_wpctl_streams(&stdout);
                }
            }
        }

        self.state.write().await.cached_streams = streams.clone();
        Ok(streams)
    }

    /// Apply per-app volume (`0.0..=1.5`) and mute state via `pactl` or `wpctl`.
    pub async fn set_stream(
        &self,
        stream_id: u32,
        volume: f32,
        muted: bool,
    ) -> ProtoResult<AudioAppStream> {
        let clamped = volume.clamp(MIN_VOLUME, MAX_VOLUME);
        let pct = (clamped * 100.0).round() as u32;
        let mute_flag = if muted { "1" } else { "0" };

        let mut applied = false;
        if command_in_path("pactl") {
            let sid = stream_id.to_string();
            let pct_arg = format!("{pct}%");
            let vol_ok =
                run_cmd_status_timeout("pactl", ["set-sink-input-volume", &sid, &pct_arg], 2000)
                    .await;
            let mute_ok =
                run_cmd_status_timeout("pactl", ["set-sink-input-mute", &sid, mute_flag], 2000)
                    .await;
            applied = vol_ok && mute_ok;
        }

        if !applied && command_in_path("wpctl") {
            let sid = stream_id.to_string();
            let vol_arg = format!("{clamped:.2}");
            let _ = run_cmd_status_timeout("wpctl", ["set-volume", &sid, &vol_arg], 2000).await;
            let _ = run_cmd_status_timeout("wpctl", ["set-mute", &sid, mute_flag], 2000).await;
        }

        let mut st = self.state.write().await;
        if let Some(existing) = st
            .cached_streams
            .iter_mut()
            .find(|s| s.stream_id == stream_id)
        {
            existing.volume = clamped;
            existing.muted = muted;
            return Ok(existing.clone());
        }

        let updated = AudioAppStream {
            stream_id,
            app_name: format!("Stream #{stream_id}"),
            media_name: String::new(),
            volume: clamped,
            muted,
        };
        st.cached_streams.push(updated.clone());
        Ok(updated)
    }

    /// Lower all active desktop streams by `factor` (e.g. `0.25`) and preserve original levels.
    pub async fn apply_ducking(
        &self,
        factor: f32,
        ctx: Option<&ModuleContext>,
    ) -> ProtoResult<Vec<AudioAppStream>> {
        let safe_factor = factor.clamp(0.05, 1.0);
        let streams = self.query_streams().await?;

        {
            let mut st = self.state.write().await;
            if !st.ducked {
                st.pre_duck_volumes.clear();
                for s in &streams {
                    st.pre_duck_volumes.insert(s.stream_id, s.volume);
                }
            }
            st.ducked = true;
            st.duck_factor = safe_factor;
        }

        let originals = self.state.read().await.pre_duck_volumes.clone();
        let mut updated = Vec::with_capacity(streams.len());
        for s in streams {
            let base = originals.get(&s.stream_id).copied().unwrap_or(s.volume);
            let ducked_vol = (base * safe_factor).clamp(MIN_VOLUME, MAX_VOLUME);
            updated.push(self.set_stream(s.stream_id, ducked_vol, s.muted).await?);
        }

        if let Some(ctx) = ctx {
            let _ = ctx.outbound_tx.send(Envelope::new(
                ModuleId::M09PipeWireMixer,
                ctx.local_device.device_id.clone(),
                Payload::MixerSnapshot {
                    streams: updated.clone(),
                },
            ));
            let _ = ctx
                .event_tx
                .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        }

        info!(factor = safe_factor, count = updated.len(), "M09 audio ducking applied");
        Ok(updated)
    }

    /// Restore pre-ducking volumes for all previously ducked PipeWire streams.
    pub async fn restore_ducking(
        &self,
        ctx: Option<&ModuleContext>,
    ) -> ProtoResult<Vec<AudioAppStream>> {
        let originals = {
            let mut st = self.state.write().await;
            st.ducked = false;
            std::mem::take(&mut st.pre_duck_volumes)
        };

        let current_streams = self.query_streams().await?;
        let mut restored = Vec::with_capacity(current_streams.len());

        for s in current_streams {
            if let Some(&orig_vol) = originals.get(&s.stream_id) {
                restored.push(self.set_stream(s.stream_id, orig_vol, s.muted).await?);
            } else {
                restored.push(s);
            }
        }

        if let Some(ctx) = ctx {
            let _ = ctx.outbound_tx.send(Envelope::new(
                ModuleId::M09PipeWireMixer,
                ctx.local_device.device_id.clone(),
                Payload::MixerSnapshot {
                    streams: restored.clone(),
                },
            ));
            let _ = ctx
                .event_tx
                .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        }

        info!(count = restored.len(), "M09 audio ducking restored");
        Ok(restored)
    }

    /// Pure helper computing ducked stream volumes (used for verification and tests).
    pub fn compute_ducked_volumes(streams: &[AudioAppStream], factor: f32) -> Vec<(u32, f32)> {
        let f = factor.clamp(0.05, 1.0);
        streams
            .iter()
            .map(|s| (s.stream_id, (s.volume * f).clamp(MIN_VOLUME, MAX_VOLUME)))
            .collect()
    }
}

#[async_trait]
impl RoasdModule for PipeWireMixerModule {
    fn id(&self) -> ModuleId {
        ModuleId::M09PipeWireMixer
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        let pactl_available = command_in_path("pactl");
        let wpctl_available = command_in_path("wpctl");

        {
            let mut st = self.state.write().await;
            st.pactl_available = pactl_available;
            st.wpctl_available = wpctl_available;
            st.lifecycle = if pactl_available || wpctl_available {
                ModuleState::Active
            } else {
                ModuleState::Degraded
            };
        }

        let _ = self.query_streams().await;

        // Subscribe to CallStateChanged events for automatic call audio ducking
        let mut event_rx = ctx.event_tx.subscribe();
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state_ref = Arc::clone(&self.state);
        let ctx_clone = ctx.clone();

        let event_task = tokio::spawn(async move {
            let mut poll_ticker = tokio::time::interval(Duration::from_secs(3));
            poll_ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = poll_ticker.tick() => {
                        let fresh = query_live_streams().await;
                        let (changed, snapshot_status) = {
                            let mut st = state_ref.write().await;
                            let diff = !streams_equal(&st.cached_streams, &fresh);
                            if diff {
                                st.cached_streams = fresh.clone();
                            }
                            (diff, build_mixer_status(&st))
                        };
                        if changed {
                            let _ = ctx_clone.outbound_tx.send(Envelope::new(
                                ModuleId::M09PipeWireMixer,
                                ctx_clone.local_device.device_id.clone(),
                                Payload::MixerSnapshot { streams: fresh },
                            ));
                            let _ = ctx_clone
                                .event_tx
                                .send(DaemonEvent::ModuleStatusUpdated(snapshot_status));
                        }
                    }
                    evt = event_rx.recv() => {
                        if let Ok(DaemonEvent::CallStateChanged { in_call, .. }) = evt {
                            let (auto_duck, factor, currently_ducked) = {
                                let st = state_ref.read().await;
                                (st.auto_duck_on_call, st.duck_factor, st.ducked)
                            };
                            if !auto_duck {
                                continue;
                            }
                            if in_call && !currently_ducked {
                                let streams = {
                                    let st = state_ref.read().await;
                                    st.cached_streams.clone()
                                };
                                let mut orig = HashMap::new();
                                for s in &streams {
                                    orig.insert(s.stream_id, s.volume);
                                    let ducked_vol = (s.volume * factor).clamp(MIN_VOLUME, MAX_VOLUME);
                                    let pct = (ducked_vol * 100.0).round() as u32;
                                    if command_in_path("pactl") {
                                        let sid = s.stream_id.to_string();
                                        let pct_arg = format!("{pct}%");
                                        let _ = run_cmd_status_timeout(
                                            "pactl",
                                            ["set-sink-input-volume", &sid, &pct_arg],
                                            2000,
                                        )
                                        .await;
                                    }
                                }
                                let mut st = state_ref.write().await;
                                st.pre_duck_volumes = orig;
                                st.ducked = true;
                                info!(factor, "M09 auto-ducked audio streams for incoming call");
                            } else if !in_call && currently_ducked {
                                let orig = {
                                    let mut st = state_ref.write().await;
                                    st.ducked = false;
                                    std::mem::take(&mut st.pre_duck_volumes)
                                };
                                for (stream_id, vol) in orig {
                                    let pct = (vol.clamp(MIN_VOLUME, MAX_VOLUME) * 100.0).round() as u32;
                                    if command_in_path("pactl") {
                                        let sid = stream_id.to_string();
                                        let pct_arg = format!("{pct}%");
                                        let _ = run_cmd_status_timeout(
                                            "pactl",
                                            ["set-sink-input-volume", &sid, &pct_arg],
                                            2000,
                                        )
                                        .await;
                                    }
                                }
                                let _ = ctx_clone.event_tx.send(DaemonEvent::SystemAlert {
                                    severity: "info".to_string(),
                                    title: "PipeWire Mixer".to_string(),
                                    message: "Restored application audio volumes after call".to_string(),
                                });
                                info!("M09 restored audio streams after call ended");
                            }
                        }
                    }
                }
            }
        });

        {
            let mut rt = self.runtime.lock().await;
            if let Some(old_tx) = rt.shutdown_tx.take() {
                let _ = old_tx.send(true);
            }
            if let Some(old_task) = rt.event_task.take() {
                old_task.abort();
            }
            rt.shutdown_tx = Some(shutdown_tx);
            rt.event_task = Some(event_task);
        }

        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        info!("M09 PipeWireMixerModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut rt = self.runtime.lock().await;
        if let Some(tx) = rt.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        if let Some(h) = rt.event_task.take() {
            h.abort();
        }
        let mut st = self.state.write().await;
        st.lifecycle = ModuleState::Inactive;
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::MixerSetStream {
                stream_id,
                volume,
                muted,
            } => {
                let _ = self.set_stream(*stream_id, *volume, *muted).await?;
                let streams = self.query_streams().await?;
                Ok(Some(Envelope::new(
                    ModuleId::M09PipeWireMixer,
                    ctx.local_device.device_id.clone(),
                    Payload::MixerSnapshot { streams },
                )))
            }
            Payload::MixerSnapshot { .. } => {
                let streams = self.query_streams().await?;
                Ok(Some(Envelope::new(
                    ModuleId::M09PipeWireMixer,
                    ctx.local_device.device_id.clone(),
                    Payload::MixerSnapshot { streams },
                )))
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let summary = match st.lifecycle {
            ModuleState::Active => {
                if st.ducked {
                    format!("{} uygulama sesi (kısıldı)", st.cached_streams.len())
                } else {
                    format!("{} aktif uygulama sesi", st.cached_streams.len())
                }
            }
            ModuleState::Degraded => "Ses denetimi kullanılamıyor".to_string(),
            ModuleState::Ready => "Hazır".to_string(),
            ModuleState::Inactive => "Kapalı".to_string(),
            ModuleState::Error => "Ses karıştırıcı hatası".to_string(),
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: st.lifecycle,
            enabled: st.enabled,
            summary,
            metrics: serde_json::json!({
                "stream_count": st.cached_streams.len(),
                "streams": st.cached_streams,
                "ducked": st.ducked,
                "duck_factor": st.duck_factor,
                "auto_duck_on_call": st.auto_duck_on_call,
                "pactl_available": st.pactl_available,
                "wpctl_available": st.wpctl_available,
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
            "snapshot" | "list_streams" => {
                let streams = self.query_streams().await?;
                let _ = ctx.outbound_tx.send(Envelope::new(
                    ModuleId::M09PipeWireMixer,
                    ctx.local_device.device_id.clone(),
                    Payload::MixerSnapshot {
                        streams: streams.clone(),
                    },
                ));
                Ok(serde_json::json!({ "streams": streams }))
            }
            "set_stream" => {
                let stream_id = params
                    .get("stream_id")
                    .and_then(|v| v.as_u64())
                    .ok_or_else(|| ProtoError::Module("set_stream requires `stream_id`".to_string()))?
                    as u32;
                let volume = params
                    .get("volume")
                    .and_then(|v| v.as_f64())
                    .unwrap_or(1.0) as f32;
                let muted = params
                    .get("muted")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                let updated = self.set_stream(stream_id, volume, muted).await?;
                let streams = self.query_streams().await?;
                let _ = ctx.outbound_tx.send(Envelope::new(
                    ModuleId::M09PipeWireMixer,
                    ctx.local_device.device_id.clone(),
                    Payload::MixerSnapshot { streams },
                ));
                Ok(serde_json::to_value(updated)?)
            }
            "duck" => {
                let factor = params
                    .get("factor")
                    .or_else(|| params.get("volume"))
                    .and_then(|v| v.as_f64())
                    .map(|f| f as f32)
                    .unwrap_or(0.25);
                let streams = self.apply_ducking(factor, Some(ctx)).await?;
                Ok(serde_json::json!({ "ok": true, "ducked": true, "factor": factor, "streams": streams }))
            }
            "unduck" | "restore_ducking" => {
                let streams = self.restore_ducking(Some(ctx)).await.unwrap_or_default();
                Ok(serde_json::json!({ "ok": true, "ducked": false, "streams": streams }))
            }
            "set_auto_duck" => {
                let enabled = params
                    .get("enabled")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(true);
                let factor = params
                    .get("factor")
                    .and_then(|v| v.as_f64())
                    .map(|f| (f as f32).clamp(0.05, 1.0));
                {
                    let mut st = self.state.write().await;
                    st.auto_duck_on_call = enabled;
                    if let Some(f) = factor {
                        st.duck_factor = f;
                    }
                }
                Ok(serde_json::json!({
                    "ok": true,
                    "auto_duck_on_call": enabled,
                }))
            }
            "status" => Ok(serde_json::to_value(self.status().await)?),
            other => Err(ProtoError::Module(format!(
                "unknown M09 PipeWire mixer UI action: {other}"
            ))),
        }
    }
}

/// Query live PipeWire application streams via `pactl` (with `wpctl` fallback).
async fn query_live_streams() -> Vec<AudioAppStream> {
    if command_in_path("pactl") {
        match run_cmd_output_timeout("pactl", ["list", "sink-inputs"], 2000).await {
            Some(out) if out.status.success() => {
                let stdout = String::from_utf8_lossy(&out.stdout);
                return parse_pactl_sink_inputs(&stdout);
            }
            Some(out) => {
                debug!(
                    stderr = %String::from_utf8_lossy(&out.stderr).trim(),
                    "M09 pactl list sink-inputs returned non-zero"
                );
            }
            None => {
                debug!("M09 pactl list sink-inputs timed out or unavailable");
            }
        }
    }

    if command_in_path("wpctl") {
        if let Some(out) = run_cmd_output_timeout("wpctl", ["status"], 2000).await {
            if out.status.success() {
                let stdout = String::from_utf8_lossy(&out.stdout);
                return parse_wpctl_streams(&stdout);
            }
        }
    }

    Vec::new()
}

fn streams_equal(a: &[AudioAppStream], b: &[AudioAppStream]) -> bool {
    a.len() == b.len()
        && a.iter().zip(b.iter()).all(|(x, y)| {
            x.stream_id == y.stream_id
                && x.app_name == y.app_name
                && x.media_name == y.media_name
                && (x.volume - y.volume).abs() < 0.005
                && x.muted == y.muted
        })
}

fn build_mixer_status(st: &MixerState) -> ModuleStatus {
    let summary = match st.lifecycle {
        ModuleState::Active => {
            if st.ducked {
                format!("{} uygulama sesi (kısıldı)", st.cached_streams.len())
            } else {
                format!("{} aktif uygulama sesi", st.cached_streams.len())
            }
        }
        ModuleState::Degraded => "Ses denetimi kullanılamıyor".to_string(),
        ModuleState::Ready => "Hazır".to_string(),
        ModuleState::Inactive => "Kapalı".to_string(),
        ModuleState::Error => "Ses karıştırıcı hatası".to_string(),
    };

    ModuleStatus {
        id: ModuleId::M09PipeWireMixer,
        number: ModuleId::M09PipeWireMixer.number(),
        title: ModuleId::M09PipeWireMixer.title().to_string(),
        state: st.lifecycle,
        enabled: st.enabled,
        summary,
        metrics: serde_json::json!({
            "stream_count": st.cached_streams.len(),
            "streams": st.cached_streams,
            "ducked": st.ducked,
            "duck_factor": st.duck_factor,
            "auto_duck_on_call": st.auto_duck_on_call,
            "pactl_available": st.pactl_available,
            "wpctl_available": st.wpctl_available,
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_fedora_pactl_sink_inputs_with_boost_and_mute() {
        let sample = r#"
Sink Input #57
	Driver: PipeWire
	Client: 52
	Sink: 48
	Corked: no
	Mute: no
	Volume: front-left: 45875 /  70% / -9.29 dB,   front-right: 45875 /  70% / -9.29 dB
	        balance 0.00
	Properties:
		application.name = "Firefox"
		media.name = "Lo-Fi Beats - YouTube"
		application.process.binary = "firefox"

Sink Input #88
	Driver: PipeWire
	Mute: yes
	Volume: front-left: 117965 / 180% / +15.32 dB
	Properties:
		application.process.binary = "spotify"
		media.name = "Spotify"
"#;

        let streams = parse_pactl_sink_inputs(sample);
        assert_eq!(streams.len(), 2);

        assert_eq!(streams[0].stream_id, 57);
        assert_eq!(streams[0].app_name, "Firefox");
        assert_eq!(streams[0].media_name, "Lo-Fi Beats - YouTube");
        assert!((streams[0].volume - 0.70).abs() < 0.001);
        assert!(!streams[0].muted);

        assert_eq!(streams[1].stream_id, 88);
        assert_eq!(streams[1].app_name, "spotify");
        assert_eq!(streams[1].media_name, "Spotify");
        // 180% must be clamped to MAX_VOLUME (1.5)
        assert!((streams[1].volume - 1.5).abs() < 0.001);
        assert!(streams[1].muted);
    }

    #[test]
    fn parses_wpctl_status_streams_fallback() {
        let sample = r#"
PipeWire 'pipewire-0' [1.0.7, halit@fedora]
Audio
 ├─ Sinks:
 │  *   48. Built-in Audio Analog Stereo [vol: 0.80]
 ├─ Streams:
 │      61. Firefox [vol: 0.75]
 │           63. output_FL       > Built-in Audio:playback_FL [active]
 │      74. Discord [vol: 0.50 MUTED]
Video
 ├─ Devices:
"#;

        let streams = parse_wpctl_streams(sample);
        assert_eq!(streams.len(), 2);
        assert_eq!(streams[0].stream_id, 61);
        assert_eq!(streams[0].app_name, "Firefox");
        assert!((streams[0].volume - 0.75).abs() < 0.001);
        assert!(!streams[0].muted);

        assert_eq!(streams[1].stream_id, 74);
        assert_eq!(streams[1].app_name, "Discord");
        assert!((streams[1].volume - 0.50).abs() < 0.001);
        assert!(streams[1].muted);
    }

    #[test]
    fn ducking_helper_scales_and_clamps() {
        let streams = vec![
            AudioAppStream {
                stream_id: 1,
                app_name: "Firefox".to_string(),
                media_name: "Video".to_string(),
                volume: 0.80,
                muted: false,
            },
            AudioAppStream {
                stream_id: 2,
                app_name: "Spotify".to_string(),
                media_name: "Song".to_string(),
                volume: 1.0,
                muted: false,
            },
        ];
        let ducked = PipeWireMixerModule::compute_ducked_volumes(&streams, 0.25);
        assert_eq!(ducked.len(), 2);
        assert!((ducked[0].1 - 0.20).abs() < 0.001);
        assert!((ducked[1].1 - 0.25).abs() < 0.001);
    }
}
