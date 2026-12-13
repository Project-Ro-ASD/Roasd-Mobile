//! Module 20: Fedora `firewalld` Diagnostics, Ed25519 QR Pairing, Trusted Peer Store,
//! and Live Link Diagnostics Report.

use std::collections::{BTreeSet, HashMap};
use std::fmt;
use std::net::UdpSocket as StdUdpSocket;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration as StdDuration;

use async_trait::async_trait;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chrono::{DateTime, Duration as ChronoDuration, Utc};
use directories::ProjectDirs;
use rand::{rngs::OsRng, RngCore};
use roasd_proto::crypto::fingerprint_from_pub_bytes;
use roasd_proto::{
    ports, DaemonEvent, DeviceIdentity, DeviceInfo, Envelope, ModuleContext, ModuleId, ModuleState,
    ModuleStatus, PairingQrPayload, Payload, ProtoError, ProtoResult, RoasdModule, TransportKind,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use tokio::process::Command;
use tokio::sync::RwLock;
use tracing::{info, warn};
use uuid::Uuid;

use crate::m01_transport::MultiTransportModule;

/// Default QR pairing payload lifetime (3 minutes).
pub const DEFAULT_QR_TTL_SECS: u64 = 180;

/// Single firewalld port/protocol rule (e.g. `47891/tcp`).
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
pub struct FirewalldRule {
    pub port: u16,
    pub protocol: String,
}

impl FirewalldRule {
    pub fn new(port: u16, protocol: &str) -> Self {
        Self {
            port,
            protocol: protocol.to_ascii_lowercase(),
        }
    }

    pub fn as_spec(&self) -> String {
        format!("{}/{}", self.port, self.protocol)
    }
}

/// Complete set of Roasd-Mobile local ports (47890-47896) checked against Fedora `firewalld`.
pub fn required_firewalld_rules() -> Vec<FirewalldRule> {
    vec![
        FirewalldRule::new(ports::DISCOVERY_UDP, "udp"),
        FirewalldRule::new(ports::CONTROL_TLS_TCP, "tcp"),
        FirewalldRule::new(ports::DESKTOP_UI_HTTP, "tcp"),
        FirewalldRule::new(ports::WEBDAV_FS_HTTP, "tcp"),
        FirewalldRule::new(ports::SCREEN_STREAM_TCP, "tcp"),
        FirewalldRule::new(ports::WEBCAM_STREAM_UDP, "udp"),
        FirewalldRule::new(ports::AUDIO_BRIDGE_UDP, "udp"),
    ]
}

/// Structured Fedora `firewalld` diagnostic report with one-click repair commands.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FirewalldStatus {
    pub firewalld_running: bool,
    pub firewalld_ok: bool,
    pub default_zone: Option<String>,
    pub roasd_service_enabled: bool,
    pub open_ports: Vec<u16>,
    pub missing_rules: Vec<FirewalldRule>,
    pub repair_commands: Vec<String>,
    pub one_click_command: String,
    pub note: String,
}

/// Parses `firewall-cmd --list-ports` output into sorted, deduplicated `FirewalldRule` items.
/// Supports both single entries (`47891/tcp`) and port ranges (`47890-47896/udp`).
pub fn parse_firewalld_ports(output: &str) -> Vec<FirewalldRule> {
    let mut rules = BTreeSet::new();
    for token in output.split_whitespace() {
        let Some((port_part, proto_part)) = token.split_once('/') else {
            continue;
        };
        let proto = proto_part.trim().to_ascii_lowercase();
        if proto != "tcp" && proto != "udp" {
            continue;
        }
        if let Some((start_s, end_s)) = port_part.split_once('-') {
            if let (Ok(start), Ok(end)) = (start_s.trim().parse::<u16>(), end_s.trim().parse::<u16>())
            {
                if start <= end && (end - start) <= 1024 {
                    for p in start..=end {
                        rules.insert(FirewalldRule::new(p, &proto));
                    }
                }
            }
        } else if let Ok(port) = port_part.trim().parse::<u16>() {
            rules.insert(FirewalldRule::new(port, &proto));
        }
    }
    rules.into_iter().collect()
}

/// Generates individual `sudo firewall-cmd` repair commands and a combined one-click shell command.
pub fn generate_firewalld_repair_commands(
    missing: &[FirewalldRule],
    zone: Option<&str>,
) -> (Vec<String>, String) {
    if missing.is_empty() {
        return (Vec::new(), String::new());
    }
    let zone_flag = zone
        .map(str::trim)
        .filter(|z| !z.is_empty())
        .map(|z| format!("--zone={z} "))
        .unwrap_or_default();

    let mut commands: Vec<String> = missing
        .iter()
        .map(|r| {
            format!(
                "sudo firewall-cmd {zone_flag}--permanent --add-port={}",
                r.as_spec()
            )
        })
        .collect();
    commands.push("sudo firewall-cmd --reload".to_string());

    let one_click = commands.join(" && ");
    (commands, one_click)
}

