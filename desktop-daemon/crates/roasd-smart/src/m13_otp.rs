//! Module 13: Operator-Free 2FA/OTP Capture & Auto-Wipe.
//!
//! - Receives `Payload::OtpDetected` from the paired S24 FE (or extracts 4–8 digit codes locally
//!   via regex for English & Turkish 2FA messages).
//! - Immediately copies the code into the Fedora Wayland clipboard (`wl-copy`, fallback `xclip`).
//! - Spawns a strict TTL timer (default 60s) that checks whether the clipboard still contains
//!   the exact OTP code and automatically clears it if so.

use std::collections::VecDeque;
use std::process::Stdio;
use std::sync::{Arc, OnceLock};

use async_trait::async_trait;
use chrono::{DateTime, Duration as ChronoDuration, Utc};
use regex::Regex;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::io::AsyncWriteExt;
use tokio::process::Command;
use tokio::sync::RwLock;
use tokio::time::{sleep, Duration};
use tracing::{debug, info, warn};

pub const DEFAULT_OTP_TTL_SECS: u32 = 60;
pub const MIN_OTP_TTL_SECS: u32 = 5;
pub const MAX_OTP_TTL_SECS: u32 = 300;
const HISTORY_CAPACITY: usize = 50;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExtractedOtp {
    pub code: String,
    pub issuer: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActiveOtp {
    pub code: String,
    pub issuer: String,
    pub source_package: String,
    pub ttl_seconds: u32,
    pub captured_at: DateTime<Utc>,
    pub expires_at: DateTime<Utc>,
    pub generation: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RedactedOtpRecord {
    pub masked_code: String,
    pub issuer: String,
    pub source_package: String,
    pub ttl_seconds: u32,
    pub captured_at: DateTime<Utc>,
    pub wiped: bool,
}

#[derive(Debug)]
struct OtpState {
    enabled: bool,
    running: bool,
    default_ttl_secs: u32,
    generation: u64,
    active_otp: Option<ActiveOtp>,
    history: VecDeque<RedactedOtpRecord>,
    captured_count: u64,
    auto_wiped_count: u64,
}

impl Default for OtpState {
    fn default() -> Self {
        Self {
            enabled: true,
            running: false,
            default_ttl_secs: DEFAULT_OTP_TTL_SECS,
            generation: 0,
            active_otp: None,
            history: VecDeque::with_capacity(HISTORY_CAPACITY),
            captured_count: 0,
            auto_wiped_count: 0,
        }
    }
}

pub struct OtpCaptureModule {
    state: Arc<RwLock<OtpState>>,
}

impl OtpCaptureModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(OtpState::default())),
        }
    }

    async fn handle_otp_code(
        &self,
        code: String,
        issuer: String,
        source_package: String,
        requested_ttl: u32,
        ctx: &ModuleContext,
    ) -> ProtoResult<ActiveOtp> {
        let trimmed = code.trim().to_string();
        if trimmed.len() < 4 || trimmed.len() > 8 || !trimmed.chars().all(|c| c.is_ascii_digit()) {
            return Err(ProtoError::Module(format!(
                "invalid OTP code format (expected 4-8 digits): len={}",
                trimmed.len()
            )));
        }

        let now = Utc::now();
        let (ttl, generation, active) = {
            let mut st = self.state.write().await;
            let raw_ttl = if requested_ttl == 0 {
                st.default_ttl_secs
            } else {
                requested_ttl
            };
            let ttl = clamp_ttl(raw_ttl);
            st.generation += 1;
            let gen = st.generation;
            let expires_at = now + ChronoDuration::seconds(ttl as i64);
            let active = ActiveOtp {
                code: trimmed.clone(),
                issuer: issuer.clone(),
                source_package: source_package.clone(),
                ttl_seconds: ttl,
                captured_at: now,
                expires_at,
                generation: gen,
            };
            st.active_otp = Some(active.clone());
            st.captured_count += 1;
            if st.history.len() >= HISTORY_CAPACITY {
                st.history.pop_back();
            }
            st.history.push_front(RedactedOtpRecord {
                masked_code: mask_otp(&trimmed),
                issuer: issuer.clone(),
                source_package,
                ttl_seconds: ttl,
                captured_at: now,
                wiped: false,
            });
            (ttl, gen, active)
        };

        // Immediately copy to Fedora Wayland clipboard.
        if let Err(e) = copy_to_clipboard(&trimmed).await {
            warn!(error = %e, "Failed to copy OTP to Fedora clipboard");
        }

        // Notify desktop without leaking the plaintext OTP code in the banner.
        let _ = Command::new("notify-send")
            .args([
                "--app-name",
                "Roasd-Mobile",
                "--urgency=normal",
                "2FA / OTP Ready in Clipboard",
                &format!(
                    "{} verification code copied (auto-wipes in {}s)",
                    if issuer.is_empty() { "2FA" } else { &issuer },
                    ttl
                ),
            ])
            .status()
            .await;

        let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
            severity: "info".into(),
            title: "2FA OTP Captured".into(),
            message: format!("OTP from {issuer} copied to clipboard (TTL {ttl}s)"),
        });

        // Spawn strict TTL auto-wipe timer.
        let state = Arc::clone(&self.state);
        let expected_code = trimmed;
        tokio::spawn(async move {
            sleep(Duration::from_secs(ttl as u64)).await;
            execute_ttl_wipe(state, generation, &expected_code, true).await;
        });

        info!(issuer = %issuer, ttl_secs = ttl, "OTP copied to clipboard with strict TTL timer");
        Ok(active)
    }
}

