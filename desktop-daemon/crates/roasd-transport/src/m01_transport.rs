//! Module 01: Multi-Transport Manager with automatic failover priority:
//! 1. Wi-Fi LAN (UDP discovery on port 47890 + TCP frame channel on port 47891)
//! 2. USB-ADB (`adb reverse tcp:47891 tcp:47891` wired fallback)
//! 3. Bluetooth RFCOMM / BLE (BlueZ-ready abstraction layer)

use std::collections::{HashMap, VecDeque};
use std::net::SocketAddr;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use bytes::Bytes;
use chrono::{DateTime, Utc};
use roasd_proto::{
    ports, DaemonEvent, DeviceInfo, Envelope, Frame, FrameKind, ModuleContext, ModuleId,
    ModuleState, ModuleStatus, Payload, ProtoError, ProtoResult, RoasdModule, TransportKind,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::process::Command;
use tokio::sync::{broadcast, watch, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

/// Discovery magic header carried inside UDP broadcast beacons on port 47890.
pub const DISCOVERY_MAGIC: &str = "ROASD_DISCOVERY_V1";

/// Serial Port Profile / Nordic UART compatible UUID reserved for Roasd Bluetooth RFCOMM/BLE.
pub const ROASD_RFCOMM_SERVICE_UUID: &str = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";

/// UDP LAN discovery beacon broadcast on port 47890.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveryBeacon {
    pub magic: String,
    pub device: DeviceInfo,
    pub control_port: u16,
    pub sent_unix_ms: i64,
}

impl DiscoveryBeacon {
    pub fn new(device: DeviceInfo) -> Self {
        Self {
            magic: DISCOVERY_MAGIC.to_string(),
            device,
            control_port: ports::CONTROL_TLS_TCP,
            sent_unix_ms: Utc::now().timestamp_millis(),
        }
    }

    pub fn encode_bytes(&self) -> ProtoResult<Bytes> {
        let data = serde_json::to_vec(self)?;
        Ok(Bytes::from(data))
    }

    pub fn decode_bytes(raw: &[u8]) -> Option<Self> {
        let beacon: Self = serde_json::from_slice(raw).ok()?;
        if beacon.magic == DISCOVERY_MAGIC {
            Some(beacon)
        } else {
            None
        }
    }
}

/// Per-transport health state tracked by the failover state machine.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransportHealth {
    pub available: bool,
    pub consecutive_failures: u32,
    pub last_rtt_ms: Option<f32>,
    pub last_checked: Option<DateTime<Utc>>,
    pub detail: String,
}

impl TransportHealth {
    pub fn new(available: bool, detail: impl Into<String>) -> Self {
        Self {
            available,
            consecutive_failures: 0,
            last_rtt_ms: None,
            last_checked: None,
            detail: detail.into(),
        }
    }
}

/// Priority and threshold configuration governing automatic transport failover and failback.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransportFailoverPolicy {
    pub priority: Vec<TransportKind>,
    pub max_consecutive_failures: u32,
    pub max_rtt_ms: f32,
    pub heartbeat_interval_secs: u64,
    pub auto_failover: bool,
    pub allow_failback: bool,
}

impl Default for TransportFailoverPolicy {
    fn default() -> Self {
        Self {
            priority: vec![
                TransportKind::WifiLan,
                TransportKind::UsbAdb,
                TransportKind::BluetoothRfcomm,
                TransportKind::BluetoothBle,
            ],
            max_consecutive_failures: 3,
            max_rtt_ms: 250.0,
            heartbeat_interval_secs: 5,
            auto_failover: true,
            allow_failback: true,
        }
    }
}

impl TransportFailoverPolicy {
    /// Returns true if a transport satisfies availability, failure-count, and latency budgets.
    pub fn is_healthy(&self, health: &TransportHealth) -> bool {
        if !health.available || health.consecutive_failures >= self.max_consecutive_failures {
            return false;
        }
        if let Some(rtt) = health.last_rtt_ms {
            if rtt > self.max_rtt_ms {
                return false;
            }
        }
        true
    }

    /// Evaluates whether the manager should switch away from `current` based on `health`.
    /// Returns `Some(target)` when a failover or failback switch should occur.
    pub fn select_best_transport(
        &self,
        current: TransportKind,
        health: &HashMap<TransportKind, TransportHealth>,
    ) -> Option<TransportKind> {
        let current_healthy = health
            .get(&current)
            .map(|h| self.is_healthy(h))
            .unwrap_or(false);

        let current_rank = self
            .priority
            .iter()
            .position(|t| *t == current)
            .unwrap_or(usize::MAX);

        if current_healthy {
            if self.allow_failback {
                for (idx, candidate) in self.priority.iter().enumerate() {
                    if idx >= current_rank {
                        break;
                    }
                    if let Some(h) = health.get(candidate) {
                        if self.is_healthy(h) && h.consecutive_failures == 0 {
                            return Some(*candidate);
                        }
                    }
                }
            }
            return None;
        }

        // Current transport is unhealthy: prefer highest-priority strictly healthy transport.
        for candidate in &self.priority {
            if *candidate == current {
                continue;
            }
            if let Some(h) = health.get(candidate) {
                if self.is_healthy(h) {
                    return Some(*candidate);
                }
            }
        }

        // Degraded fallback: pick any available transport even if RTT exceeds the ideal threshold.
        for candidate in &self.priority {
            if *candidate == current {
                continue;
            }
            if let Some(h) = health.get(candidate) {
                if h.available {
                    return Some(*candidate);
                }
            }
        }

        None
    }
}

/// Real-time link quality metrics derived from Ping/Pong heartbeats.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LinkMetrics {
    pub rtt_ms: f32,
    pub min_rtt_ms: f32,
    pub max_rtt_ms: f32,
    pub jitter_ms: f32,
    pub packet_loss_percent: f32,
    pub bandwidth_mbps: f32,
    pub pings_sent: u64,
    pub pongs_received: u64,
    pub last_pong_at: Option<DateTime<Utc>>,
}

impl Default for LinkMetrics {
    fn default() -> Self {
        Self {
            rtt_ms: 0.0,
            min_rtt_ms: 0.0,
            max_rtt_ms: 0.0,
            jitter_ms: 0.0,
            packet_loss_percent: 0.0,
            bandwidth_mbps: 0.0,
            pings_sent: 0,
            pongs_received: 0,
            last_pong_at: None,
        }
    }
}

/// Stateful Ping/Pong RTT & RFC 3550 smoothed jitter tracker.
#[derive(Debug, Clone, Default)]
pub struct HeartbeatTracker {
    next_seq: u64,
    pending: VecDeque<(u64, i64)>,
    last_rtt_ms: Option<f32>,
    smoothed_rtt_ms: f32,
    min_rtt_ms: Option<f32>,
    max_rtt_ms: Option<f32>,
    jitter_ms: f32,
    pings_sent: u64,
    pongs_received: u64,
    missed_since_last_pong: u32,
    last_pong_at: Option<DateTime<Utc>>,
    bandwidth_mbps: f32,
}