/// Evaluates `firewalld` readiness from raw command outputs (pure and unit-testable).
pub fn evaluate_firewalld_status(
    firewalld_running: bool,
    default_zone: Option<String>,
    ports_output: &str,
    services_output: &str,
) -> FirewalldStatus {
    let required = required_firewalld_rules();

    if !firewalld_running {
        let all_ports: Vec<u16> = required.iter().map(|r| r.port).collect();
        return FirewalldStatus {
            firewalld_running: false,
            firewalld_ok: true,
            default_zone,
            roasd_service_enabled: false,
            open_ports: all_ports,
            missing_rules: Vec::new(),
            repair_commands: Vec::new(),
            one_click_command: String::new(),
            note: "firewalld is not active; local ports 47890-47896 are not blocked by firewalld"
                .into(),
        };
    }

    let roasd_service_enabled = services_output
        .split_whitespace()
        .any(|svc| svc.eq_ignore_ascii_case("roasd"));

    let parsed: BTreeSet<FirewalldRule> = parse_firewalld_ports(ports_output).into_iter().collect();

    let mut open_ports = BTreeSet::new();
    let mut missing_rules = Vec::new();

    for rule in &required {
        if roasd_service_enabled || parsed.contains(rule) {
            open_ports.insert(rule.port);
        } else {
            missing_rules.push(rule.clone());
        }
    }

    let firewalld_ok = missing_rules.is_empty();
    let (repair_commands, one_click_command) =
        generate_firewalld_repair_commands(&missing_rules, default_zone.as_deref());

    let note = if firewalld_ok {
        if roasd_service_enabled {
            "firewalld active with `roasd` service enabled (ports 47890-47896 open)".into()
        } else {
            "firewalld active and all Roasd ports (47890-47896) are open".into()
        }
    } else {
        format!(
            "firewalld is blocking {} required Roasd port rule(s); run the repair command",
            missing_rules.len()
        )
    };

    FirewalldStatus {
        firewalld_running: true,
        firewalld_ok,
        default_zone,
        roasd_service_enabled,
        open_ports: open_ports.into_iter().collect(),
        missing_rules,
        repair_commands,
        one_click_command,
        note,
    }
}

/// Executes a short, non-interactive command with a strict timeout so Fedora Polkit
/// never hangs non-root `firewall-cmd` diagnostics.
async fn run_probe_cmd(program: &str, args: &[&str], timeout_ms: u64) -> Option<String> {
    use std::process::Stdio;
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    let fut = cmd.output();
    match tokio::time::timeout(StdDuration::from_millis(timeout_ms), fut).await {
        Ok(Ok(out)) if out.status.success() => {
            Some(String::from_utf8_lossy(&out.stdout).to_string())
        }
        _ => None,
    }
}

/// Executes live Fedora `firewalld` probes asynchronously without hanging on Polkit prompts.
pub async fn run_firewalld_check() -> FirewalldStatus {
    // `systemctl is-active firewalld` succeeds instantly for non-root users without Polkit.
    let running = match run_probe_cmd("systemctl", &["is-active", "firewalld"], 1200).await {
        Some(out) => out.trim() == "active",
        None => match run_probe_cmd("firewall-cmd", &["--state"], 1200).await {
            Some(out) => out.trim() == "running",
            None => false,
        },
    };

    if !running {
        return evaluate_firewalld_status(false, None, "", "");
    }

    // Run all three read-only firewall-cmd queries concurrently (Python CLI takes ~1.3s on Fedora)
    let (zone_opt, ports_opt, services_opt) = tokio::join!(
        run_probe_cmd("firewall-cmd", &["--get-default-zone"], 4000),
        run_probe_cmd("firewall-cmd", &["--list-ports"], 4000),
        run_probe_cmd("firewall-cmd", &["--list-services"], 4000),
    );

    let zone = zone_opt
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    let ports_output = ports_opt.unwrap_or_default();
    let mut services_output = services_opt.unwrap_or_default();

    // Non-root fallback on Fedora when Polkit denies `firewall-cmd --list-services`:
    // check whether our installed service XML exists and is referenced in an active zone XML.
    if services_output.is_empty() && Path::new("/etc/firewalld/services/roasd.xml").exists() {
        let mut zone_has_roasd = false;
        if let Ok(entries) = std::fs::read_dir("/etc/firewalld/zones") {
            for entry in entries.flatten() {
                if let Ok(content) = std::fs::read_to_string(entry.path()) {
                    if content.contains("service name=\"roasd\"") {
                        zone_has_roasd = true;
                        break;
                    }
                }
            }
        }
        // Report `roasd` only when an active zone XML actually enables the service.
        if zone_has_roasd {
            services_output.push_str("roasd");
        }
    }

    evaluate_firewalld_status(true, zone, &ports_output, &services_output)
}

/// Errors produced during Ed25519 QR or PairRequest/PairResponse verification.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairingError {
    Expired,
    InvalidNonce,
    SessionAlreadyUsed,
    InvalidPublicKey,
    FingerprintMismatch,
    InvalidSignature,
}

impl fmt::Display for PairingError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Expired => write!(f, "pairing payload or session has expired"),
            Self::InvalidNonce => write!(f, "unknown or mismatched pairing nonce"),
            Self::SessionAlreadyUsed => write!(f, "pairing session nonce has already been consumed"),
            Self::InvalidPublicKey => write!(f, "invalid base64 or Ed25519 public key"),
            Self::FingerprintMismatch => {
                write!(f, "device SHA-256 fingerprint does not match public key")
            }
            Self::InvalidSignature => write!(f, "Ed25519 signature verification failed"),
        }
    }
}

impl std::error::Error for PairingError {}

/// Signed QR payload wrapper ready for desktop QR rendering and S24 FE scanning.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SignedPairingQr {
    pub session_id: Uuid,
    pub payload: PairingQrPayload,
    pub signature_b64: String,
    pub payload_sha256: String,
    pub qr_uri: String,
}

/// Active host-side pairing session bound to a generated QR nonce.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingSession {
    pub session_id: Uuid,
    pub nonce: String,
    pub created_at: DateTime<Utc>,
    pub expires_at: DateTime<Utc>,
    pub used: bool,
}