impl Default for OtpCaptureModule {
    fn default() -> Self {
        Self::new()
    }
}

/// Clamps an OTP TTL value into the safe operational range `[5, 300]` seconds.
pub fn clamp_ttl(ttl_seconds: u32) -> u32 {
    if ttl_seconds == 0 {
        DEFAULT_OTP_TTL_SECS
    } else {
        ttl_seconds.clamp(MIN_OTP_TTL_SECS, MAX_OTP_TTL_SECS)
    }
}

/// Masks an OTP code so logs and UI history never expose the full secret.
pub fn mask_otp(code: &str) -> String {
    let chars: Vec<char> = code.chars().collect();
    if chars.len() <= 2 {
        return "*".repeat(chars.len());
    }
    let visible = 2;
    let hidden = chars.len() - visible;
    format!(
        "{}{}",
        "*".repeat(hidden),
        chars[hidden..].iter().collect::<String>()
    )
}

/// Pure predicate deciding whether the clipboard must be wiped when the OTP TTL expires.
pub fn should_wipe_clipboard(current_clipboard: Option<&str>, expected_otp: &str) -> bool {
    match current_clipboard {
        Some(content) => content.trim() == expected_otp.trim(),
        None => false,
    }
}

async fn execute_ttl_wipe(
    state: Arc<RwLock<OtpState>>,
    generation: u64,
    expected_code: &str,
    touch_system_clipboard: bool,
) -> bool {
    let still_active = {
        let st = state.read().await;
        st.active_otp
            .as_ref()
            .map(|a| a.generation == generation)
            .unwrap_or(false)
    };

    if !still_active {
        return false;
    }

    let mut clipboard_wiped = false;
    if touch_system_clipboard {
        let current = read_clipboard().await;
        if should_wipe_clipboard(current.as_deref(), expected_code) {
            clear_clipboard().await;
            clipboard_wiped = true;
            info!("OTP TTL expired: clipboard matched OTP and was wiped");
        } else {
            debug!("OTP TTL expired: clipboard already overwritten by user, skipping clear");
        }
    } else {
        clipboard_wiped = true;
    }

    let mut st = state.write().await;
    if st
        .active_otp
        .as_ref()
        .map(|a| a.generation == generation)
        .unwrap_or(false)
    {
        st.active_otp = None;
        st.auto_wiped_count += 1;
        if let Some(record) = st.history.front_mut() {
            record.wiped = true;
        }
    }
    clipboard_wiped
}