impl HeartbeatTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// Generates the next Ping sequence number and timestamp.
    pub fn next_ping(&mut self, now_unix_ms: i64) -> (u64, i64) {
        self.next_seq = self.next_seq.wrapping_add(1).max(1);
        let seq = self.next_seq;
        if self.pending.len() >= 64 {
            self.pending.pop_front();
        }
        self.pending.push_back((seq, now_unix_ms));
        self.pings_sent += 1;
        (seq, now_unix_ms)
    }

    /// Records a Pong reply and updates RTT, min/max, and RFC 3550 jitter.
    pub fn record_pong(&mut self, seq: u64, sent_unix_ms: i64, now_unix_ms: i64) -> f32 {
        let mut effective_sent = sent_unix_ms;
        if let Some(pos) = self.pending.iter().position(|(s, _)| *s == seq) {
            if let Some((_, original_ts)) = self.pending.remove(pos) {
                effective_sent = original_ts;
            }
        }

        let sample_rtt = (now_unix_ms - effective_sent).max(0) as f32;

        if let Some(prev_rtt) = self.last_rtt_ms {
            let delta = (sample_rtt - prev_rtt).abs();
            self.jitter_ms += (delta - self.jitter_ms) / 16.0;
        }

        self.smoothed_rtt_ms = if self.pongs_received == 0 {
            sample_rtt
        } else {
            0.7 * self.smoothed_rtt_ms + 0.3 * sample_rtt
        };

        self.min_rtt_ms = Some(match self.min_rtt_ms {
            Some(min) => min.min(sample_rtt),
            None => sample_rtt,
        });
        self.max_rtt_ms = Some(match self.max_rtt_ms {
            Some(max) => max.max(sample_rtt),
            None => sample_rtt,
        });

        self.last_rtt_ms = Some(sample_rtt);
        self.pongs_received += 1;
        self.missed_since_last_pong = 0;
        self.last_pong_at = Some(Utc::now());

        sample_rtt
    }

    pub fn record_missed_heartbeat(&mut self) -> u32 {
        self.missed_since_last_pong = self.missed_since_last_pong.saturating_add(1);
        self.missed_since_last_pong
    }

    pub fn set_bandwidth_mbps(&mut self, mbps: f32) {
        self.bandwidth_mbps = mbps.max(0.0);
    }

    pub fn metrics(&self) -> LinkMetrics {
        let loss_pct = if self.pings_sent > 0 {
            let lost = self.pings_sent.saturating_sub(self.pongs_received);
            ((lost as f32) / (self.pings_sent as f32)) * 100.0
        } else {
            0.0
        };

        LinkMetrics {
            rtt_ms: self.smoothed_rtt_ms,
            min_rtt_ms: self.min_rtt_ms.unwrap_or(0.0),
            max_rtt_ms: self.max_rtt_ms.unwrap_or(0.0),
            jitter_ms: self.jitter_ms,
            packet_loss_percent: loss_pct,
            bandwidth_mbps: self.bandwidth_mbps,
            pings_sent: self.pings_sent,
            pongs_received: self.pongs_received,
            last_pong_at: self.last_pong_at,
        }
    }
}

/// Discovered or connected remote peer entry in the M01 peer registry.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PeerRecord {
    pub device: DeviceInfo,
    pub addresses: Vec<String>,
    pub control_port: u16,
    pub transport: TransportKind,
    pub last_seen: DateTime<Utc>,
    pub connected: bool,
    pub rtt_ms: Option<f32>,
}

/// Result returned by USB-ADB reverse port forwarding setup.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AdbReverseResult {
    pub success: bool,
    pub devices: Vec<String>,
    pub reversed_ports: Vec<u16>,
    pub message: String,
}

/// Discovered Bluetooth RFCOMM/BLE peer metadata.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct BluetoothPeer {
    pub address: String,
    pub name: Option<String>,
    pub rssi: Option<i16>,
    pub supports_rfcomm: bool,
    pub supports_ble: bool,
    pub service_uuid: Option<String>,
}

/// Abstraction layer for Bluetooth RFCOMM/BLE transport ready for Linux BlueZ integration.
#[async_trait]
pub trait BluetoothBackend: Send + Sync {
    async fn is_adapter_powered(&self) -> bool;
    async fn scan_peers(&self) -> Vec<BluetoothPeer>;
    async fn open_rfcomm_channel(&self, mac_addr: &str, channel: u8) -> ProtoResult<String>;
    async fn ble_rssi(&self, mac_addr: &str) -> Option<i16>;
}

async fn run_cli_output(
    program: &str,
    args: &[&str],
    timeout_ms: u64,
) -> Option<std::process::Output> {
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    match tokio::time::timeout(Duration::from_millis(timeout_ms), cmd.output()).await {
        Ok(Ok(out)) => Some(out),
        _ => None,
    }
}

/// BlueZ CLI-backed implementation that safely probes `bluetoothctl` on Fedora Linux.
#[derive(Debug, Default)]
pub struct BluezCliBackend;

#[async_trait]
impl BluetoothBackend for BluezCliBackend {
    async fn is_adapter_powered(&self) -> bool {
        match run_cli_output("bluetoothctl", &["show"], 2500).await {
            Some(out) if out.status.success() => {
                let text = String::from_utf8_lossy(&out.stdout);
                text.lines()
                    .any(|line| line.trim().eq_ignore_ascii_case("Powered: yes"))
            }
            _ => false,
        }
    }

    async fn scan_peers(&self) -> Vec<BluetoothPeer> {
        match run_cli_output("bluetoothctl", &["devices"], 2500).await {
            Some(out) if out.status.success() => {
                let text = String::from_utf8_lossy(&out.stdout);
                parse_bluetoothctl_devices(&text)
            }
            _ => Vec::new(),
        }
    }

    async fn open_rfcomm_channel(&self, mac_addr: &str, channel: u8) -> ProtoResult<String> {
        if mac_addr.trim().is_empty() {
            return Err(ProtoError::Module(
                "Bluetooth MAC address cannot be empty".into(),
            ));
        }
        // Returns BlueZ RFCOMM endpoint descriptor; actual socket binding can be handled via bluez/rfcomm.
        Ok(format!(
            "rfcomm://{mac_addr}:{channel}?uuid={ROASD_RFCOMM_SERVICE_UUID}"
        ))
    }

    async fn ble_rssi(&self, mac_addr: &str) -> Option<i16> {
        let out = run_cli_output("bluetoothctl", &["info", mac_addr], 2500).await?;
        if !out.status.success() {
            return None;
        }
        let text = String::from_utf8_lossy(&out.stdout);
        parse_bluetoothctl_rssi(&text)
    }
}

/// Parses `bluetoothctl devices` lines (`Device AA:BB:CC:DD:EE:FF Galaxy S24 FE`).
pub fn parse_bluetoothctl_devices(output: &str) -> Vec<BluetoothPeer> {
    let mut peers = Vec::new();
    for line in output.lines() {
        let trimmed = line.trim();
        let Some(rest) = trimmed.strip_prefix("Device ") else {
            continue;
        };
        let mut parts = rest.splitn(2, ' ');
        let Some(addr) = parts.next().filter(|s| s.contains(':')) else {
            continue;
        };
        let name = parts
            .next()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string);
        peers.push(BluetoothPeer {
            address: addr.to_string(),
            name,
            rssi: None,
            supports_rfcomm: true,
            supports_ble: true,
            service_uuid: Some(ROASD_RFCOMM_SERVICE_UUID.to_string()),
        });
    }
    peers
}

/// Parses `RSSI: -58` or `RSSI: 0xffffffc6 (-58)` from `bluetoothctl info <MAC>`.
pub fn parse_bluetoothctl_rssi(output: &str) -> Option<i16> {
    for line in output.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("RSSI:") {
            let val = rest.trim();
            if let Some(start) = val.find('(') {
                if let Some(end) = val[start + 1..].find(')') {
                    if let Ok(parsed) = val[start + 1..start + 1 + end].trim().parse::<i16>() {
                        return Some(parsed);
                    }
                }
            }
            if let Ok(parsed) = val.parse::<i16>() {
                return Some(parsed);
            }
        }
    }
    None
}

/// Parses `adb devices` output into a list of online Android serial identifiers.
pub fn parse_adb_devices(output: &str) -> Vec<String> {
    let mut serials = Vec::new();
    for line in output.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with("List of devices") || trimmed.starts_with('*')
        {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        if let (Some(serial), Some(status)) = (parts.next(), parts.next()) {
            if status == "device" {
                serials.push(serial.to_string());
            }
        }
    }
    serials
}

/// Probes connected ADB devices via `adb devices`.
pub async fn probe_adb_devices() -> Vec<String> {
    match run_cli_output("adb", &["devices"], 2500).await {
        Some(out) if out.status.success() => {
            parse_adb_devices(&String::from_utf8_lossy(&out.stdout))
        }
        _ => Vec::new(),
    }
}