impl PairingSession {
    pub fn is_valid_at(&self, now: DateTime<Utc>) -> Result<(), PairingError> {
        if self.used {
            return Err(PairingError::SessionAlreadyUsed);
        }
        if now > self.expires_at {
            return Err(PairingError::Expired);
        }
        Ok(())
    }
}

/// Builds the canonical byte representation signed inside `SignedPairingQr`.
pub fn canonical_qr_message(payload: &PairingQrPayload) -> Vec<u8> {
    format!(
        "roasd-qr-v1|{}|{}|{}|{}|{}|{}|{}",
        payload.device_id,
        payload.name,
        payload.host_ips.join(","),
        payload.port,
        payload.public_key_b64,
        payload.pairing_nonce,
        payload.expires_at.timestamp()
    )
    .into_bytes()
}

/// Builds the canonical Ed25519 message signed by the initiator inside `Payload::PairRequest`.
pub fn build_pair_request_message(device: &DeviceInfo, nonce: &str) -> Vec<u8> {
    format!(
        "roasd-pair-req-v1|{}|{}|{}|{}",
        device.device_id, device.public_key_b64, device.fingerprint, nonce
    )
    .into_bytes()
}

/// Builds the canonical Ed25519 message signed by the responder inside `Payload::PairResponse`.
pub fn build_pair_response_message(
    accepted: bool,
    device: &DeviceInfo,
    peer_device_id: &str,
    nonce: &str,
) -> Vec<u8> {
    format!(
        "roasd-pair-resp-v1|{}|{}|{}|{}|{}",
        accepted, device.device_id, device.public_key_b64, peer_device_id, nonce
    )
    .into_bytes()
}

fn verify_fingerprint(public_key_b64: &str, expected_fingerprint: &str) -> Result<(), PairingError> {
    let raw = B64
        .decode(public_key_b64)
        .map_err(|_| PairingError::InvalidPublicKey)?;
    if raw.len() != 32 {
        return Err(PairingError::InvalidPublicKey);
    }
    let computed = fingerprint_from_pub_bytes(&raw);
    if !computed.eq_ignore_ascii_case(expected_fingerprint) {
        return Err(PairingError::FingerprintMismatch);
    }
    Ok(())
}

/// Verifies QR expiry, SHA-256 fingerprint consistency, and Ed25519 signature.
pub fn verify_signed_qr(signed: &SignedPairingQr, now: DateTime<Utc>) -> Result<(), PairingError> {
    if now > signed.payload.expires_at {
        return Err(PairingError::Expired);
    }
    verify_fingerprint(&signed.payload.public_key_b64, &signed.payload.fingerprint)?;
    let msg = canonical_qr_message(&signed.payload);
    let ok = DeviceIdentity::verify_b64(&signed.payload.public_key_b64, &msg, &signed.signature_b64)
        .map_err(|_| PairingError::InvalidSignature)?;
    if !ok {
        return Err(PairingError::InvalidSignature);
    }
    Ok(())
}

/// Verifies a remote peer's Ed25519 signature and fingerprint inside `Payload::PairRequest`.
pub fn verify_pair_request(
    device: &DeviceInfo,
    nonce: &str,
    signature_b64: &str,
) -> Result<(), PairingError> {
    verify_fingerprint(&device.public_key_b64, &device.fingerprint)?;
    let msg = build_pair_request_message(device, nonce);
    let ok = DeviceIdentity::verify_b64(&device.public_key_b64, &msg, signature_b64)
        .map_err(|_| PairingError::InvalidSignature)?;
    if !ok {
        return Err(PairingError::InvalidSignature);
    }
    Ok(())
}

/// Verifies a remote peer's Ed25519 signature and fingerprint inside `Payload::PairResponse`.
pub fn verify_pair_response(
    accepted: bool,
    device: &DeviceInfo,
    peer_device_id: &str,
    nonce: &str,
    signature_b64: &str,
) -> Result<(), PairingError> {
    verify_fingerprint(&device.public_key_b64, &device.fingerprint)?;
    let msg = build_pair_response_message(accepted, device, peer_device_id, nonce);
    let ok = DeviceIdentity::verify_b64(&device.public_key_b64, &msg, signature_b64)
        .map_err(|_| PairingError::InvalidSignature)?;
    if !ok {
        return Err(PairingError::InvalidSignature);
    }
    Ok(())
}

/// Detects the primary outbound LAN IPv4 address via the kernel routing table (no packets sent).
pub fn detect_local_lan_ips() -> Vec<String> {
    let mut ips = Vec::new();
    for probe in ["1.1.1.1:80", "192.168.1.1:80", "10.0.0.1:80"] {
        if let Ok(sock) = StdUdpSocket::bind("0.0.0.0:0") {
            if sock.connect(probe).is_ok() {
                if let Ok(local) = sock.local_addr() {
                    let ip = local.ip().to_string();
                    if !local.ip().is_loopback() && !ips.contains(&ip) {
                        ips.push(ip);
                    }
                }
            }
        }
    }
    if ips.is_empty() {
        ips.push("127.0.0.1".to_string());
    }
    ips
}

/// Resolves the XDG configuration directory for Roasd-Mobile (`~/.config/roasd-mobile` on Linux).
pub fn default_config_dir() -> PathBuf {
    if let Some(proj) = ProjectDirs::from("org", "roasd", "roasd-mobile") {
        proj.config_dir().to_path_buf()
    } else {
        PathBuf::from(".roasd-mobile")
    }
}

