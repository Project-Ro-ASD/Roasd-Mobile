//! Module 14: BLE Proximity Lock & Biometric Ed25519 Unlock.
//!
//! - Tracks exponentially smoothed BLE RSSI from the paired Samsung Galaxy S24 FE using
//!   a hysteresis zone state machine (`immediate`, `near`, `far`, `lost`).
//! - Automatically runs `loginctl lock-session` on sustained departure or beacon timeout.
//! - Verifies Ed25519-signed biometric unlock approvals (`Payload::BiometricUnlockApproval`)
//!   against single-use nonces before running `loginctl unlock-session`.

use std::collections::HashMap;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Duration as ChronoDuration, Utc};
use roasd_proto::{
    DaemonEvent, DeviceIdentity, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus,
    Payload, ProtoError, ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::sync::{watch, Mutex, RwLock};
use tokio::task::JoinHandle;
use tokio::time::{interval, Duration};
use tracing::{debug, info, warn};
use uuid::Uuid;

const CHALLENGE_TTL_SECS: i64 = 60;
const BEACON_TIMEOUT_SECS: i64 = 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DistanceZone {
    Immediate,
    Near,
    Far,
    Lost,
}

impl DistanceZone {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Immediate => "immediate",
            Self::Near => "near",
            Self::Far => "far",
            Self::Lost => "lost",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProximityThresholds {
    pub alpha: f32,
    pub immediate_dbm: f32,
    pub near_dbm: f32,
    pub far_dbm: f32,
    pub hysteresis_db: f32,
    pub departure_confirmations: u8,
    pub lock_on_far: bool,
}

impl Default for ProximityThresholds {
    fn default() -> Self {
        Self {
            alpha: 0.35,
            immediate_dbm: -55.0,
            near_dbm: -72.0,
            far_dbm: -85.0,
            hysteresis_db: 3.0,
            departure_confirmations: 2,
            lock_on_far: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProximityUpdate {
    pub raw_rssi: i16,
    pub smoothed_rssi: f32,
    pub previous_zone: DistanceZone,
    pub zone: DistanceZone,
    pub should_lock: bool,
    pub should_prompt_unlock: bool,
}

/// Pure EMA + hysteresis BLE RSSI state machine.
#[derive(Debug, Clone)]
pub struct RssiHysteresisTracker {
    pub thresholds: ProximityThresholds,
    pub smoothed_rssi: Option<f32>,
    pub zone: DistanceZone,
    pub consecutive_away_samples: u8,
}

impl RssiHysteresisTracker {
    pub fn new(thresholds: ProximityThresholds) -> Self {
        Self {
            thresholds,
            smoothed_rssi: None,
            zone: DistanceZone::Lost,
            consecutive_away_samples: 0,
        }
    }

    pub fn update(&mut self, rssi_dbm: i16, session_locked: bool) -> ProximityUpdate {
        let sample = rssi_dbm as f32;
        let smoothed = match self.smoothed_rssi {
            Some(prev) => {
                let a = self.thresholds.alpha.clamp(0.05, 1.0);
                a * sample + (1.0 - a) * prev
            }
            None => sample,
        };
        self.smoothed_rssi = Some(smoothed);

        let previous_zone = self.zone;
        let next_zone = self.classify_with_hysteresis(smoothed, previous_zone);
        self.zone = next_zone;

        let is_away = match next_zone {
            DistanceZone::Lost => true,
            DistanceZone::Far => self.thresholds.lock_on_far,
            DistanceZone::Near | DistanceZone::Immediate => false,
        };

        if is_away {
            self.consecutive_away_samples = self.consecutive_away_samples.saturating_add(1);
        } else {
            self.consecutive_away_samples = 0;
        }

        let should_lock = !session_locked
            && is_away
            && self.consecutive_away_samples >= self.thresholds.departure_confirmations.max(1);

        let should_prompt_unlock = session_locked
            && matches!(next_zone, DistanceZone::Immediate | DistanceZone::Near)
            && !matches!(previous_zone, DistanceZone::Immediate | DistanceZone::Near);

        ProximityUpdate {
            raw_rssi: rssi_dbm,
            smoothed_rssi: smoothed,
            previous_zone,
            zone: next_zone,
            should_lock,
            should_prompt_unlock,
        }
    }

    fn classify_with_hysteresis(&self, rssi: f32, current: DistanceZone) -> DistanceZone {
        let t = &self.thresholds;
        let h = t.hysteresis_db.abs();

        match current {
            DistanceZone::Immediate => {
                if rssi < t.far_dbm - h {
                    DistanceZone::Lost
                } else if rssi < t.near_dbm - h {
                    DistanceZone::Far
                } else if rssi < t.immediate_dbm - h {
                    DistanceZone::Near
                } else {
                    DistanceZone::Immediate
                }
            }
            DistanceZone::Near => {
                if rssi >= t.immediate_dbm + h {
                    DistanceZone::Immediate
                } else if rssi < t.far_dbm - h {
                    DistanceZone::Lost
                } else if rssi < t.near_dbm - h {
                    DistanceZone::Far
                } else {
                    DistanceZone::Near
                }
            }
            DistanceZone::Far => {
                if rssi >= t.immediate_dbm + h {
                    DistanceZone::Immediate
                } else if rssi >= t.near_dbm + h {
                    DistanceZone::Near
                } else if rssi < t.far_dbm - h {
                    DistanceZone::Lost
                } else {
                    DistanceZone::Far
                }
            }
            DistanceZone::Lost => {
                if rssi >= t.immediate_dbm + h {
                    DistanceZone::Immediate
                } else if rssi >= t.near_dbm + h {
                    DistanceZone::Near
                } else if rssi >= t.far_dbm + h {
                    DistanceZone::Far
                } else {
                    DistanceZone::Lost
                }
            }
        }
    }
}

#[derive(Debug, Clone)]
struct UnlockChallenge {
    nonce: String,
    expires_at: DateTime<Utc>,
}

#[derive(Debug)]
struct BleLockState {
    enabled: bool,
    running: bool,
    auto_lock_enabled: bool,
    biometric_required: bool,
    session_locked: bool,
    tracker: RssiHysteresisTracker,
    last_raw_rssi: Option<i16>,
    last_seen: Option<DateTime<Utc>>,
    samples_received: u64,
    peer_public_keys: HashMap<String, String>,
    pending_challenge: Option<UnlockChallenge>,
    lock_count: u64,
    unlock_count: u64,
    rejected_unlock_count: u64,
}

impl Default for BleLockState {
    fn default() -> Self {
        Self {
            enabled: true,
            running: false,
            // Opt-in only: the desktop is NEVER auto-locked until the user turns on Yakınlık Kilidi.
            auto_lock_enabled: false,
            biometric_required: true,
            session_locked: false,
            tracker: RssiHysteresisTracker::new(ProximityThresholds::default()),
            last_raw_rssi: None,
            last_seen: None,
            samples_received: 0,
            peer_public_keys: HashMap::new(),
            pending_challenge: None,
            lock_count: 0,
            unlock_count: 0,
            rejected_unlock_count: 0,
        }
    }
}

struct WatchdogHandle {
    shutdown_tx: watch::Sender<bool>,
    task: JoinHandle<()>,
}

pub struct BleProximityLockModule {
    state: Arc<RwLock<BleLockState>>,
    watchdog: Mutex<Option<WatchdogHandle>>,
}

impl BleProximityLockModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(BleLockState::default())),
            watchdog: Mutex::new(None),
        }
    }

    async fn issue_unlock_challenge(&self, ctx: &ModuleContext) -> String {
        let nonce = Uuid::new_v4().simple().to_string();
        let expires_at = Utc::now() + ChronoDuration::seconds(CHALLENGE_TTL_SECS);
        {
            let mut st = self.state.write().await;
            st.pending_challenge = Some(UnlockChallenge {
                nonce: nonce.clone(),
                expires_at,
            });
        }
        let env = Envelope::new(
            self.id(),
            ctx.local_device.device_id.clone(),
            Payload::BiometricUnlockApproval {
                challenge_nonce: nonce.clone(),
                approved: false,
                signature_b64: String::new(),
            },
        );
        let _ = ctx.outbound_tx.send(env);
        info!("Issued Ed25519 biometric unlock challenge to S24 FE");
        nonce
    }
}

impl Default for BleProximityLockModule {
    fn default() -> Self {
        Self::new()
    }
}

/// Verifies an Ed25519 biometric unlock signature against the issued challenge nonce.
pub fn verify_biometric_signature(
    public_key_b64: &str,
    challenge_nonce: &str,
    signature_b64: &str,
) -> bool {
    let domain_msg = format!("roasd-unlock:{challenge_nonce}");
    if DeviceIdentity::verify_b64(public_key_b64, domain_msg.as_bytes(), signature_b64)
        .unwrap_or(false)
    {
        return true;
    }
    // Also accept raw nonce signatures from clients that sign challenge_nonce directly.
    DeviceIdentity::verify_b64(public_key_b64, challenge_nonce.as_bytes(), signature_b64)
        .unwrap_or(false)
}

async fn run_loginctl(action: &str) -> bool {
    let session_id = std::env::var("XDG_SESSION_ID")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    let ok = if let Some(ref sid) = session_id {
        crate::run_status_timeout("loginctl", [action, sid.as_str()], 4000).await
            || crate::run_status_timeout("loginctl", [action], 4000).await
    } else {
        crate::run_status_timeout("loginctl", [action], 4000).await
    };

    if ok {
        info!(action = action, session_id = ?session_id, "Executed loginctl session action");
        true
    } else {
        debug!(action = action, "loginctl unavailable, failed, or timed out");
        false
    }
}

#[async_trait]
impl RoasdModule for BleProximityLockModule {
    fn id(&self) -> ModuleId {
        ModuleId::M14BleProximityLock
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        self.state.write().await.running = true;

        let mut guard = self.watchdog.lock().await;
        if let Some(prev) = guard.take() {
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
                        let timed_out = {
                            let mut st = state.write().await;
                            if !st.running
                                || !st.enabled
                                || !st.auto_lock_enabled
                                || st.session_locked
                                || st.samples_received == 0
                            {
                                false
                            } else if let Some(last) = st.last_seen {
                                let elapsed = (Utc::now() - last).num_seconds();
                                if elapsed > BEACON_TIMEOUT_SECS && st.tracker.zone != DistanceZone::Lost {
                                    st.tracker.zone = DistanceZone::Lost;
                                    st.session_locked = true;
                                    st.lock_count += 1;
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        };

                        if timed_out {
                            run_loginctl("lock-session").await;
                            let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                                severity: "info".into(),
                                title: "Yakınlık kilidi".into(),
                                message: "Telefon sinyali kayboldu; oturum kilitlendi.".into(),
                            });
                        }
                    }
                }
            }
        });

        *guard = Some(WatchdogHandle { shutdown_tx, task });
        info!("M14 BleProximityLockModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        if let Some(handle) = self.watchdog.lock().await.take() {
            let _ = handle.shutdown_tx.send(true);
            handle.task.abort();
        }
        self.state.write().await.running = false;
        info!("M14 BleProximityLockModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::Hello(device) => {
                self.state
                    .write()
                    .await
                    .peer_public_keys
                    .insert(device.device_id.clone(), device.public_key_b64.clone());
                Ok(None)
            }
            Payload::ProximityTelemetry { rssi_dbm, .. } => {
                let (update, auto_lock_active) = {
                    let mut st = self.state.write().await;
                    st.last_raw_rssi = Some(*rssi_dbm);
                    st.last_seen = Some(Utc::now());
                    st.samples_received += 1;
                    let locked = st.session_locked;
                    let update = st.tracker.update(*rssi_dbm, locked);
                    let armed = st.enabled && st.auto_lock_enabled;
                    if armed && update.should_lock {
                        st.session_locked = true;
                        st.lock_count += 1;
                    }
                    (update, armed)
                };

                if auto_lock_active && update.should_lock {
                    info!(
                        smoothed_rssi = update.smoothed_rssi,
                        zone = update.zone.as_str(),
                        "S24 FE departed proximity range; locking Fedora session"
                    );
                    run_loginctl("lock-session").await;
                    let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                        severity: "info".into(),
                        title: "Yakınlık kilidi".into(),
                        message: format!(
                            "Telefon uzaklaştı ({:.0} dBm); oturum kilitlendi.",
                            update.smoothed_rssi
                        ),
                    });
                } else if auto_lock_active && update.should_prompt_unlock {
                    let _ = self.issue_unlock_challenge(ctx).await;
                }

                Ok(None)
            }
            Payload::BiometricUnlockApproval {
                challenge_nonce,
                approved,
                signature_b64,
            } => {
                // Wire-level challenge request from Android manual unlock when no nonce is pending.
                if challenge_nonce.trim().is_empty() && !*approved {
                    let _ = self.issue_unlock_challenge(ctx).await;
                    return Ok(None);
                }
                if !*approved {
                    warn!("S24 FE biometric unlock was declined by user");
                    self.state.write().await.pending_challenge = None;
                    return Ok(None);
                }

                let verified = {
                    let mut st = self.state.write().await;
                    let valid_challenge = st
                        .pending_challenge
                        .as_ref()
                        .map(|c| c.nonce == *challenge_nonce && Utc::now() <= c.expires_at)
                        .unwrap_or(false);
                    if !valid_challenge {
                        st.rejected_unlock_count += 1;
                        warn!("Rejected biometric unlock: missing, mismatched, or expired challenge nonce");
                        false
                    } else {
                        // Consume challenge to prevent replay attacks.
                        st.pending_challenge = None;
                        let peer_key = st
                            .peer_public_keys
                            .get(&envelope.source_device)
                            .cloned()
                            .or_else(|| st.peer_public_keys.values().next().cloned());

                        match peer_key {
                            Some(pk) => {
                                if verify_biometric_signature(&pk, challenge_nonce, signature_b64) {
                                    st.session_locked = false;
                                    st.unlock_count += 1;
                                    true
                                } else {
                                    st.rejected_unlock_count += 1;
                                    warn!("Rejected biometric unlock: invalid Ed25519 signature");
                                    false
                                }
                            }
                            None => {
                                st.rejected_unlock_count += 1;
                                warn!("Rejected biometric unlock: no trusted peer Ed25519 public key registered");
                                false
                            }
                        }
                    }
                };

                if verified {
                    run_loginctl("unlock-session").await;
                    let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                        severity: "info".into(),
                        title: "Kilit açıldı".into(),
                        message: "Telefon biyometrik onayı doğrulandı; oturum açıldı.".into(),
                    });
                }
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
            summary: if !st.auto_lock_enabled {
                "Otomatik kilit kapalı".to_string()
            } else if st.session_locked {
                "Oturum kilitli".to_string()
            } else {
                match st.tracker.zone {
                    DistanceZone::Immediate | DistanceZone::Near => {
                        "Telefon yakında • otomatik kilit açık".to_string()
                    }
                    DistanceZone::Far => "Telefon uzaklaşıyor • otomatik kilit açık".to_string(),
                    DistanceZone::Lost => "Telefon sinyali bekleniyor • otomatik kilit açık".to_string(),
                }
            },
            metrics: json!({
                "auto_lock_enabled": st.auto_lock_enabled,
                "biometric_required": st.biometric_required,
                "session_locked": st.session_locked,
                "distance_zone": st.tracker.zone.as_str(),
                "raw_rssi_dbm": st.last_raw_rssi,
                "smoothed_rssi_dbm": st.tracker.smoothed_rssi,
                "samples_received": st.samples_received,
                "thresholds": st.tracker.thresholds,
                "trusted_peers": st.peer_public_keys.len(),
                "lock_count": st.lock_count,
                "unlock_count": st.unlock_count,
                "rejected_unlock_count": st.rejected_unlock_count,
                "last_seen": st.last_seen,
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
            "set_auto_lock" => {
                let enabled = params
                    .get("enabled")
                    .and_then(|v| v.as_bool())
                    .ok_or_else(|| ProtoError::Module("missing boolean 'enabled'".into()))?;
                let bio = params
                    .get("biometric_required")
                    .and_then(|v| v.as_bool());
                let mut st = self.state.write().await;
                st.auto_lock_enabled = enabled;
                if let Some(b) = bio {
                    st.biometric_required = b;
                }
                if enabled {
                    // Only refresh grace window if real RSSI samples were already observed;
                    // never fabricate last_seen when samples_received == 0 (prevents blind lock).
                    if st.samples_received > 0 {
                        st.last_seen = Some(Utc::now());
                    }
                    st.tracker.consecutive_away_samples = 0;
                }
                Ok(json!({
                    "auto_lock_enabled": st.auto_lock_enabled,
                    "biometric_required": st.biometric_required,
                }))
            }
            "set_thresholds" => {
                let thresholds: ProximityThresholds = serde_json::from_value(params)?;
                let mut st = self.state.write().await;
                st.tracker.thresholds = thresholds.clone();
                Ok(json!({ "thresholds": thresholds }))
            }
            "register_peer_key" => {
                let device_id = params
                    .get("device_id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'device_id'".into()))?
                    .to_string();
                let public_key_b64 = params
                    .get("public_key_b64")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'public_key_b64'".into()))?
                    .to_string();
                self.state
                    .write()
                    .await
                    .peer_public_keys
                    .insert(device_id.clone(), public_key_b64);
                Ok(json!({ "registered": true, "device_id": device_id }))
            }
            "request_unlock_challenge" => {
                let nonce = self.issue_unlock_challenge(ctx).await;
                Ok(json!({ "challenge_nonce": nonce, "ttl_seconds": CHALLENGE_TTL_SECS }))
            }
            "lock_now" => {
                {
                    let mut st = self.state.write().await;
                    st.session_locked = true;
                    st.lock_count += 1;
                }
                let ok = run_loginctl("lock-session").await;
                Ok(json!({ "locked": true, "loginctl_ok": ok }))
            }
            "simulate_rssi" => {
                let rssi = params
                    .get("rssi_dbm")
                    .and_then(|v| v.as_i64())
                    .ok_or_else(|| ProtoError::Module("missing integer 'rssi_dbm'".into()))?
                    as i16;
                let mut st = self.state.write().await;
                let locked = st.session_locked;
                let update = st.tracker.update(rssi, locked);
                Ok(serde_json::to_value(update)?)
            }
            _ => Err(ProtoError::Module(format!("unknown M14 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rssi_hysteresis_prevents_flicker_and_locks_on_departure() {
        let mut tracker = RssiHysteresisTracker::new(ProximityThresholds {
            alpha: 0.5,
            immediate_dbm: -55.0,
            near_dbm: -72.0,
            far_dbm: -85.0,
            hysteresis_db: 3.0,
            departure_confirmations: 2,
            lock_on_far: false,
        });

        // Initial close reading puts device in Immediate zone
        let u1 = tracker.update(-48, false);
        assert_eq!(u1.zone, DistanceZone::Immediate);
        assert!(!u1.should_lock);

        // Mild drop to -56 is inside hysteresis band (-55 - 3 = -58), stays Immediate
        let u2 = tracker.update(-56, false);
        assert_eq!(u2.zone, DistanceZone::Immediate);

        // Strong drop into Near zone
        tracker.update(-68, false);
        let u3 = tracker.update(-70, false);
        assert_eq!(u3.zone, DistanceZone::Near);

        // Oscillating right at -73 stays Near (threshold -72 - 3 = -75)
        let u4 = tracker.update(-73, false);
        assert_eq!(u4.zone, DistanceZone::Near);

        // User walks away -> Lost zone
        tracker.update(-96, false);
        tracker.update(-98, false);
        let u_lost1 = tracker.update(-100, false);
        assert_eq!(u_lost1.zone, DistanceZone::Lost);
        // Second consecutive Lost sample confirms lock
        let u_lost2 = tracker.update(-100, false);
        assert_eq!(u_lost2.zone, DistanceZone::Lost);
        assert!(u_lost2.should_lock);

        // User returns while session is locked -> prompts biometric unlock
        tracker.update(-55, true);
        let u_back = tracker.update(-50, true);
        assert!(matches!(u_back.zone, DistanceZone::Near | DistanceZone::Immediate));
        assert!(u_back.should_prompt_unlock);
    }

    #[test]
    fn ed25519_biometric_challenge_response_verification() {
        let identity = DeviceIdentity::generate();
        let pub_b64 = identity.public_key_b64();
        let nonce = "a1b2c3d4e5f60708";
        let payload = format!("roasd-unlock:{nonce}");
        let valid_sig = identity.sign_b64(payload.as_bytes());

        assert!(verify_biometric_signature(&pub_b64, nonce, &valid_sig));
        assert!(!verify_biometric_signature(&pub_b64, "wrong-nonce", &valid_sig));
        assert!(!verify_biometric_signature(&pub_b64, nonce, "invalid-b64!!"));
    }
}