/// Configures `adb reverse tcp:<port> tcp:<port>` for the given ports (defaults to port 47891).
pub async fn setup_adb_reverse(target_ports: &[u16]) -> AdbReverseResult {
    let ports_to_bind: Vec<u16> = if target_ports.is_empty() {
        vec![ports::CONTROL_TLS_TCP]
    } else {
        target_ports.to_vec()
    };

    let devices = probe_adb_devices().await;
    if devices.is_empty() {
        return AdbReverseResult {
            success: false,
            devices,
            reversed_ports: Vec::new(),
            message: "Yetkili USB-ADB cihazı bulunamadı".into(),
        };
    }

    let mut reversed = Vec::new();
    let mut errors = Vec::new();
    for port in &ports_to_bind {
        let spec = format!("tcp:{port}");
        match run_cli_output("adb", &["reverse", &spec, &spec], 3000).await {
            Some(out) if out.status.success() => {
                reversed.push(*port);
            }
            Some(out) => {
                let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
                errors.push(format!("port {port}: {stderr}"));
            }
            None => {
                errors.push(format!("port {port}: adb zaman aşımı veya erişilemiyor"));
            }
        }
    }

    let success = !reversed.is_empty() && errors.is_empty();
    let message = if success {
        format!(
            "USB bağlantısı {} cihaz için etkinleştirildi",
            devices.len()
        )
    } else {
        format!("USB yönlendirmesi kısmen başarısız: {}", errors.join("; "))
    };

    AdbReverseResult {
        success,
        devices,
        reversed_ports: reversed,
        message,
    }
}

/// Point-in-time snapshot of M01 multi-transport state exposed to UI and M20 diagnostics.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransportSnapshot {
    pub active_transport: TransportKind,
    pub state: ModuleState,
    pub policy: TransportFailoverPolicy,
    pub health: HashMap<TransportKind, TransportHealth>,
    pub metrics: LinkMetrics,
    pub peers: Vec<PeerRecord>,
}

struct TransportState {
    module_state: ModuleState,
    enabled: bool,
    active_transport: TransportKind,
    policy: TransportFailoverPolicy,
    health: HashMap<TransportKind, TransportHealth>,
    heartbeat: HeartbeatTracker,
    peers: HashMap<String, PeerRecord>,
    active_peer_id: Option<String>,
    next_conn_id: u64,
    peer_conn_ids: HashMap<String, u64>,
    shutdown_tx: Option<watch::Sender<bool>>,
    tasks: Vec<JoinHandle<()>>,
}

impl TransportState {
    fn new(policy: TransportFailoverPolicy) -> Self {
        let mut health = HashMap::new();
        health.insert(
            TransportKind::WifiLan,
            TransportHealth::new(true, "Yerel Wi-Fi ağı hazır"),
        );
        health.insert(
            TransportKind::UsbAdb,
            TransportHealth::new(false, "USB kablosu beklemede"),
        );
        health.insert(
            TransportKind::BluetoothRfcomm,
            TransportHealth::new(false, "Bluetooth RFCOMM beklemede"),
        );
        health.insert(
            TransportKind::BluetoothBle,
            TransportHealth::new(false, "Bluetooth BLE beklemede"),
        );

        let initial = policy
            .priority
            .first()
            .copied()
            .unwrap_or(TransportKind::WifiLan);

        Self {
            module_state: ModuleState::Inactive,
            enabled: true,
            active_transport: initial,
            policy,
            health,
            heartbeat: HeartbeatTracker::new(),
            peers: HashMap::new(),
            active_peer_id: None,
            next_conn_id: 0,
            peer_conn_ids: HashMap::new(),
            shutdown_tx: None,
            tasks: Vec::new(),
        }
    }

    fn snapshot(&self) -> TransportSnapshot {
        TransportSnapshot {
            active_transport: self.active_transport,
            state: self.module_state,
            policy: self.policy.clone(),
            health: self.health.clone(),
            metrics: self.heartbeat.metrics(),
            peers: self.peers.values().cloned().collect(),
        }
    }

    fn upsert_peer(
        &mut self,
        device: DeviceInfo,
        addr: Option<String>,
        control_port: u16,
        transport: TransportKind,
        connected: bool,
    ) {
        let now = Utc::now();
        let entry = self
            .peers
            .entry(device.device_id.clone())
            .or_insert_with(|| PeerRecord {
                device: device.clone(),
                addresses: Vec::new(),
                control_port,
                transport,
                last_seen: now,
                connected,
                rtt_ms: None,
            });
        entry.device = device;
        entry.control_port = control_port;
        entry.transport = transport;
        entry.last_seen = now;
        if connected {
            entry.connected = true;
            self.active_peer_id = Some(entry.device.device_id.clone());
        }
        if let Some(ip) = addr {
            if !entry.addresses.contains(&ip) {
                entry.addresses.push(ip);
            }
        }
    }

    fn mark_peer_connected(
        &mut self,
        device: DeviceInfo,
        addr: Option<String>,
        control_port: u16,
        transport: TransportKind,
    ) -> u64 {
        self.next_conn_id = self.next_conn_id.wrapping_add(1).max(1);
        let conn_id = self.next_conn_id;
        let peer_id = device.device_id.clone();
        self.peer_conn_ids.insert(peer_id, conn_id);
        self.upsert_peer(device, addr, control_port, transport, true);
        self.active_transport = transport;
        if let Some(h) = self.health.get_mut(&transport) {
            h.available = true;
            h.consecutive_failures = 0;
            h.last_checked = Some(Utc::now());
            h.detail = format!("{} bağlı", transport_label_tr(transport));
        }
        conn_id
    }

    fn mark_peer_disconnected(
        &mut self,
        peer_id: &str,
        conn_id: u64,
    ) -> Option<(TransportKind, Option<String>, f32)> {
        if self.peer_conn_ids.get(peer_id) != Some(&conn_id) {
            // A newer socket for this same peer already superseded this connection.
            return None;
        }
        self.peer_conn_ids.remove(peer_id);
        if let Some(peer) = self.peers.get_mut(peer_id) {
            peer.connected = false;
        }
        if self.active_peer_id.as_deref() == Some(peer_id) {
            self.active_peer_id = self
                .peers
                .values()
                .find(|p| p.connected)
                .map(|p| p.device.device_id.clone());
        }
        if let Some(active_id) = &self.active_peer_id {
            if let Some(peer) = self.peers.get(active_id) {
                self.active_transport = peer.transport;
            }
        }
        Some((
            self.active_transport,
            self.active_peer_id.clone(),
            self.heartbeat.metrics().rtt_ms,
        ))
    }

    fn connected_peer_info(&self) -> Option<DeviceInfo> {
        if let Some(ref active_id) = self.active_peer_id {
            if let Some(peer) = self.peers.get(active_id) {
                if peer.connected {
                    return Some(peer.device.clone());
                }
            }
        }
        self.peers
            .values()
            .find(|p| p.connected)
            .map(|p| p.device.clone())
    }

    /// Evaluates failover policy and switches `active_transport` if warranted.
    /// Returns `Some(new_transport)` when a switch occurred.
    fn evaluate_failover(&mut self) -> Option<TransportKind> {
        if !self.policy.auto_failover {
            return None;
        }
        if let Some(next) = self
            .policy
            .select_best_transport(self.active_transport, &self.health)
        {
            self.active_transport = next;
            return Some(next);
        }
        None
    }
}

/// Module 01: Multi-Transport manager implementing `RoasdModule`.
pub struct MultiTransportModule {
    state: Arc<RwLock<TransportState>>,
    bluetooth: Arc<dyn BluetoothBackend>,
}

impl Default for MultiTransportModule {
    fn default() -> Self {
        Self::new()
    }
}

impl MultiTransportModule {
    pub fn new() -> Self {
        Self::with_policy_and_bluetooth(
            TransportFailoverPolicy::default(),
            Arc::new(BluezCliBackend),
        )
    }

