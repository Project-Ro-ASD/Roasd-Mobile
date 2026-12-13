//! Module 16: One-Click Localhost Port Tunnel.
//!
//! - Exposes any local Fedora service on `127.0.0.1:<local_port>` onto the LAN interface using
//!   `tokio::net::TcpListener` + `tokio::io::copy_bidirectional`.
//! - Generates a per-tunnel session token and preview URL (for QR code scanning on the S24 FE).
//! - Tracks active connection counts and transferred bytes with clean async shutdown.

use std::collections::HashMap;
use std::net::UdpSocket;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use roasd_proto::{
    Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError, ProtoResult,
    RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::io::copy_bidirectional;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{watch, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TunnelInfo {
    pub local_port: u16,
    pub public_port: u16,
    pub label: String,
    pub session_token: String,
    pub preview_url: String,
    pub base_url: String,
    pub lan_ip: String,
    pub active_connections: u64,
    pub bytes_transferred: u64,
    pub created_at: DateTime<Utc>,
}

struct ActiveTunnel {
    local_port: u16,
    public_port: u16,
    label: String,
    session_token: String,
    preview_url: String,
    base_url: String,
    lan_ip: String,
    created_at: DateTime<Utc>,
    active_connections: Arc<AtomicU64>,
    bytes_transferred: Arc<AtomicU64>,
    shutdown_tx: watch::Sender<bool>,
    task: JoinHandle<()>,
}

impl ActiveTunnel {
    fn info(&self) -> TunnelInfo {
        TunnelInfo {
            local_port: self.local_port,
            public_port: self.public_port,
            label: self.label.clone(),
            session_token: self.session_token.clone(),
            preview_url: self.preview_url.clone(),
            base_url: self.base_url.clone(),
            lan_ip: self.lan_ip.clone(),
            active_connections: self.active_connections.load(Ordering::Relaxed),
            bytes_transferred: self.bytes_transferred.load(Ordering::Relaxed),
            created_at: self.created_at,
        }
    }

    fn shutdown(self) {
        let _ = self.shutdown_tx.send(true);
        self.task.abort();
    }
}

struct TunnelState {
    enabled: bool,
    running: bool,
    tunnels: HashMap<u16, ActiveTunnel>,
}

impl Default for TunnelState {
    fn default() -> Self {
        Self {
            enabled: true,
            running: false,
            tunnels: HashMap::new(),
        }
    }
}

pub struct LocalhostTunnelModule {
    state: Arc<RwLock<TunnelState>>,
}

impl LocalhostTunnelModule {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(TunnelState::default())),
        }
    }

    /// Opens (or returns existing) async TCP proxy forwarding `0.0.0.0:<public>` -> `127.0.0.1:<local_port>`.
    pub async fn open_tunnel(
        &self,
        local_port: u16,
        label: String,
        bind_ip: Option<&str>,
    ) -> ProtoResult<TunnelInfo> {
        if local_port == 0 {
            return Err(ProtoError::Module("local_port must be non-zero".into()));
        }

        // Return existing active tunnel for this local_port if already open.
        {
            let st = self.state.read().await;
            if let Some(existing) = st.tunnels.get(&local_port) {
                return Ok(existing.info());
            }
        }

        let listen_host = bind_ip.unwrap_or("0.0.0.0");
        // Bind within the fixed firewalld-friendly tunnel range (47897..=47910), falling back
        // to an ephemeral port only if all 14 ports are busy.
        let mut bound_listener = None;
        for port in 47897u16..=47910u16 {
            if let Ok(l) = TcpListener::bind((listen_host, port)).await {
                bound_listener = Some(l);
                break;
            }
        }
        let listener = match bound_listener {
            Some(l) => l,
            None => TcpListener::bind((listen_host, 0u16)).await?,
        };
        let public_port = listener.local_addr()?.port();
        let lan_ip = if listen_host == "127.0.0.1" {
            "127.0.0.1".to_string()
        } else {
            detect_lan_ip()
        };
        let session_token = Uuid::new_v4().simple().to_string();
        let base_url = format!("http://{lan_ip}:{public_port}");
        let preview_url = base_url.clone();
        let display_label = if label.trim().is_empty() {
            format!("localhost:{local_port}")
        } else {
            label
        };

        let active_connections = Arc::new(AtomicU64::new(0));
        let bytes_transferred = Arc::new(AtomicU64::new(0));
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);

        let conns_clone = Arc::clone(&active_connections);
        let bytes_clone = Arc::clone(&bytes_transferred);
        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    accept_res = listener.accept() => {
                        match accept_res {
                            Ok((mut inbound, peer_addr)) => {
                                let conns = Arc::clone(&conns_clone);
                                let bytes = Arc::clone(&bytes_clone);
                                tokio::spawn(async move {
                                    conns.fetch_add(1, Ordering::Relaxed);
                                    match TcpStream::connect(("127.0.0.1", local_port)).await {
                                        Ok(mut upstream) => {
                                            match copy_bidirectional(&mut inbound, &mut upstream).await {
                                                Ok((rx, tx)) => {
                                                    bytes.fetch_add(rx + tx, Ordering::Relaxed);
                                                    debug!(peer = %peer_addr, local_port, rx, tx, "Tunnel connection closed");
                                                }
                                                Err(e) => {
                                                    debug!(peer = %peer_addr, local_port, error = %e, "Tunnel copy ended");
                                                }
                                            }
                                        }
                                        Err(e) => {
                                            warn!(local_port, error = %e, "Failed to connect to local upstream service");
                                        }
                                    }
                                    conns.fetch_sub(1, Ordering::Relaxed);
                                });
                            }
                            Err(e) => {
                                warn!(local_port, error = %e, "Tunnel listener accept error");
                                break;
                            }
                        }
                    }
                }
            }
        });

        let active = ActiveTunnel {
            local_port,
            public_port,
            label: display_label,
            session_token,
            preview_url,
            base_url,
            lan_ip,
            created_at: Utc::now(),
            active_connections,
            bytes_transferred,
            shutdown_tx,
            task,
        };
        let info = active.info();
        self.state.write().await.tunnels.insert(local_port, active);

        info!(
            local_port,
            public_port = info.public_port,
            preview_url = %info.preview_url,
            "Opened localhost LAN tunnel"
        );
        Ok(info)
    }

    pub async fn close_tunnel(&self, local_port: u16) -> bool {
        let removed = self.state.write().await.tunnels.remove(&local_port);
        if let Some(tunnel) = removed {
            tunnel.shutdown();
            info!(local_port, "Closed localhost LAN tunnel");
            true
        } else {
            false
        }
    }

    pub async fn close_all_tunnels(&self) -> usize {
        let drained: Vec<ActiveTunnel> = {
            let mut st = self.state.write().await;
            st.tunnels.drain().map(|(_, t)| t).collect()
        };
        let count = drained.len();
        for t in drained {
            t.shutdown();
        }
        count
    }
}