/// Extracts a 4–8 digit 2FA/OTP code from English or Turkish notification/SMS text.
pub fn extract_otp_from_text(text: &str) -> Option<ExtractedOtp> {
    static PREFIXED_RE: OnceLock<Regex> = OnceLock::new();
    static KEYWORD_BEFORE_RE: OnceLock<Regex> = OnceLock::new();
    static KEYWORD_AFTER_RE: OnceLock<Regex> = OnceLock::new();
    static CURRENCY_FOLLOW_RE: OnceLock<Regex> = OnceLock::new();

    let prefixed = PREFIXED_RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:G|C|V|S)-(\d{4,8})\b").expect("valid prefixed OTP regex")
    });
    let kw_before = KEYWORD_BEFORE_RE.get_or_init(|| {
        Regex::new(
            r"(?i)(?:doğrulama|dogrulama|onay|güvenlik|guvenlik|tek kullanımlık|tek kullanimlik|giriş|giris|kodunuz|kodu|şifreniz|sifreniz|şifre|sifre|verification|verify|security|passcode|one[- ]time|auth(?:entication)?|login|2fa|mfa|otp|pin|code)[^0-9]{0,36}\b(\d{4,8})\b",
        )
        .expect("valid keyword-before OTP regex")
    });
    let kw_after = KEYWORD_AFTER_RE.get_or_init(|| {
        Regex::new(
            r"(?i)\b(\d{4,8})\b[^0-9]{0,36}(?:is your|doğrulama|dogrulama|onay|kodunuz|kodu|şifreniz|sifreniz|verification|security|passcode|otp|code|pin)",
        )
        .expect("valid keyword-after OTP regex")
    });
    let currency_follow = CURRENCY_FOLLOW_RE.get_or_init(|| {
        Regex::new(r"(?i)^\s*(?:tl|try|usd|eur|gbp|%|₺|\$|€)").expect("valid currency regex")
    });

    let candidate_match = prefixed
        .captures(text)
        .and_then(|c| c.get(1))
        .or_else(|| kw_before.captures(text).and_then(|c| c.get(1)))
        .or_else(|| kw_after.captures(text).and_then(|c| c.get(1)))?;

    let code = candidate_match.as_str();
    let tail = &text[candidate_match.end()..];
    if currency_follow.is_match(tail) {
        return None;
    }

    // Reject plain calendar years (1990..=2099) if the code is 4 digits and there is no explicit
    // colon/dash separator right before it.
    if code.len() == 4 {
        if let Ok(n) = code.parse::<u32>() {
            let prefix = &text[..candidate_match.start()];
            let explicit_delim = prefix.trim_end().ends_with(':') || prefix.trim_end().ends_with('-');
            if (1990..=2099).contains(&n) && !explicit_delim {
                return None;
            }
        }
    }

    Some(ExtractedOtp {
        code: code.to_string(),
        issuer: detect_issuer(text),
    })
}