    pub fn with_policy(policy: TransportFailoverPolicy) -> Self {
        Self::with_policy_and_bluetooth(policy, Arc::new(BluezCliBackend))
    }

    pub fn with_policy_and_bluetooth(
        policy: TransportFailoverPolicy,
        bluetooth: Arc<dyn BluetoothBackend>,
    ) -> Self {
        Self {
            state: Arc::new(RwLock::new(TransportState::new(policy))),
            bluetooth,
        }
    }

    /// Returns a current snapshot of active transport, health, peers, and RTT/jitter metrics.
    pub async fn snapshot(&self) -> TransportSnapshot {
        self.state.read().await.snapshot()
    }

    /// Returns the currently connected peer's `DeviceInfo`, if any peer is live.
    pub async fn connected_peer_info(&self) -> Option<DeviceInfo> {
        self.state.read().await.connected_peer_info()
    }

    /// Returns the currently active transport kind and link metrics (used by M20 diagnostics).
    pub async fn link_snapshot(&self) -> (TransportKind, LinkMetrics) {
        let guard = self.state.read().await;
        (guard.active_transport, guard.heartbeat.metrics())
    }

    /// Updates a specific transport's health status and runs automatic failover evaluation.
    pub async fn update_transport_health(
        &self,
        transport: TransportKind,
        available: bool,
        rtt_ms: Option<f32>,
        detail: impl Into<String>,
        event_tx: Option<&broadcast::Sender<DaemonEvent>>,
    ) -> Option<TransportKind> {
        let switched = {
            let mut guard = self.state.write().await;
            let entry = guard
                .health
                .entry(transport)
                .or_insert_with(|| TransportHealth::new(available, ""));
            entry.available = available;
            entry.last_rtt_ms = rtt_ms;
            entry.last_checked = Some(Utc::now());
            entry.detail = detail.into();
            if available {
                entry.consecutive_failures = 0;
            } else {
                entry.consecutive_failures = entry.consecutive_failures.saturating_add(1);
            }
            let switched = guard.evaluate_failover();
            let peer_id = guard.active_peer_id.clone();
            let latency = guard.heartbeat.metrics().rtt_ms;
            (switched, peer_id, latency)
        };

        if let (Some(new_transport), peer_id, latency) = switched {
            info!(?new_transport, "M01 automatic transport failover triggered");
            if let Some(tx) = event_tx {
                let _ = tx.send(DaemonEvent::TransportChanged {
                    transport: new_transport,
                    peer_id,
                    latency_ms: latency,
                });
            }
            return Some(new_transport);
        }
        None
    }

    /// Broadcasts a single UDP discovery beacon on port 47890.
    pub async fn broadcast_discovery_once(&self, local_device: &DeviceInfo) -> ProtoResult<()> {
        let beacon = DiscoveryBeacon::new(local_device.clone());
        let bytes = beacon.encode_bytes()?;
        let socket = UdpSocket::bind("0.0.0.0:0").await?;
        socket.set_broadcast(true)?;
        let target: SocketAddr = format!("255.255.255.255:{}", ports::DISCOVERY_UDP)
            .parse()
            .map_err(|e| ProtoError::Module(format!("invalid broadcast address: {e}")))?;
        socket.send_to(&bytes, target).await?;
        Ok(())
    }

    async fn switch_transport_internal(
        &self,
        target: TransportKind,
        reason: String,
        ctx: &ModuleContext,
    ) -> (bool, String, TransportSnapshot) {
        let (switched, msg, peer_id, latency, snap) = {
            let mut guard = self.state.write().await;
            let verified = match target {
                TransportKind::WifiLan => true,
                TransportKind::UsbAdb
                | TransportKind::BluetoothRfcomm
                | TransportKind::BluetoothBle => guard
                    .health
                    .get(&target)
                    .map(|h| h.available)
                    .unwrap_or(false),
            };

            if !verified {
                let detail = guard
                    .health
                    .get(&target)
                    .map(|h| h.detail.clone())
                    .filter(|d| !d.is_empty())
                    .unwrap_or_else(|| {
                        format!("{} bağlantısı doğrulanamadı", transport_label_tr(target))
                    });
                return (false, detail, guard.snapshot());
            }

            guard.active_transport = target;
            if let Some(h) = guard.health.get_mut(&target) {
                h.last_checked = Some(Utc::now());
                h.detail = format!("Aktif ({reason})");
            }
            let peer_id = guard.active_peer_id.clone();
            let latency = guard.heartbeat.metrics().rtt_ms;
            (
                true,
                format!("{} etkinleştirildi", transport_label_tr(target)),
                peer_id,
                latency,
                guard.snapshot(),
            )
        };

        if switched {
            let _ = ctx.event_tx.send(DaemonEvent::TransportChanged {
                transport: target,
                peer_id,
                latency_ms: latency,
            });

            let env = Envelope::new(
                ModuleId::M01MultiTransport,
                ctx.local_device.device_id.clone(),
                Payload::TransportSwitchRequest {
                    preferred: target,
                    reason,
                },
            );
            let _ = ctx.outbound_tx.send(env);
        }

        (switched, msg, snap)
    }
}