impl Default for LocalhostTunnelModule {
    fn default() -> Self {
        Self::new()
    }
}

/// Discovers the primary LAN IPv4 address using a non-transmitting UDP route lookup.
pub fn detect_lan_ip() -> String {
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        if sock.connect("1.1.1.1:80").is_ok() {
            if let Ok(addr) = sock.local_addr() {
                let ip = addr.ip();
                if !ip.is_unspecified() {
                    return ip.to_string();
                }
            }
        }
    }
    "127.0.0.1".to_string()
}

#[async_trait]
impl RoasdModule for LocalhostTunnelModule {
    fn id(&self) -> ModuleId {
        ModuleId::M16LocalhostTunnel
    }

    async fn start(&self, _ctx: ModuleContext) -> ProtoResult<()> {
        self.state.write().await.running = true;
        info!("M16 LocalhostTunnelModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let closed = self.close_all_tunnels().await;
        self.state.write().await.running = false;
        info!(closed_tunnels = closed, "M16 LocalhostTunnelModule stopped");
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::TunnelControl {
                action,
                local_port,
                label,
                ..
            } => match action.as_str() {
                "open" => {
                    let info = self.open_tunnel(*local_port, label.clone(), None).await?;
                    Ok(Some(Envelope::new(
                        self.id(),
                        ctx.local_device.device_id.clone(),
                        Payload::TunnelControl {
                            action: "open".into(),
                            local_port: info.local_port,
                            label: info.label,
                            preview_url: Some(info.preview_url),
                        },
                    )))
                }
                "close" => {
                    let _ = self.close_tunnel(*local_port).await;
                    Ok(Some(Envelope::new(
                        self.id(),
                        ctx.local_device.device_id.clone(),
                        Payload::TunnelControl {
                            action: "close".into(),
                            local_port: *local_port,
                            label: label.clone(),
                            preview_url: None,
                        },
                    )))
                }
                "list" => {
                    let all_tunnels: Vec<TunnelInfo> = self
                        .state
                        .read()
                        .await
                        .tunnels
                        .values()
                        .map(|t| t.info())
                        .collect();
                    for info in all_tunnels {
                        let _ = ctx.outbound_tx.send(Envelope::new(
                            self.id(),
                            ctx.local_device.device_id.clone(),
                            Payload::TunnelControl {
                                action: "list".into(),
                                local_port: info.local_port,
                                label: info.label,
                                preview_url: Some(info.preview_url),
                            },
                        ));
                    }
                    Ok(None)
                }
                other => Err(ProtoError::Module(format!(
                    "unsupported TunnelControl action: {other}"
                ))),
            },
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let tunnels: Vec<TunnelInfo> = st.tunnels.values().map(ActiveTunnel::info).collect();
        let state = if !st.running {
            ModuleState::Inactive
        } else if !tunnels.is_empty() {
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
            summary: format!("Active tunnels: {}", tunnels.len()),
            metrics: json!({
                "active_count": tunnels.len(),
                "tunnels": tunnels,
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
            "open_tunnel" => {
                let local_port = params
                    .get("local_port")
                    .and_then(|v| v.as_u64())
                    .ok_or_else(|| ProtoError::Module("missing 'local_port'".into()))?
                    as u16;
                let label = params
                    .get("label")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let info = self.open_tunnel(local_port, label, None).await?;
                let env = Envelope::new(
                    self.id(),
                    ctx.local_device.device_id.clone(),
                    Payload::TunnelControl {
                        action: "open".into(),
                        local_port: info.local_port,
                        label: info.label.clone(),
                        preview_url: Some(info.preview_url.clone()),
                    },
                );
                let _ = ctx.outbound_tx.send(env);
                Ok(serde_json::to_value(info)?)
            }
            "close_tunnel" => {
                let local_port = params
                    .get("local_port")
                    .and_then(|v| v.as_u64())
                    .ok_or_else(|| ProtoError::Module("missing 'local_port'".into()))?
                    as u16;
                let closed = self.close_tunnel(local_port).await;
                if closed {
                    let env = Envelope::new(
                        self.id(),
                        ctx.local_device.device_id.clone(),
                        Payload::TunnelControl {
                            action: "close".into(),
                            local_port,
                            label: String::new(),
                            preview_url: None,
                        },
                    );
                    let _ = ctx.outbound_tx.send(env);
                }
                Ok(json!({ "closed": closed, "local_port": local_port }))
            }
            "list_tunnels" => {
                let st = self.state.read().await;
                let tunnels: Vec<TunnelInfo> = st.tunnels.values().map(ActiveTunnel::info).collect();
                Ok(json!({ "tunnels": tunnels }))
            }
            "close_all" => {
                let count = self.close_all_tunnels().await;
                Ok(json!({ "closed_count": count }))
            }
            _ => Err(ProtoError::Module(format!("unknown M16 action: {action}"))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[tokio::test]
    async fn tcp_tunnel_forwards_bidirectional_traffic_and_closes_cleanly() {
        // Start a tiny local echo server on an ephemeral loopback port.
        let echo_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let echo_port = echo_listener.local_addr().unwrap().port();
        let echo_task = tokio::spawn(async move {
            if let Ok((mut sock, _)) = echo_listener.accept().await {
                let mut buf = [0u8; 64];
                if let Ok(n) = sock.read(&mut buf).await {
                    let _ = sock.write_all(&buf[..n]).await;
                }
            }
        });

        let module = LocalhostTunnelModule::new();
        let info = module
            .open_tunnel(echo_port, "Vite Dev".into(), Some("127.0.0.1"))
            .await
            .unwrap();
        assert_eq!(info.local_port, echo_port);
        assert_eq!(info.preview_url, info.base_url);
        assert!(!info.preview_url.contains("roasd_token="));

        // Connect through the proxy and verify echoed bytes.
        let mut client = TcpStream::connect(("127.0.0.1", info.public_port))
            .await
            .unwrap();
        client.write_all(b"hello-roasd").await.unwrap();
        let mut reply = [0u8; 11];
        client.read_exact(&mut reply).await.unwrap();
        assert_eq!(&reply, b"hello-roasd");

        assert!(module.close_tunnel(echo_port).await);
        echo_task.abort();
    }
}