/// Persisted trusted peer entry stored in `trusted_peers.json`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TrustedPeer {
    pub device_id: String,
    pub name: String,
    pub os: String,
    pub model: String,
    pub public_key_b64: String,
    pub fingerprint: String,
    pub paired_at: DateTime<Utc>,
    pub last_verified_at: Option<DateTime<Utc>>,
}

impl From<&DeviceInfo> for TrustedPeer {
    fn from(info: &DeviceInfo) -> Self {
        let now = Utc::now();
        Self {
            device_id: info.device_id.clone(),
            name: info.name.clone(),
            os: info.os.clone(),
            model: info.model.clone(),
            public_key_b64: info.public_key_b64.clone(),
            fingerprint: info.fingerprint.clone(),
            paired_at: now,
            last_verified_at: Some(now),
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct TrustedPeerFile {
    version: u16,
    peers: Vec<TrustedPeer>,
}

/// JSON-backed trusted peer store persisted under the user's XDG config directory.
#[derive(Debug, Clone)]
pub struct TrustedPeerStore {
    path: PathBuf,
    peers: HashMap<String, TrustedPeer>,
}

impl TrustedPeerStore {
    pub fn default_path() -> PathBuf {
        default_config_dir().join("trusted_peers.json")
    }

    pub fn load(path: PathBuf) -> ProtoResult<Self> {
        if !path.exists() {
            return Ok(Self {
                path,
                peers: HashMap::new(),
            });
        }
        let raw = std::fs::read_to_string(&path)?;
        let parsed: TrustedPeerFile = serde_json::from_str(&raw)?;
        let peers = parsed
            .peers
            .into_iter()
            .map(|p| (p.device_id.clone(), p))
            .collect();
        Ok(Self { path, peers })
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn save(&self) -> ProtoResult<()> {
        if let Some(parent) = self.path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let mut peers: Vec<TrustedPeer> = self.peers.values().cloned().collect();
        peers.sort_by(|a, b| a.device_id.cmp(&b.device_id));
        let payload = TrustedPeerFile { version: 1, peers };
        let json_str = serde_json::to_string_pretty(&payload)?;
        std::fs::write(&self.path, json_str)?;
        Ok(())
    }

    pub fn upsert(&mut self, peer: TrustedPeer) -> ProtoResult<()> {
        self.peers.insert(peer.device_id.clone(), peer);
        self.save()
    }

    pub fn remove(&mut self, device_id: &str) -> ProtoResult<bool> {
        let removed = self.peers.remove(device_id).is_some();
        if removed {
            self.save()?;
        }
        Ok(removed)
    }

    pub fn get(&self, device_id: &str) -> Option<&TrustedPeer> {
        self.peers.get(device_id)
    }

    pub fn is_trusted(&self, device_id: &str, public_key_b64: &str) -> bool {
        self.peers
            .get(device_id)
            .map(|p| p.public_key_b64 == public_key_b64)
            .unwrap_or(false)
    }

    pub fn list(&self) -> Vec<TrustedPeer> {
        let mut items: Vec<TrustedPeer> = self.peers.values().cloned().collect();
        items.sort_by(|a, b| a.paired_at.cmp(&b.paired_at));
        items
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct StoredIdentityFile {
    secret_b64: String,
    public_key_b64: String,
    fingerprint: String,
}

/// Loads an existing Ed25519 `DeviceIdentity` from `path` or generates & persists a new one.
pub fn load_or_create_identity(path: &Path) -> ProtoResult<DeviceIdentity> {
    if path.exists() {
        let raw = std::fs::read_to_string(path)?;
        let stored: StoredIdentityFile = serde_json::from_str(&raw)?;
        return DeviceIdentity::from_secret_b64(&stored.secret_b64)
            .map_err(|e| ProtoError::Module(format!("failed to load identity: {e}")));
    }

    let identity = DeviceIdentity::generate();
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }
    let stored = StoredIdentityFile {
        secret_b64: identity.secret_b64(),
        public_key_b64: identity.public_key_b64(),
        fingerprint: identity.fingerprint(),
    };
    std::fs::write(path, serde_json::to_string_pretty(&stored)?)?;

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }

    Ok(identity)
}

/// Live link telemetry snapshot supplied by M01 or updated externally for M20 diagnostics.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LinkTelemetrySnapshot {
    pub active_transport: TransportKind,
    pub rtt_ms: f32,
    pub jitter_ms: f32,
    pub bandwidth_mbps: f32,
}

impl Default for LinkTelemetrySnapshot {
    fn default() -> Self {
        Self {
            active_transport: TransportKind::WifiLan,
            rtt_ms: 0.0,
            jitter_ms: 0.0,
            bandwidth_mbps: 0.0,
        }
    }
}

/// Combined diagnostics report returned to the desktop UI and emitted over the wire.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiagnosticsSnapshot {
    pub generated_at: DateTime<Utc>,
    pub firewalld: FirewalldStatus,
    pub active_transport: TransportKind,
    pub rtt_ms: f32,
    pub jitter_ms: f32,
    pub bandwidth_mbps: f32,
    pub local_fingerprint: String,
    pub trusted_peers_count: usize,
}

impl DiagnosticsSnapshot {
    pub fn to_payload(&self) -> Payload {
        Payload::DiagnosticsReport {
            firewalld_ok: self.firewalld.firewalld_ok,
            open_ports: self.firewalld.open_ports.clone(),
            active_transport: self.active_transport,
            rtt_ms: self.rtt_ms,
            jitter_ms: self.jitter_ms,
            bandwidth_mbps: self.bandwidth_mbps,
        }
    }
}

struct SecurityState {
    module_state: ModuleState,
    enabled: bool,
    store: TrustedPeerStore,
    sessions: HashMap<String, PairingSession>,
    last_firewalld: Option<FirewalldStatus>,
    last_diagnostics: Option<DiagnosticsSnapshot>,
    remote_diagnostics: Option<Payload>,
    link_telemetry: LinkTelemetrySnapshot,
}

/// Module 20: Security, Pairing & `firewalld` Diagnostics implementing `RoasdModule`.
pub struct SecurityDiagnosticsModule {
    identity: DeviceIdentity,
    state: Arc<RwLock<SecurityState>>,
    transport: Option<Arc<MultiTransportModule>>,
}

impl Default for SecurityDiagnosticsModule {
    fn default() -> Self {
        Self::new(DeviceIdentity::generate())
    }
}

impl SecurityDiagnosticsModule {
    /// Creates M20 with an explicit Ed25519 `DeviceIdentity` using the XDG trusted peer store.
    pub fn new(identity: DeviceIdentity) -> Self {
        let store_path = TrustedPeerStore::default_path();
        Self::with_store_path(identity, store_path)
    }

    /// Loads or creates both the persisted Ed25519 identity and trusted peer store under XDG config.
    pub fn load_or_generate() -> Self {
        let cfg_dir = default_config_dir();
        let identity = load_or_create_identity(&cfg_dir.join("identity.json"))
            .unwrap_or_else(|err| {
                warn!("Falling back to ephemeral DeviceIdentity: {err}");
                DeviceIdentity::generate()
            });
        Self::with_store_path(identity, cfg_dir.join("trusted_peers.json"))
    }

    /// Creates M20 with a custom trusted-peer store path (ideal for isolated tests).
    pub fn with_store_path(identity: DeviceIdentity, store_path: PathBuf) -> Self {
        let store = TrustedPeerStore::load(store_path.clone()).unwrap_or_else(|err| {
            warn!("Failed to load trusted peer store at {}: {err}", store_path.display());
            TrustedPeerStore {
                path: store_path,
                peers: HashMap::new(),
            }
        });

        Self {
            identity,
            state: Arc::new(RwLock::new(SecurityState {
                module_state: ModuleState::Inactive,
                enabled: true,
                store,
                sessions: HashMap::new(),
                last_firewalld: None,
                last_diagnostics: None,
                remote_diagnostics: None,
                link_telemetry: LinkTelemetrySnapshot::default(),
            })),
            transport: None,
        }
    }

    /// Links M01 `MultiTransportModule` so M20 `DiagnosticsReport` reads live RTT/jitter telemetry.
    pub fn with_transport(mut self, transport: Arc<MultiTransportModule>) -> Self {
        self.transport = Some(transport);
        self
    }

    pub fn identity(&self) -> &DeviceIdentity {
        &self.identity
    }

    /// Updates fallback link telemetry when M01 is not directly attached.
    pub async fn update_link_telemetry(&self, telemetry: LinkTelemetrySnapshot) {
        let mut guard = self.state.write().await;
        guard.link_telemetry = telemetry;
    }

    /// Generates an Ed25519-signed `PairingQrPayload` with an active nonce session.
    pub async fn generate_pairing_qr(
        &self,
        local_device: &DeviceInfo,
        host_ips: Option<Vec<String>>,
        ttl_secs: u64,
    ) -> ProtoResult<SignedPairingQr> {
        let now = Utc::now();
        let ttl = ChronoDuration::from_std(StdDuration::from_secs(ttl_secs.max(10)))
            .unwrap_or_else(|_| ChronoDuration::zero());
        let expires_at = now + ttl;

        let mut nonce_bytes = [0u8; 24];
        OsRng.fill_bytes(&mut nonce_bytes);
        let pairing_nonce = hex::encode(nonce_bytes);
        let session_id = Uuid::new_v4();

        let ips = host_ips
            .filter(|v| !v.is_empty())
            .unwrap_or_else(detect_local_lan_ips);

        let payload = PairingQrPayload {
            device_id: local_device.device_id.clone(),
            name: local_device.name.clone(),
            host_ips: ips,
            port: ports::CONTROL_TLS_TCP,
            public_key_b64: self.identity.public_key_b64(),
            fingerprint: self.identity.fingerprint(),
            pairing_nonce: pairing_nonce.clone(),
            expires_at,
        };

        let canonical = canonical_qr_message(&payload);
        let signature_b64 = self.identity.sign_b64(&canonical);
        let payload_sha256 = hex::encode(Sha256::digest(&canonical));

        let qr_json = serde_json::to_vec(&json!({
            "session_id": session_id,
            "payload": &payload,
            "signature_b64": &signature_b64,
        }))?;
        let qr_uri = format!("roasd://pair?data={}", B64.encode(qr_json));

        let session = PairingSession {
            session_id,
            nonce: pairing_nonce.clone(),
            created_at: now,
            expires_at,
            used: false,
        };

        {
            let mut guard = self.state.write().await;
            // Prune expired sessions before inserting the fresh one.
            guard.sessions.retain(|_, s| s.expires_at > now && !s.used);
            guard.sessions.insert(pairing_nonce, session);
        }

        Ok(SignedPairingQr {
            session_id,
            payload,
            signature_b64,
            payload_sha256,
            qr_uri,
        })
    }

    /// Runs live Fedora `firewalld` diagnostics and combines them with active M01 link telemetry.
    pub async fn run_diagnostics(&self) -> DiagnosticsSnapshot {
        self.run_diagnostics_with_options(true).await
    }

    /// Returns cached `firewalld` diagnostics combined with live M01 link telemetry unless `force` is true.
    pub async fn run_diagnostics_with_options(&self, force: bool) -> DiagnosticsSnapshot {
        let cached_fw = if !force {
            self.state.read().await.last_firewalld.clone()
        } else {
            None
        };

        let firewalld = match cached_fw {
            Some(fw) => fw,
            None => run_firewalld_check().await,
        };

        let telemetry = if let Some(ref transport) = self.transport {
            let (active_transport, metrics) = transport.link_snapshot().await;
            LinkTelemetrySnapshot {
                active_transport,
                rtt_ms: metrics.rtt_ms,
                jitter_ms: metrics.jitter_ms,
                bandwidth_mbps: metrics.bandwidth_mbps,
            }
        } else {
            self.state.read().await.link_telemetry.clone()
        };

        let mut guard = self.state.write().await;
        let trusted_peers_count = guard.store.list().len();
        let snapshot = DiagnosticsSnapshot {
            generated_at: Utc::now(),
            firewalld: firewalld.clone(),
            active_transport: telemetry.active_transport,
            rtt_ms: telemetry.rtt_ms,
            jitter_ms: telemetry.jitter_ms,
            bandwidth_mbps: telemetry.bandwidth_mbps,
            local_fingerprint: self.identity.fingerprint(),
            trusted_peers_count,
        };

        guard.last_firewalld = Some(firewalld);
        guard.last_diagnostics = Some(snapshot.clone());
        snapshot
    }

    /// Lists all currently trusted peers from the JSON store.
    pub async fn trusted_peers(&self) -> Vec<TrustedPeer> {
        self.state.read().await.store.list()
    }

    /// Returns the most recent local diagnostics snapshot, if one has been run.
    pub async fn last_diagnostics(&self) -> Option<DiagnosticsSnapshot> {
        self.state.read().await.last_diagnostics.clone()
    }

    /// Returns the most recent remote `DiagnosticsReport` payload received from a peer.
    pub async fn remote_diagnostics(&self) -> Option<Payload> {
        self.state.read().await.remote_diagnostics.clone()
    }
}

#[async_trait]
impl RoasdModule for SecurityDiagnosticsModule {
    fn id(&self) -> ModuleId {
        ModuleId::M20SecurityDiagnostics
    }

    async fn start(&self, _ctx: ModuleContext) -> ProtoResult<()> {
        let fw = run_firewalld_check().await;
        let mut guard = self.state.write().await;
        guard.module_state = if fw.firewalld_ok {
            ModuleState::Active
        } else {
            ModuleState::Degraded
        };
        guard.last_firewalld = Some(fw);
        info!(
            fingerprint = %self.identity.fingerprint(),
            trusted_peers = guard.store.list().len(),
            "M20 SecurityDiagnosticsModule started"
        );
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut guard = self.state.write().await;
        guard.module_state = ModuleState::Inactive;
        info!("M20 SecurityDiagnosticsModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::PairRequest {
                device,
                nonce,
                signature_b64,
            } => {
                let now = Utc::now();
                let sig_check = verify_pair_request(device, nonce, signature_b64);

                let (accepted, reason) = {
                    let mut guard = self.state.write().await;
                    let state = &mut *guard;
                    let already_trusted = state
                        .store
                        .is_trusted(&device.device_id, &device.public_key_b64);

                    match sig_check {
                        Err(err) => (false, format!("Ed25519 verification failed: {err}")),
                        Ok(()) => {
                            if let Some(session) = state.sessions.get_mut(nonce) {
                                match session.is_valid_at(now) {
                                    Ok(()) => {
                                        session.used = true;
                                        let peer = TrustedPeer::from(device);
                                        if let Err(err) = state.store.upsert(peer) {
                                            warn!("Failed to persist trusted peer: {err}");
                                        }
                                        (true, "QR pairing verified and peer trusted".to_string())
                                    }
                                    Err(err) => (false, format!("pairing session rejected: {err}")),
                                }
                            } else if already_trusted {
                                let mut updated = TrustedPeer::from(device);
                                if let Some(existing) = state.store.get(&device.device_id) {
                                    updated.paired_at = existing.paired_at;
                                }
                                let _ = state.store.upsert(updated);
                                (true, "trusted peer re-authenticated".to_string())
                            } else {
                                (false, PairingError::InvalidNonce.to_string())
                            }
                        }
                    }
                };

                let mut local_dev = ctx.local_device.clone();
                local_dev.public_key_b64 = self.identity.public_key_b64();
                local_dev.fingerprint = self.identity.fingerprint();

                let resp_msg =
                    build_pair_response_message(accepted, &local_dev, &device.device_id, nonce);
                let resp_sig = self.identity.sign_b64(&resp_msg);

                let _ = ctx.event_tx.send(DaemonEvent::SystemAlert {
                    severity: if accepted {
                        "info".into()
                    } else {
                        "warning".into()
                    },
                    title: if accepted {
                        "Device Paired".into()
                    } else {
                        "Pairing Rejected".into()
                    },
                    message: format!("{} ({}): {}", device.name, device.fingerprint, reason),
                });

                let reply = Envelope::new(
                    ModuleId::M20SecurityDiagnostics,
                    local_dev.device_id.clone(),
                    Payload::PairResponse {
                        accepted,
                        device: local_dev,
                        signature_b64: resp_sig,
                    },
                );
                Ok(Some(reply))
            }
            Payload::PairResponse {
                accepted,
                device,
                signature_b64: _,
            } => {
                if *accepted {
                    if verify_fingerprint(&device.public_key_b64, &device.fingerprint).is_ok() {
                        let mut guard = self.state.write().await;
                        let _ = guard.store.upsert(TrustedPeer::from(device));
                        info!(peer = %device.name, "Stored accepted PairResponse peer");
                    }
                }
                Ok(None)
            }
            Payload::DiagnosticsReport { .. } => {
                let mut guard = self.state.write().await;
                guard.remote_diagnostics = Some(envelope.payload.clone());
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(
                ModuleId::M20SecurityDiagnostics,
            )),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let guard = self.state.read().await;
        let fw_ok = guard
            .last_firewalld
            .as_ref()
            .map(|f| f.firewalld_ok)
            .unwrap_or(true);
        let peer_count = guard.store.list().len();
        let active_sessions = guard
            .sessions
            .values()
            .filter(|s| !s.used && s.expires_at > Utc::now())
            .count();

        let summary = if fw_ok {
            format!("Ağ hazır • {} güvenilen cihaz", peer_count)
        } else {
            format!("Güvenlik duvarı izni gerekli • {} güvenilen cihaz", peer_count)
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: guard.module_state,
            enabled: guard.enabled,
            summary,
            metrics: json!({
                "fingerprint": self.identity.fingerprint(),
                "public_key_b64": self.identity.public_key_b64(),
                "trusted_peers": peer_count,
                "active_pairing_sessions": active_sessions,
                "firewalld": guard.last_firewalld,
                "last_diagnostics": guard.last_diagnostics,
                "remote_diagnostics": guard.remote_diagnostics,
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
            "generate_qr" | "pairing_qr" => {
                let ttl_secs = params
                    .get("ttl_seconds")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(DEFAULT_QR_TTL_SECS);
                let host_ips = params
                    .get("host_ips")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|v| v.as_str().map(ToString::to_string))
                            .collect::<Vec<_>>()
                    });

                let signed = self
                    .generate_pairing_qr(&ctx.local_device, host_ips, ttl_secs)
                    .await?;
                Ok(serde_json::to_value(signed)?)
            }
            "diagnostics" | "check_firewalld" => {
                let force = params
                    .get("force")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                let diag = self.run_diagnostics_with_options(force).await;
                let env = Envelope::new(
                    ModuleId::M20SecurityDiagnostics,
                    ctx.local_device.device_id.clone(),
                    diag.to_payload(),
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(serde_json::to_value(diag)?)
            }
            "list_peers" => {
                let peers = self.trusted_peers().await;
                Ok(json!({ "peers": peers }))
            }
            "revoke_peer" | "unpair" => {
                let device_id = params
                    .get("device_id")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ProtoError::Module("missing required `device_id`".into()))?;
                let removed = {
                    let mut guard = self.state.write().await;
                    guard.store.remove(device_id)?
                };
                Ok(json!({
                    "device_id": device_id,
                    "revoked": removed,
                }))
            }
            "verify_qr" => {
                let signed: SignedPairingQr = serde_json::from_value(params)?;
                match verify_signed_qr(&signed, Utc::now()) {
                    Ok(()) => Ok(json!({ "valid": true })),
                    Err(err) => Ok(json!({ "valid": false, "error": err.to_string() })),
                }
            }
            "status" => {
                let st = self.status().await;
                Ok(serde_json::to_value(st)?)
            }
            other => Err(ProtoError::Module(format!(
                "unsupported M20 UI action: {other}"
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::sync::broadcast;

    fn make_device_with_identity(id: &str, name: &str, identity: &DeviceIdentity) -> DeviceInfo {
        DeviceInfo {
            device_id: id.to_string(),
            name: name.to_string(),
            os: "Android 14 (One UI 6.1)".to_string(),
            model: "Samsung Galaxy S24 FE".to_string(),
            public_key_b64: identity.public_key_b64(),
            fingerprint: identity.fingerprint(),
            protocol_version: 1,
        }
    }

    fn temp_store_path(label: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "roasd_m20_test_{label}_{}.json",
            Uuid::new_v4()
        ))
    }

    #[test]
    fn firewalld_port_parser_handles_singles_ranges_and_noise() {
        let raw = "22/tcp 47890/udp 47891-47894/tcp 47895-47896/udp bogus invalid/sctp 9000-8000/tcp";
        let rules = parse_firewalld_ports(raw);

        assert!(rules.contains(&FirewalldRule::new(22, "tcp")));
        assert!(rules.contains(&FirewalldRule::new(47890, "udp")));
        assert!(rules.contains(&FirewalldRule::new(47891, "tcp")));
        assert!(rules.contains(&FirewalldRule::new(47892, "tcp")));
        assert!(rules.contains(&FirewalldRule::new(47893, "tcp")));
        assert!(rules.contains(&FirewalldRule::new(47894, "tcp")));
        assert!(rules.contains(&FirewalldRule::new(47895, "udp")));
        assert!(rules.contains(&FirewalldRule::new(47896, "udp")));
        assert_eq!(rules.len(), 8);
    }

    #[test]
    fn firewalld_evaluator_detects_missing_ports_and_generates_repair_commands() {
        // Missing 47893/tcp, 47894/tcp, 47895/udp, 47896/udp
        let status = evaluate_firewalld_status(
            true,
            Some("FedoraWorkstation".into()),
            "47890/udp 47891/tcp 47892/tcp",
            "dhcpv6-client mdns ssh",
        );

        assert!(status.firewalld_running);
        assert!(!status.firewalld_ok);
        assert_eq!(status.open_ports, vec![47890, 47891, 47892]);
        assert_eq!(status.missing_rules.len(), 4);
        assert!(status
            .one_click_command
            .contains("--zone=FedoraWorkstation --permanent --add-port=47893/tcp"));
        assert!(status
            .one_click_command
            .ends_with("sudo firewall-cmd --reload"));

        // When `roasd` firewalld service is enabled, all required ports are considered open.
        let svc_status = evaluate_firewalld_status(
            true,
            Some("FedoraWorkstation".into()),
            "",
            "ssh mdns roasd",
        );
        assert!(svc_status.firewalld_ok);
        assert!(svc_status.roasd_service_enabled);
        assert!(svc_status.missing_rules.is_empty());
        assert_eq!(svc_status.open_ports.len(), 7);
    }

    #[tokio::test]
    async fn qr_payload_signature_and_expiry_verification() {
        let host_id = DeviceIdentity::generate();
        let store_path = temp_store_path("qr_expiry");
        let module = SecurityDiagnosticsModule::with_store_path(host_id.clone(), store_path.clone());
        let host_dev = make_device_with_identity("fedora-1", "Fedora", &host_id);

        let signed = module
            .generate_pairing_qr(&host_dev, Some(vec!["192.168.1.42".into()]), 60)
            .await
            .expect("generate signed QR");

        assert!(signed.qr_uri.starts_with("roasd://pair?data="));
        assert_eq!(signed.payload.port, ports::CONTROL_TLS_TCP);

        // Valid right now.
        assert_eq!(verify_signed_qr(&signed, Utc::now()), Ok(()));

        // Expired 5 minutes in the future.
        let future = Utc::now() + ChronoDuration::from_std(StdDuration::from_secs(300)).unwrap();
        assert_eq!(verify_signed_qr(&signed, future), Err(PairingError::Expired));

        // Tampered payload fails Ed25519 verification.
        let mut tampered = signed.clone();
        tampered.payload.port = 9999;
        assert_eq!(
            verify_signed_qr(&tampered, Utc::now()),
            Err(PairingError::InvalidSignature)
        );

        let _ = std::fs::remove_file(store_path);
    }

    #[tokio::test]
    async fn ed25519_pair_request_and_response_flow_persists_trusted_peer() {
        let host_identity = DeviceIdentity::generate();
        let phone_identity = DeviceIdentity::generate();
        let store_path = temp_store_path("pair_flow");

        let module =
            SecurityDiagnosticsModule::with_store_path(host_identity.clone(), store_path.clone());

        let host_dev = make_device_with_identity("fedora-host", "Fedora KDE", &host_identity);
        let phone_dev = make_device_with_identity("s24-fe", "Galaxy S24 FE", &phone_identity);

        let (outbound_tx, _outbound_rx) = broadcast::channel(16);
        let (event_tx, _event_rx) = broadcast::channel(16);
        let ctx = ModuleContext {
            local_device: host_dev.clone(),
            outbound_tx,
            event_tx,
        };

        // 1. Host generates signed QR pairing session.
        let qr = module
            .generate_pairing_qr(&host_dev, Some(vec!["192.168.1.10".into()]), 120)
            .await
            .expect("generate QR");
        let nonce = qr.payload.pairing_nonce.clone();

        // 2. Tampered PairRequest must be rejected.
        let bad_req = Envelope::new(
            ModuleId::M20SecurityDiagnostics,
            phone_dev.device_id.clone(),
            Payload::PairRequest {
                device: phone_dev.clone(),
                nonce: nonce.clone(),
                signature_b64: B64.encode([0u8; 64]),
            },
        );
        let bad_reply = module
            .handle_envelope(&bad_req, &ctx)
            .await
            .expect("handle bad pair request")
            .expect("pair response");
        match bad_reply.payload {
            Payload::PairResponse { accepted, .. } => assert!(!accepted),
            other => panic!("expected PairResponse, got {other:?}"),
        }

        // 3. Valid Ed25519-signed PairRequest succeeds and saves trusted peer.
        let req_msg = build_pair_request_message(&phone_dev, &nonce);
        let req_sig = phone_identity.sign_b64(&req_msg);
        assert_eq!(verify_pair_request(&phone_dev, &nonce, &req_sig), Ok(()));

        let good_req = Envelope::new(
            ModuleId::M20SecurityDiagnostics,
            phone_dev.device_id.clone(),
            Payload::PairRequest {
                device: phone_dev.clone(),
                nonce: nonce.clone(),
                signature_b64: req_sig,
            },
        );
        let good_reply = module
            .handle_envelope(&good_req, &ctx)
            .await
            .expect("handle valid pair request")
            .expect("pair response");

        match good_reply.payload {
            Payload::PairResponse {
                accepted,
                device,
                signature_b64,
            } => {
                assert!(accepted);
                assert_eq!(
                    verify_pair_response(
                        accepted,
                        &device,
                        &phone_dev.device_id,
                        &nonce,
                        &signature_b64
                    ),
                    Ok(())
                );
            }
            other => panic!("expected PairResponse, got {other:?}"),
        }

        // 4. Verify peer persisted to JSON store on disk.
        let reloaded = TrustedPeerStore::load(store_path.clone()).expect("reload store");
        assert!(reloaded.is_trusted(&phone_dev.device_id, &phone_dev.public_key_b64));

        // 5. Revoke peer via UI action and verify removal.
        let revoke_res = module
            .handle_ui_action("revoke_peer", json!({ "device_id": "s24-fe" }), &ctx)
            .await
            .expect("revoke_peer");
        assert_eq!(revoke_res["revoked"], json!(true));
        assert!(module.trusted_peers().await.is_empty());

        let _ = std::fs::remove_file(store_path);
    }
}