fn detect_issuer(text: &str) -> String {
    let lower = text.to_lowercase();
    let known = [
        ("google", "Google"),
        ("github", "GitHub"),
        ("microsoft", "Microsoft"),
        ("apple", "Apple"),
        ("discord", "Discord"),
        ("amazon", "Amazon"),
        ("telegram", "Telegram"),
        ("whatsapp", "WhatsApp"),
        ("instagram", "Instagram"),
        ("e-devlet", "e-Devlet"),
        ("edevlet", "e-Devlet"),
        ("garanti", "Garanti BBVA"),
        ("akbank", "Akbank"),
        ("ziraat", "Ziraat Bankasi"),
        ("yapı kredi", "Yapi Kredi"),
        ("yapi kredi", "Yapi Kredi"),
        ("iş bankası", "Is Bankasi"),
        ("is bankasi", "Is Bankasi"),
        ("papara", "Papara"),
        ("trendyol", "Trendyol"),
        ("hepsiburada", "Hepsiburada"),
        ("steam", "Steam"),
        ("cloudflare", "Cloudflare"),
    ];
    for (needle, label) in known {
        if lower.contains(needle) {
            return label.to_string();
        }
    }
    "Unknown".to_string()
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

    // Fallback to xclip when running under X11/XWayland without wl-clipboard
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

async fn read_clipboard() -> Option<String> {
    if let Ok(output) = Command::new("wl-paste")
        .arg("--no-newline")
        .output()
        .await
    {
        if output.status.success() {
            return Some(String::from_utf8_lossy(&output.stdout).to_string());
        }
    }
    if let Ok(output) = Command::new("xclip")
        .args(["-o", "-selection", "clipboard"])
        .output()
        .await
    {
        if output.status.success() {
            return Some(String::from_utf8_lossy(&output.stdout).to_string());
        }
    }
    None
}

async fn clear_clipboard() {
    let cleared = Command::new("wl-copy")
        .arg("--clear")
        .status()
        .await
        .map(|s| s.success())
        .unwrap_or(false);
    if !cleared {
        let _ = copy_to_clipboard("").await;
    }
}

#[async_trait]
impl RoasdModule for OtpCaptureModule {
    fn id(&self) -> ModuleId {
        ModuleId::M13OtpCapture
    }

    async fn start(&self, _ctx: ModuleContext) -> ProtoResult<()> {
        self.state.write().await.running = true;
        info!("M13 OtpCaptureModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let active = {
            let mut st = self.state.write().await;
            st.running = false;
            st.active_otp.take()
        };
        if let Some(otp) = active {
            let current = read_clipboard().await;
            if should_wipe_clipboard(current.as_deref(), &otp.code) {
                clear_clipboard().await;
            }
        }
        info!("M13 OtpCaptureModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::OtpDetected {
                code,
                issuer,
                source_package,
                ttl_seconds,
            } => {
                if !self.state.read().await.enabled {
                    return Ok(None);
                }
                self.handle_otp_code(
                    code.clone(),
                    issuer.clone(),
                    source_package.clone(),
                    *ttl_seconds,
                    ctx,
                )
                .await?;
                Ok(None)
            }
            Payload::NotificationEvent {
                app_name,
                package_name,
                title,
                body,
                dismissed,
                ..
            } => {
                if *dismissed || !self.state.read().await.enabled {
                    return Ok(None);
                }
                let combined = format!("{title} {body}");
                if let Some(extracted) = extract_otp_from_text(&combined) {
                    let issuer = if extracted.issuer == "Unknown" && !app_name.is_empty() {
                        app_name.clone()
                    } else {
                        extracted.issuer
                    };
                    self.handle_otp_code(
                        extracted.code,
                        issuer,
                        package_name.clone(),
                        0,
                        ctx,
                    )
                    .await?;
                }
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let now = Utc::now();
        let active_summary = st.active_otp.as_ref().map(|a| {
            let remaining = (a.expires_at - now).num_seconds().max(0);
            json!({
                "masked_code": mask_otp(&a.code),
                "issuer": a.issuer,
                "remaining_secs": remaining,
                "ttl_seconds": a.ttl_seconds,
            })
        });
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
            summary: match &st.active_otp {
                Some(a) => format!(
                    "Active OTP ({}) expires in {}s",
                    a.issuer,
                    (a.expires_at - now).num_seconds().max(0)
                ),
                None => format!(
                    "Listening | TTL: {}s | Captured: {}",
                    st.default_ttl_secs, st.captured_count
                ),
            },
            metrics: json!({
                "default_ttl_secs": st.default_ttl_secs,
                "active_otp": active_summary,
                "captured_count": st.captured_count,
                "auto_wiped_count": st.auto_wiped_count,
                "history": st.history.iter().take(15).cloned().collect::<Vec<_>>(),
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
            "wipe_now" => {
                let active = self.state.read().await.active_otp.clone();
                if let Some(otp) = active {
                    let wiped = execute_ttl_wipe(
                        Arc::clone(&self.state),
                        otp.generation,
                        &otp.code,
                        true,
                    )
                    .await;
                    Ok(json!({ "wiped": wiped }))
                } else {
                    clear_clipboard().await;
                    Ok(json!({ "wiped": true }))
                }
            }
            "set_default_ttl" => {
                let ttl = params
                    .get("ttl_seconds")
                    .and_then(|v| v.as_u64())
                    .ok_or_else(|| ProtoError::Module("missing 'ttl_seconds'".into()))?
                    as u32;
                let clamped = clamp_ttl(ttl);
                self.state.write().await.default_ttl_secs = clamped;
                Ok(json!({ "default_ttl_secs": clamped }))
            }
            "extract_test" => {
                let text = params
                    .get("text")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'text'".into()))?;
                let extracted = extract_otp_from_text(text);
                Ok(json!({ "extracted": extracted }))
            }
            "inject_otp" => {
                let code = params
                    .get("code")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing 'code'".into()))?
                    .to_string();
                let issuer = params
                    .get("issuer")
                    .and_then(|v| v.as_str())
                    .unwrap_or("Manual")
                    .to_string();
                let ttl = params
                    .get("ttl_seconds")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(0) as u32;
                let active = self
                    .handle_otp_code(code, issuer, "manual.ui".into(), ttl, ctx)
                    .await?;
                Ok(json!({
                    "masked_code": mask_otp(&active.code),
                    "issuer": active.issuer,
                    "ttl_seconds": active.ttl_seconds,
                    "expires_at": active.expires_at,
                }))
            }
            "history" => {
                let st = self.state.read().await;
                Ok(json!({
                    "history": st.history.iter().cloned().collect::<Vec<_>>(),
                    "captured_count": st.captured_count,
                    "auto_wiped_count": st.auto_wiped_count,
                }))
            }
            _ => Err(ProtoError::Module(format!("unknown M13 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_english_and_turkish_otp_codes() {
        let g = extract_otp_from_text("G-592814 is your Google verification code.").unwrap();
        assert_eq!(g.code, "592814");
        assert_eq!(g.issuer, "Google");

        let tr = extract_otp_from_text("Garanti BBVA giris dogrulama kodunuz: 482910. Kimseyle paylasmayiniz.").unwrap();
        assert_eq!(tr.code, "482910");
        assert_eq!(tr.issuer, "Garanti BBVA");

        let gh = extract_otp_from_text("Your GitHub 2FA passcode is 84920173").unwrap();
        assert_eq!(gh.code, "84920173");
        assert_eq!(gh.issuer, "GitHub");

        let pin = extract_otp_from_text("4920 is your login PIN for Steam").unwrap();
        assert_eq!(pin.code, "4920");
        assert_eq!(pin.issuer, "Steam");
    }

    #[test]
    fn rejects_non_otp_numbers_and_currency() {
        assert!(extract_otp_from_text("Hesabinizdan 1500 TL cekildi.").is_none());
        assert!(extract_otp_from_text("Toplanti saat 14:30'da baslayacak.").is_none());
        assert!(extract_otp_from_text("Security report for 2025 is ready.").is_none());
    }

    #[test]
    fn ttl_clamping_and_clipboard_wipe_predicate() {
        assert_eq!(clamp_ttl(0), DEFAULT_OTP_TTL_SECS);
        assert_eq!(clamp_ttl(2), MIN_OTP_TTL_SECS);
        assert_eq!(clamp_ttl(60), 60);
        assert_eq!(clamp_ttl(999), MAX_OTP_TTL_SECS);

        assert!(should_wipe_clipboard(Some("482910"), "482910"));
        assert!(should_wipe_clipboard(Some(" 482910\n"), "482910"));
        assert!(!should_wipe_clipboard(Some("some other copied text"), "482910"));
        assert!(!should_wipe_clipboard(None, "482910"));
    }

    #[tokio::test]
    async fn ttl_wipe_clears_matching_generation_only() {
        let state = Arc::new(RwLock::new(OtpState::default()));
        let now = Utc::now();
        {
            let mut st = state.write().await;
            st.generation = 2;
            st.active_otp = Some(ActiveOtp {
                code: "654321".into(),
                issuer: "GitHub".into(),
                source_package: "com.github".into(),
                ttl_seconds: 60,
                captured_at: now,
                expires_at: now + ChronoDuration::seconds(60),
                generation: 2,
            });
            st.history.push_front(RedactedOtpRecord {
                masked_code: mask_otp("654321"),
                issuer: "GitHub".into(),
                source_package: "com.github".into(),
                ttl_seconds: 60,
                captured_at: now,
                wiped: false,
            });
        }

        // Stale timer from generation 1 must NOT wipe generation 2.
        let stale = execute_ttl_wipe(Arc::clone(&state), 1, "111111", false).await;
        assert!(!stale);
        assert!(state.read().await.active_otp.is_some());

        // Current generation 2 timer wipes state and marks history wiped.
        let wiped = execute_ttl_wipe(Arc::clone(&state), 2, "654321", false).await;
        assert!(wiped);
        let st = state.read().await;
        assert!(st.active_otp.is_none());
        assert_eq!(st.auto_wiped_count, 1);
        assert!(st.history.front().unwrap().wiped);
    }
}