#[async_trait]
impl RoasdModule for MultiTransportModule {
    fn id(&self) -> ModuleId {
        ModuleId::M01MultiTransport
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        {
            let mut guard = self.state.write().await;
            if let Some(prev_tx) = guard.shutdown_tx.take() {
                let _ = prev_tx.send(true);
            }
            for handle in guard.tasks.drain(..) {
                handle.abort();
            }
            guard.shutdown_tx = Some(shutdown_tx);
            guard.module_state = ModuleState::Ready;
        }

        // 1. Spawn UDP discovery listener/broadcaster on port 47890.
        let udp_state = Arc::clone(&self.state);
        let udp_ctx = ctx.clone();
        let udp_shutdown = shutdown_rx.clone();
        let udp_handle = tokio::spawn(async move {
            run_udp_discovery_loop(udp_state, udp_ctx, udp_shutdown).await;
        });

        // 2. Spawn TCP frame channel server on port 47891 (serves both Wi-Fi LAN & USB-ADB reverse).
        let tcp_state = Arc::clone(&self.state);
        let tcp_ctx = ctx.clone();
        let tcp_shutdown = shutdown_rx.clone();
        let tcp_handle = tokio::spawn(async move {
            run_tcp_server_loop(tcp_state, tcp_ctx, tcp_shutdown).await;
        });

        // 3. Spawn heartbeat ping/pong & automatic failover watchdog loop.
        let hb_state = Arc::clone(&self.state);
        let hb_bt = Arc::clone(&self.bluetooth);
        let hb_ctx = ctx.clone();
        let hb_shutdown = shutdown_rx;
        let hb_handle = tokio::spawn(async move {
            run_heartbeat_and_failover_loop(hb_state, hb_bt, hb_ctx, hb_shutdown).await;
        });

        {
            let mut guard = self.state.write().await;
            guard.tasks.push(udp_handle);
            guard.tasks.push(tcp_handle);
            guard.tasks.push(hb_handle);
            guard.module_state = ModuleState::Active;
        }

        info!(
            udp_port = ports::DISCOVERY_UDP,
            tcp_port = ports::CONTROL_TLS_TCP,
            "M01 MultiTransportModule started"
        );
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut guard = self.state.write().await;
        if let Some(tx) = guard.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        for handle in guard.tasks.drain(..) {
            handle.abort();
        }
        for peer in guard.peers.values_mut() {
            peer.connected = false;
        }
        guard.active_peer_id = None;
        guard.peer_conn_ids.clear();
        guard.module_state = ModuleState::Inactive;
        info!("MultiTransportModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::Hello(device) => {
                let mut guard = self.state.write().await;
                let active = guard.active_transport;
                guard.upsert_peer(device.clone(), None, ports::CONTROL_TLS_TCP, active, true);
                let reply = Envelope::new(
                    ModuleId::M01MultiTransport,
                    ctx.local_device.device_id.clone(),
                    Payload::Hello(ctx.local_device.clone()),
                );
                Ok(Some(reply))
            }
            Payload::Ping { seq, sent_unix_ms } => {
                let recv_unix_ms = Utc::now().timestamp_millis();
                let pong = Envelope::new(
                    ModuleId::M01MultiTransport,
                    ctx.local_device.device_id.clone(),
                    Payload::Pong {
                        seq: *seq,
                        sent_unix_ms: *sent_unix_ms,
                        recv_unix_ms,
                    },
                );
                Ok(Some(pong))
            }
            Payload::Pong {
                seq,
                sent_unix_ms,
                recv_unix_ms: _,
            } => {
                let now_ms = Utc::now().timestamp_millis();
                let switched = {
                    let mut guard = self.state.write().await;
                    let rtt = guard.heartbeat.record_pong(*seq, *sent_unix_ms, now_ms);
                    let active = guard.active_transport;
                    if let Some(h) = guard.health.get_mut(&active) {
                        h.available = true;
                        h.consecutive_failures = 0;
                        h.last_rtt_ms = Some(rtt);
                        h.last_checked = Some(Utc::now());
                    }
                    if let Some(peer) = guard.peers.get_mut(&envelope.source_device) {
                        peer.rtt_ms = Some(rtt);
                        peer.last_seen = Utc::now();
                        peer.connected = true;
                    }
                    let next = guard.evaluate_failover();
                    (next, guard.active_peer_id.clone(), rtt)
                };

                if let (Some(new_transport), peer_id, rtt) = switched {
                    let _ = ctx.event_tx.send(DaemonEvent::TransportChanged {
                        transport: new_transport,
                        peer_id,
                        latency_ms: rtt,
                    });
                }
                Ok(None)
            }
            Payload::TransportSwitchRequest { preferred, reason } => {
                info!(?preferred, %reason, "Remote peer requested transport switch");
                let _ = self
                    .switch_transport_internal(*preferred, reason.clone(), ctx)
                    .await;
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(ModuleId::M01MultiTransport)),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let guard = self.state.read().await;
        let metrics = guard.heartbeat.metrics();
        let connected_count = guard.peers.values().filter(|p| p.connected).count();
        let transport_name = transport_label_tr(guard.active_transport);
        let summary = if let Some(peer) = guard.connected_peer_info() {
            if metrics.rtt_ms > 0.0 {
                format!("{} • {} bağlı ({:.0} ms)", transport_name, peer.name, metrics.rtt_ms)
            } else {
                format!("{} • {} bağlı", transport_name, peer.name)
            }
        } else {
            format!("{} • Bağlantı bekleniyor", transport_name)
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: guard.module_state,
            enabled: guard.enabled,
            summary,
            metrics: json!({
                "active_transport": guard.active_transport,
                "rtt_ms": metrics.rtt_ms,
                "jitter_ms": metrics.jitter_ms,
                "packet_loss_percent": metrics.packet_loss_percent,
                "peer_count": guard.peers.len(),
                "connected_peers": connected_count,
                "health": guard.health,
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
            "scan" => {
                if let Err(err) = self.broadcast_discovery_once(&ctx.local_device).await {
                    warn!("UDP discovery broadcast failed during scan: {err}");
                }
                let adb_devices = probe_adb_devices().await;
                let bt_powered = self.bluetooth.is_adapter_powered().await;
                let bt_peers = if bt_powered {
                    self.bluetooth.scan_peers().await
                } else {
                    Vec::new()
                };

                {
                    let mut guard = self.state.write().await;
                    if let Some(h) = guard.health.get_mut(&TransportKind::UsbAdb) {
                        h.available = !adb_devices.is_empty();
                        h.last_checked = Some(Utc::now());
                        h.detail = if adb_devices.is_empty() {
                            "No USB-ADB device connected".into()
                        } else {
                            format!("Detected {} USB-ADB device(s)", adb_devices.len())
                        };
                    }
                    if let Some(h) = guard.health.get_mut(&TransportKind::BluetoothRfcomm) {
                        h.available = bt_powered;
                        h.last_checked = Some(Utc::now());
                        h.detail = if bt_powered {
                            format!("BlueZ adapter powered ({} peer(s))", bt_peers.len())
                        } else {
                            "BlueZ adapter unavailable or powered off".into()
                        };
                    }
                    if let Some(h) = guard.health.get_mut(&TransportKind::BluetoothBle) {
                        h.available = bt_powered;
                        h.last_checked = Some(Utc::now());
                    }
                }

                let snap = self.snapshot().await;
                Ok(json!({
                    "active_transport": snap.active_transport,
                    "peers": snap.peers,
                    "adb_devices": adb_devices,
                    "bluetooth_powered": bt_powered,
                    "bluetooth_peers": bt_peers,
                }))
            }
            "switch_transport" => {
                let transport_val = params.get("transport").cloned().ok_or_else(|| {
                    ProtoError::Module("missing required `transport` field".into())
                })?;
                let target: TransportKind = serde_json::from_value(transport_val)?;
                let reason = params
                    .get("reason")
                    .and_then(|v| v.as_str())
                    .unwrap_or("manual_ui_switch")
                    .to_string();

                match target {
                    TransportKind::UsbAdb => {
                        let adb_res = setup_adb_reverse(&[ports::CONTROL_TLS_TCP]).await;
                        let mut guard = self.state.write().await;
                        if let Some(h) = guard.health.get_mut(&TransportKind::UsbAdb) {
                            h.available = adb_res.success;
                            h.consecutive_failures = if adb_res.success { 0 } else { 1 };
                            h.last_checked = Some(Utc::now());
                            h.detail = adb_res.message;
                        }
                    }
                    TransportKind::BluetoothRfcomm | TransportKind::BluetoothBle => {
                        let bt_powered = self.bluetooth.is_adapter_powered().await;
                        let bt_peers = if bt_powered {
                            self.bluetooth.scan_peers().await
                        } else {
                            Vec::new()
                        };
                        let bt_ready = bt_powered && !bt_peers.is_empty();
                        let detail = if !bt_powered {
                            "Bluetooth adaptörü kapalı veya kullanılamıyor".to_string()
                        } else if bt_peers.is_empty() {
                            "Eşleşmiş Bluetooth cihazı bulunamadı".to_string()
                        } else {
                            format!("Bluetooth hazır ({} cihaz)", bt_peers.len())
                        };
                        let mut guard = self.state.write().await;
                        if let Some(h) = guard.health.get_mut(&target) {
                            h.available = bt_ready;
                            h.consecutive_failures = if bt_ready { 0 } else { 1 };
                            h.last_checked = Some(Utc::now());
                            h.detail = detail;
                        }
                    }
                    TransportKind::WifiLan => {}
                }

                let (switched, message, snap) = self
                    .switch_transport_internal(target, reason, ctx)
                    .await;
                let mut val = serde_json::to_value(snap)?;
                if let Some(obj) = val.as_object_mut() {
                    obj.insert("success".into(), json!(switched));
                    obj.insert("switched".into(), json!(switched));
                    obj.insert("message".into(), json!(message));
                }
                Ok(val)
            }
            "adb_reverse" => {
                let extra_ports: Vec<u16> = params
                    .get("ports")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|v| v.as_u64().and_then(|p| u16::try_from(p).ok()))
                            .collect()
                    })
                    .unwrap_or_else(|| vec![ports::CONTROL_TLS_TCP]);

                let result = setup_adb_reverse(&extra_ports).await;

                {
                    let mut guard = self.state.write().await;
                    if let Some(h) = guard.health.get_mut(&TransportKind::UsbAdb) {
                        h.available = result.success;
                        h.consecutive_failures = if result.success { 0 } else { 1 };
                        h.last_checked = Some(Utc::now());
                        h.detail = result.message.clone();
                    }
                }

                let should_switch = params
                    .get("switch")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                if result.success && should_switch {
                    let _ = self
                        .switch_transport_internal(
                            TransportKind::UsbAdb,
                            "adb_reverse_ui_action".into(),
                            ctx,
                        )
                        .await;
                }

                Ok(serde_json::to_value(result)?)
            }
            "status" => {
                let snap = self.snapshot().await;
                Ok(serde_json::to_value(snap)?)
            }
            other => Err(ProtoError::Module(format!(
                "unsupported M01 UI action: {other}"
            ))),
        }
    }
}

