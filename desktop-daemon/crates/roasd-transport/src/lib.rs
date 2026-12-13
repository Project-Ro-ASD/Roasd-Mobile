//! Roasd-Mobile transport and security crate covering:
//! - Module 01 (`m01_transport`): Multi-Transport Manager (Wi-Fi LAN -> USB-ADB -> Bluetooth RFCOMM/BLE)
//! - Module 20 (`m20_security`): Fedora `firewalld` Diagnostics, QR Ed25519 Pairing & Trusted Peer Store

pub mod m01_transport;
pub mod m20_security;

pub use m01_transport::{
    parse_adb_devices, parse_bluetoothctl_devices, parse_bluetoothctl_rssi, probe_adb_devices,
    setup_adb_reverse, AdbReverseResult, BluetoothBackend, BluetoothPeer, BluezCliBackend,
    DiscoveryBeacon, HeartbeatTracker, LinkMetrics, MultiTransportModule, PeerRecord,
    TransportFailoverPolicy, TransportHealth, TransportSnapshot, DISCOVERY_MAGIC,
    ROASD_RFCOMM_SERVICE_UUID,
};
pub use m20_security::{
    build_pair_request_message, build_pair_response_message, canonical_qr_message,
    default_config_dir, detect_local_lan_ips, evaluate_firewalld_status,
    generate_firewalld_repair_commands, load_or_create_identity, parse_firewalld_ports,
    required_firewalld_rules, run_firewalld_check, verify_pair_request, verify_pair_response,
    verify_signed_qr, DiagnosticsSnapshot, FirewalldRule, FirewalldStatus, LinkTelemetrySnapshot,
    PairingError, PairingSession, SecurityDiagnosticsModule, SignedPairingQr, TrustedPeer,
    TrustedPeerStore, DEFAULT_QR_TTL_SECS,
};