async fn run_udp_discovery_loop(
    state: Arc<RwLock<TransportState>>,
    ctx: ModuleContext,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let bind_addr = format!("0.0.0.0:{}", ports::DISCOVERY_UDP);
    let socket = match UdpSocket::bind(&bind_addr).await {
        Ok(sock) => {
            if let Err(err) = sock.set_broadcast(true) {
                warn!("Failed to enable UDP broadcast on {bind_addr}: {err}");
            }
            sock
        }
        Err(err) => {
            warn!("Could not bind UDP discovery socket on {bind_addr}: {err}");
            let mut guard = state.write().await;
            if let Some(h) = guard.health.get_mut(&TransportKind::WifiLan) {
                h.detail = format!("UDP bind failed on {}: {err}", ports::DISCOVERY_UDP);
            }
            return;
        }
    };

    let broadcast_target = SocketAddr::from(([255, 255, 255, 255], ports::DISCOVERY_UDP));
    let mut recv_buf = vec![0u8; 4096];
    let mut announce_tick = tokio::time::interval(Duration::from_secs(3));

    loop {
        tokio::select! {
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            _ = announce_tick.tick() => {
                let beacon = DiscoveryBeacon::new(ctx.local_device.clone());
                if let Ok(payload) = beacon.encode_bytes() {
                    let _ = socket.send_to(&payload, broadcast_target).await;
                }
            }
            recv_res = socket.recv_from(&mut recv_buf) => {
                match recv_res {
                    Ok((len, src)) => {
                        if let Some(beacon) = DiscoveryBeacon::decode_bytes(&recv_buf[..len]) {
                            if beacon.device.device_id == ctx.local_device.device_id {
                                continue;
                            }
                            debug!(
                                peer = %beacon.device.name,
                                id = %beacon.device.device_id,
                                %src,
                                "Discovered Roasd peer via UDP broadcast"
                            );
                            let mut guard = state.write().await;
                            guard.upsert_peer(
                                beacon.device,
                                Some(src.ip().to_string()),
                                beacon.control_port,
                                TransportKind::WifiLan,
                                false,
                            );
                            if let Some(h) = guard.health.get_mut(&TransportKind::WifiLan) {
                                h.available = true;
                                h.last_checked = Some(Utc::now());
                            }
                        }
                    }
                    Err(err) => {
                        warn!("UDP discovery recv_from error: {err}");
                    }
                }
            }
        }
    }
}

async fn run_tcp_server_loop(
    state: Arc<RwLock<TransportState>>,
    ctx: ModuleContext,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let bind_addr = format!("0.0.0.0:{}", ports::CONTROL_TLS_TCP);
    let listener = match TcpListener::bind(&bind_addr).await {
        Ok(l) => l,
        Err(err) => {
            warn!("Could not bind TCP control channel on {bind_addr}: {err}");
            let mut guard = state.write().await;
            if let Some(h) = guard.health.get_mut(&TransportKind::WifiLan) {
                h.available = false;
                h.detail = format!("TCP bind failed on {}: {err}", ports::CONTROL_TLS_TCP);
            }
            return;
        }
    };

    loop {
        tokio::select! {
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            accept_res = listener.accept() => {
                match accept_res {
                    Ok((stream, remote_addr)) => {
                        info!(%remote_addr, "Accepted Roasd control TCP connection");
                        let conn_state = Arc::clone(&state);
                        let conn_ctx = ctx.clone();
                        let conn_shutdown = shutdown_rx.clone();
                        tokio::spawn(async move {
                            handle_tcp_connection(stream, remote_addr, conn_state, conn_ctx, conn_shutdown).await;
                        });
                    }
                    Err(err) => {
                        warn!("TCP control listener accept error: {err}");
                    }
                }
            }
        }
    }
}

async fn handle_tcp_connection(
    stream: TcpStream,
    remote_addr: SocketAddr,
    state: Arc<RwLock<TransportState>>,
    ctx: ModuleContext,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let _ = stream.set_nodelay(true);
    let (mut reader, mut writer) = stream.into_split();
    let mut outbound_rx = ctx.outbound_tx.subscribe();
    let inferred_transport = if remote_addr.ip().is_loopback() {
        TransportKind::UsbAdb
    } else {
        TransportKind::WifiLan
    };

    // Dedicated writer channel + task so `Frame::read_from(&mut reader)` is NEVER cancelled
    // mid-frame by `tokio::select!` when outbound messages (like M11 SystemStats) arrive.
    let (write_tx, mut write_rx) = tokio::sync::mpsc::channel::<Frame>(256);

    // Queue immediate Hello greeting.
    let hello = Envelope::new(
        ModuleId::M01MultiTransport,
        ctx.local_device.device_id.clone(),
        Payload::Hello(ctx.local_device.clone()),
    );
    if let Ok(frame) = Frame::from_envelope(&hello) {
        let _ = write_tx.send(frame).await;
    }

    let mut writer_shutdown = shutdown_rx.clone();
    let writer_handle = tokio::spawn(async move {
        loop {
            tokio::select! {
                res = writer_shutdown.changed() => {
                    if res.is_err() || *writer_shutdown.borrow() {
                        break;
                    }
                }
                maybe_frame = write_rx.recv() => {
                    match maybe_frame {
                        Some(frame) => {
                            if let Err(err) = frame.write_to(&mut writer).await {
                                debug!(%remote_addr, "TCP direct write failed: {err}");
                                break;
                            }
                        }
                        None => break,
                    }
                }
                out_res = outbound_rx.recv() => {
                    match out_res {
                        Ok(env) => {
                            if let Ok(frame) = Frame::from_envelope(&env) {
                                if let Err(err) = frame.write_to(&mut writer).await {
                                    debug!(%remote_addr, "TCP broadcast write failed: {err}");
                                    break;
                                }
                            }
                        }
                        Err(broadcast::error::RecvError::Lagged(skipped)) => {
                            warn!(%remote_addr, skipped, "TCP outbound stream lagged");
                        }
                        Err(broadcast::error::RecvError::Closed) => break,
                    }
                }
            }
        }
    });

    let mut connected_peer: Option<(String, u64)> = None;

    // Dedicated reader loop: only `Frame::read_from` and shutdown share this select,
    // guaranteeing cancellation-safety for all incoming frames.
    loop {
        let frame_res = tokio::select! {
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
                continue;
            }
            res = Frame::read_from(&mut reader) => res,
        };

        match frame_res {
            Ok(frame) => {
                if frame.kind == FrameKind::JsonEnvelope {
                    match frame.into_envelope() {
                        Ok(env) => {
                            let handled_inline = match &env.payload {
                                Payload::Hello(dev) => {
                                    let (conn_id, latency_ms) = {
                                        let mut guard = state.write().await;
                                        let cid = guard.mark_peer_connected(
                                            dev.clone(),
                                            Some(remote_addr.ip().to_string()),
                                            ports::CONTROL_TLS_TCP,
                                            inferred_transport,
                                        );
                                        (cid, guard.heartbeat.metrics().rtt_ms)
                                    };
                                    connected_peer = Some((dev.device_id.clone(), conn_id));
                                    let _ = ctx.event_tx.send(DaemonEvent::TransportChanged {
                                        transport: inferred_transport,
                                        peer_id: Some(dev.device_id.clone()),
                                        latency_ms,
                                    });
                                    true
                                }
                                Payload::Ping { seq, sent_unix_ms } => {
                                    let pong = Envelope::new(
                                        ModuleId::M01MultiTransport,
                                        ctx.local_device.device_id.clone(),
                                        Payload::Pong {
                                            seq: *seq,
                                            sent_unix_ms: *sent_unix_ms,
                                            recv_unix_ms: Utc::now().timestamp_millis(),
                                        },
                                    );
                                    if let Ok(pong_frame) = Frame::from_envelope(&pong) {
                                        let _ = write_tx.try_send(pong_frame);
                                    }
                                    true
                                }
                                Payload::Pong { seq, sent_unix_ms, .. } => {
                                    let now_ms = Utc::now().timestamp_millis();
                                    let mut guard = state.write().await;
                                    let rtt = guard.heartbeat.record_pong(*seq, *sent_unix_ms, now_ms);
                                    if let Some(h) = guard.health.get_mut(&inferred_transport) {
                                        h.available = true;
                                        h.consecutive_failures = 0;
                                        h.last_rtt_ms = Some(rtt);
                                        h.last_checked = Some(Utc::now());
                                    }
                                    if let Some((ref pid, _)) = connected_peer {
                                        if let Some(peer) = guard.peers.get_mut(pid) {
                                            peer.rtt_ms = Some(rtt);
                                            peer.last_seen = Utc::now();
                                        }
                                    }
                                    true
                                }
                                _ => false,
                            };
                            if !handled_inline {
                                let _ = ctx.event_tx.send(DaemonEvent::IncomingEnvelope(env));
                            }
                        }
                        Err(err) => {
                            warn!(%remote_addr, "Malformed JSON envelope: {err}");
                        }
                    }
                }
            }
            Err(err) => {
                debug!(%remote_addr, "TCP peer disconnected: {err}");
                break;
            }
        }
    }

    drop(write_tx);
    writer_handle.abort();

    if let Some((peer_id, conn_id)) = connected_peer {
        let change_evt = {
            let mut guard = state.write().await;
            guard.mark_peer_disconnected(&peer_id, conn_id)
        };
        if let Some((transport, next_peer_id, latency_ms)) = change_evt {
            let _ = ctx.event_tx.send(DaemonEvent::TransportChanged {
                transport,
                peer_id: next_peer_id,
                latency_ms,
            });
        }
    }
}

fn transport_label_tr(kind: TransportKind) -> &'static str {
    match kind {
        TransportKind::WifiLan => "Wi-Fi",
        TransportKind::UsbAdb => "USB",
        TransportKind::BluetoothRfcomm => "Bluetooth",
        TransportKind::BluetoothBle => "Bluetooth BLE",
    }
}

async fn run_heartbeat_and_failover_loop(
    state: Arc<RwLock<TransportState>>,
    bluetooth: Arc<dyn BluetoothBackend>,
    ctx: ModuleContext,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let interval_secs = {
        let guard = state.read().await;
        guard.policy.heartbeat_interval_secs.max(1)
    };
    let mut ticker = tokio::time::interval(Duration::from_secs(interval_secs));

    loop {
        tokio::select! {
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            _ = ticker.tick() => {
                let (has_connected_peer, ping_env) = {
                    let mut guard = state.write().await;
                    let connected = guard.peers.values().any(|p| p.connected);
                    if !connected {
                        (false, None)
                    } else {
                        let now_ms = Utc::now().timestamp_millis();
                        let (seq, sent_unix_ms) = guard.heartbeat.next_ping(now_ms);
                        let env = Envelope::new(
                            ModuleId::M01MultiTransport,
                            ctx.local_device.device_id.clone(),
                            Payload::Ping { seq, sent_unix_ms },
                        );
                        (true, Some(env))
                    }
                };

                if let Some(env) = ping_env {
                    let _ = ctx.outbound_tx.send(env);
                }

                if has_connected_peer {
                    let adb_online = !probe_adb_devices().await.is_empty();
                    let bt_powered = bluetooth.is_adapter_powered().await;

                    let maybe_switched = {
                        let mut guard = state.write().await;
                        if let Some(h) = guard.health.get_mut(&TransportKind::UsbAdb) {
                            h.available = adb_online;
                            h.last_checked = Some(Utc::now());
                        }
                        if let Some(h) = guard.health.get_mut(&TransportKind::BluetoothRfcomm) {
                            h.available = bt_powered;
                            h.last_checked = Some(Utc::now());
                        }
                        if let Some(h) = guard.health.get_mut(&TransportKind::BluetoothBle) {
                            h.available = bt_powered;
                            h.last_checked = Some(Utc::now());
                        }

                        // Count missed heartbeats when no recent pong has arrived.
                        let stale_threshold_secs =
                            (guard.policy.heartbeat_interval_secs as i64) * 2;
                        let stale = guard
                            .heartbeat
                            .last_pong_at
                            .map(|ts| {
                                Utc::now().signed_duration_since(ts).num_seconds()
                                    > stale_threshold_secs
                            })
                            .unwrap_or(false);

                        if stale {
                            let missed = guard.heartbeat.record_missed_heartbeat();
                            let active = guard.active_transport;
                            if let Some(h) = guard.health.get_mut(&active) {
                                h.consecutive_failures = missed;
                                h.last_checked = Some(Utc::now());
                            }
                        }

                        let switched = guard.evaluate_failover();
                        (switched, guard.active_peer_id.clone(), guard.heartbeat.metrics().rtt_ms)
                    };

                    if let (Some(new_transport), peer_id, latency_ms) = maybe_switched {
                        info!(?new_transport, "Heartbeat watchdog triggered transport failover");
                        let _ = ctx.event_tx.send(DaemonEvent::TransportChanged {
                            transport: new_transport,
                            peer_id,
                            latency_ms,
                        });
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use roasd_proto::DeviceIdentity;

    fn sample_device(id: &str, name: &str) -> DeviceInfo {
        let identity = DeviceIdentity::generate();
        DeviceInfo {
            device_id: id.to_string(),
            name: name.to_string(),
            os: "Fedora Linux 41".to_string(),
            model: "ThinkPad".to_string(),
            public_key_b64: identity.public_key_b64(),
            fingerprint: identity.fingerprint(),
            protocol_version: 1,
        }
    }

    fn base_health() -> HashMap<TransportKind, TransportHealth> {
        let mut map = HashMap::new();
        map.insert(TransportKind::WifiLan, TransportHealth::new(true, "wifi ok"));
        map.insert(TransportKind::UsbAdb, TransportHealth::new(true, "adb ok"));
        map.insert(
            TransportKind::BluetoothRfcomm,
            TransportHealth::new(true, "rfcomm ok"),
        );
        map.insert(
            TransportKind::BluetoothBle,
            TransportHealth::new(true, "ble ok"),
        );
        map
    }

    #[test]
    fn failover_priority_wifi_to_adb_to_bluetooth() {
        let policy = TransportFailoverPolicy::default();
        let mut health = base_health();

        // Healthy Wi-Fi stays on Wi-Fi.
        assert_eq!(
            policy.select_best_transport(TransportKind::WifiLan, &health),
            None
        );

        // Wi-Fi fails after 3 consecutive misses -> falls back to USB-ADB.
        health.get_mut(&TransportKind::WifiLan).unwrap().consecutive_failures = 3;
        assert_eq!(
            policy.select_best_transport(TransportKind::WifiLan, &health),
            Some(TransportKind::UsbAdb)
        );

        // USB-ADB also unavailable -> falls back to Bluetooth RFCOMM.
        health.get_mut(&TransportKind::UsbAdb).unwrap().available = false;
        assert_eq!(
            policy.select_best_transport(TransportKind::UsbAdb, &health),
            Some(TransportKind::BluetoothRfcomm)
        );

        // RFCOMM unavailable -> falls back to Bluetooth BLE.
        health
            .get_mut(&TransportKind::BluetoothRfcomm)
            .unwrap()
            .available = false;
        assert_eq!(
            policy.select_best_transport(TransportKind::BluetoothRfcomm, &health),
            Some(TransportKind::BluetoothBle)
        );
    }

    #[test]
    fn failover_triggers_on_high_rtt_and_fails_back_on_recovery() {
        let policy = TransportFailoverPolicy::default();
        let mut health = base_health();

        // High Wi-Fi latency (> 250ms) triggers switch to USB-ADB.
        health.get_mut(&TransportKind::WifiLan).unwrap().last_rtt_ms = Some(420.0);
        health.get_mut(&TransportKind::UsbAdb).unwrap().last_rtt_ms = Some(4.5);
        assert_eq!(
            policy.select_best_transport(TransportKind::WifiLan, &health),
            Some(TransportKind::UsbAdb)
        );

        // Once Wi-Fi recovers with low RTT and zero failures, failback promotes back to Wi-Fi.
        let wifi = health.get_mut(&TransportKind::WifiLan).unwrap();
        wifi.last_rtt_ms = Some(8.0);
        wifi.consecutive_failures = 0;
        assert_eq!(
            policy.select_best_transport(TransportKind::UsbAdb, &health),
            Some(TransportKind::WifiLan)
        );
    }

    #[test]
    fn heartbeat_tracker_computes_rtt_jitter_and_loss() {
        let mut tracker = HeartbeatTracker::new();

        let (seq1, ts1) = tracker.next_ping(1_000);
        let rtt1 = tracker.record_pong(seq1, ts1, 1_010);
        assert!((rtt1 - 10.0).abs() < f32::EPSILON);

        let (seq2, ts2) = tracker.next_ping(2_000);
        let rtt2 = tracker.record_pong(seq2, ts2, 2_026);
        assert!((rtt2 - 26.0).abs() < f32::EPSILON);

        // Third ping goes unanswered -> 1/3 packet loss.
        let (_seq3, _ts3) = tracker.next_ping(3_000);

        let m = tracker.metrics();
        assert_eq!(m.pings_sent, 3);
        assert_eq!(m.pongs_received, 2);
        assert!((m.min_rtt_ms - 10.0).abs() < f32::EPSILON);
        assert!((m.max_rtt_ms - 26.0).abs() < f32::EPSILON);
        assert!(m.jitter_ms > 0.0);
        assert!((m.packet_loss_percent - 33.333_336).abs() < 0.1);
    }

    #[test]
    fn discovery_beacon_roundtrip_and_magic_validation() {
        let dev = sample_device("fedora-01", "Fedora Workstation");
        let beacon = DiscoveryBeacon::new(dev);
        let encoded = beacon.encode_bytes().expect("encode beacon");
        let decoded = DiscoveryBeacon::decode_bytes(&encoded).expect("decode valid beacon");
        assert_eq!(decoded.device.device_id, "fedora-01");
        assert_eq!(decoded.control_port, ports::CONTROL_TLS_TCP);

        let bogus = br#"{"magic":"WRONG","device":{},"control_port":1,"sent_unix_ms":0}"#;
        assert!(DiscoveryBeacon::decode_bytes(bogus).is_none());
    }

    #[test]
    fn parse_adb_and_bluetoothctl_outputs() {
        let adb_out = "List of devices attached\nR5CW80ABCDE\tdevice\nemulator-5554\toffline\n";
        let serials = parse_adb_devices(adb_out);
        assert_eq!(serials, vec!["R5CW80ABCDE".to_string()]);

        let bt_out = "Device AA:BB:CC:DD:EE:FF Galaxy S24 FE\nDevice 11:22:33:44:55:66 Buds2 Pro\n";
        let peers = parse_bluetoothctl_devices(bt_out);
        assert_eq!(peers.len(), 2);
        assert_eq!(peers[0].address, "AA:BB:CC:DD:EE:FF");
        assert_eq!(peers[0].name.as_deref(), Some("Galaxy S24 FE"));

        let rssi_out = "Device AA:BB:CC:DD:EE:FF\n\tName: Galaxy S24 FE\n\tRSSI: 0xffffffc6 (-58)\n";
        assert_eq!(parse_bluetoothctl_rssi(rssi_out), Some(-58));
    }

    #[tokio::test]
    async fn m01_handles_ping_and_ui_switch_transport() {
        let module = MultiTransportModule::new();
        let (outbound_tx, mut outbound_rx) = broadcast::channel(16);
        let (event_tx, mut event_rx) = broadcast::channel(16);
        let ctx = ModuleContext {
            local_device: sample_device("fedora-host", "Fedora"),
            outbound_tx,
            event_tx,
        };

        let ping_env = Envelope::new(
            ModuleId::M01MultiTransport,
            "s24-fe",
            Payload::Ping {
                seq: 7,
                sent_unix_ms: 123_456,
            },
        );
        let resp = module
            .handle_envelope(&ping_env, &ctx)
            .await
            .expect("handle ping")
            .expect("pong reply");
        match resp.payload {
            Payload::Pong {
                seq, sent_unix_ms, ..
            } => {
                assert_eq!(seq, 7);
                assert_eq!(sent_unix_ms, 123_456);
            }
            other => panic!("expected Pong, got {other:?}"),
        }

        // Without a verified USB-ADB device, switching to usb_adb must not falsely flip active_transport.
        let unverified = module
            .handle_ui_action(
                "switch_transport",
                json!({ "transport": "usb_adb", "reason": "test_switch_unverified" }),
                &ctx,
            )
            .await
            .expect("switch_transport action");
        assert_eq!(unverified["success"], json!(false));
        assert_eq!(unverified["active_transport"], json!("wifi_lan"));

        // Switching to an available transport (wifi_lan) succeeds and emits events.
        let switched = module
            .handle_ui_action(
                "switch_transport",
                json!({ "transport": "wifi_lan", "reason": "test_switch" }),
                &ctx,
            )
            .await
            .expect("switch_transport wifi_lan");
        assert_eq!(switched["success"], json!(true));
        assert_eq!(switched["active_transport"], json!("wifi_lan"));

        let evt = event_rx.try_recv().expect("DaemonEvent::TransportChanged");
        assert!(matches!(
            evt,
            DaemonEvent::TransportChanged {
                transport: TransportKind::WifiLan,
                ..
            }
        ));

        let out = outbound_rx.try_recv().expect("outbound switch request");
        assert!(matches!(
            out.payload,
            Payload::TransportSwitchRequest {
                preferred: TransportKind::WifiLan,
                ..
            }
        ));
    }

    #[test]
    fn transport_state_reflects_wifi_vs_usb_and_clears_stale_peer_on_disconnect() {
        let mut st = TransportState::new(TransportFailoverPolicy::default());
        let phone = sample_device("s24-fe", "Galaxy S24 FE");

        // Connect over USB-ADB -> active_transport updates to UsbAdb
        let c1 = st.mark_peer_connected(
            phone.clone(),
            Some("127.0.0.1".into()),
            ports::CONTROL_TLS_TCP,
            TransportKind::UsbAdb,
        );
        assert_eq!(st.active_transport, TransportKind::UsbAdb);
        assert_eq!(st.connected_peer_info().unwrap().device_id, "s24-fe");

        // Reconnect over Wi-Fi LAN before old socket closes -> active_transport updates to WifiLan
        let c2 = st.mark_peer_connected(
            phone.clone(),
            Some("192.168.1.50".into()),
            ports::CONTROL_TLS_TCP,
            TransportKind::WifiLan,
        );
        assert_eq!(st.active_transport, TransportKind::WifiLan);

        // Old socket (c1) disconnects -> must NOT clear the active c2 connection!
        assert!(st.mark_peer_disconnected("s24-fe", c1).is_none());
        assert!(st.connected_peer_info().is_some());

        // Current socket (c2) disconnects -> cleanly clears connected peer!
        let disc = st.mark_peer_disconnected("s24-fe", c2);
        assert!(disc.is_some());
        assert!(disc.unwrap().1.is_none());
        assert!(st.connected_peer_info().is_none());
    }
}
