//! Roasd-Mobile Fedora Daemon (`roasd-daemon`)
//!
//! Orchestrates all 20 Rust modules (M01..M20), the wire TCP control bridge on port 47891,
//! and the desktop-agnostic REST/WebSocket + embedded Web UI server on 127.0.0.1:47892.

mod api;
mod peer_server;

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Instant;

use anyhow::Result;
use roasd_media::create_media_modules;
use roasd_proto::{
    ports, DaemonEvent, DeviceInfo, Envelope, ModuleContext, ModuleId, Payload, RoasdModule,
};
use roasd_smart::all_smart_modules;
use roasd_transfer::{
    DropZoneSyncModule, LiveFilesystemModule, ResumableTransferModule, SmartClipboardModule,
};
use roasd_transport::{
    default_config_dir, load_or_create_identity, MultiTransportModule, SecurityDiagnosticsModule,
};
use tokio::sync::{broadcast, RwLock};
use tracing::{error, info, warn};

/// Shared daemon state accessible by the REST/WebSocket API and TCP peer bridge.
pub struct DaemonState {
    pub started_at: Instant,
    pub local_device: DeviceInfo,
    pub connected_peer: RwLock<Option<DeviceInfo>>,
    pub modules: HashMap<ModuleId, Arc<dyn RoasdModule>>,
    pub transport: Arc<MultiTransportModule>,
    pub security: Arc<SecurityDiagnosticsModule>,
    pub ctx: ModuleContext,
}

impl DaemonState {
    pub fn get_module(&self, id: ModuleId) -> Option<Arc<dyn RoasdModule>> {
        self.modules.get(&id).cloned()
    }

    pub async fn dispatch_envelope_only(&self, envelope: Envelope) -> Option<Envelope> {
        let mut primary_reply = None;
        if let Some(module) = self.get_module(envelope.module) {
            match module.handle_envelope(&envelope, &self.ctx).await {
                Ok(reply) => primary_reply = reply,
                Err(err) => {
                    warn!(module = ?envelope.module, error = %err, "module envelope handler failed");
                }
            }
        }

        // Mirror incoming NotificationEvent envelopes to M13 OTP capture so fallback
        // 2FA code extraction always runs even when routed to M12 notifications.
        if matches!(envelope.payload, Payload::NotificationEvent { .. })
            && envelope.module != ModuleId::M13OtpCapture
        {
            if let Some(otp_module) = self.get_module(ModuleId::M13OtpCapture) {
                let cloned = envelope.clone();
                match otp_module.handle_envelope(&cloned, &self.ctx).await {
                    Ok(Some(otp_reply)) => {
                        if primary_reply.is_none() {
                            primary_reply = Some(otp_reply);
                        } else {
                            let _ = self.ctx.outbound_tx.send(otp_reply);
                        }
                    }
                    Ok(None) => {}
                    Err(err) => {
                        warn!(error = %err, "M13 fallback OTP handler failed on NotificationEvent");
                    }
                }
            }
        }

        primary_reply
    }
}

fn build_local_device_info(identity: &roasd_proto::DeviceIdentity) -> DeviceInfo {
    let hostname = std::env::var("HOSTNAME")
        .ok()
        .or_else(|| std::fs::read_to_string("/etc/hostname").ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "fedora-workstation".to_string());

    let fingerprint = identity.fingerprint();
    let device_id = format!("fedora-{}", fingerprint.replace(':', "").to_lowercase());

    DeviceInfo {
        device_id,
        name: format!("{} (Fedora)", hostname),
        os: "Fedora Linux".to_string(),
        model: std::env::consts::ARCH.to_string(),
        public_key_b64: identity.public_key_b64(),
        fingerprint,
        protocol_version: 1,
    }
}

fn resolve_ui_dist_dir() -> PathBuf {
    if let Ok(custom) = std::env::var("ROASD_UI_DIR") {
        return PathBuf::from(custom);
    }
    let candidates = [
        PathBuf::from("desktop-ui/dist"),
        PathBuf::from("../desktop-ui/dist"),
        PathBuf::from("/usr/share/roasd-mobile/ui"),
    ];
    for candidate in candidates {
        if candidate.exists() {
            return candidate;
        }
    }
    PathBuf::from("desktop-ui/dist")
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "info,roasd_daemon=debug".into()),
        )
        .init();

    info!("Starting Roasd-Mobile Fedora Daemon v{}", env!("CARGO_PKG_VERSION"));

    let config_dir = default_config_dir();
    let identity_path = config_dir.join("identity.json");
    let identity = load_or_create_identity(&identity_path)?;
    let local_device = build_local_device_info(&identity);
    info!(
        device_id = %local_device.device_id,
        fingerprint = %local_device.fingerprint,
        "Loaded Ed25519 device identity"
    );

    let (outbound_tx, _) = broadcast::channel::<Envelope>(512);
    let (event_tx, _) = broadcast::channel::<DaemonEvent>(512);

    let ctx = ModuleContext {
        local_device: local_device.clone(),
        outbound_tx,
        event_tx,
    };

    // Instantiate all 20 modules (M01..M20)
    let transport = Arc::new(MultiTransportModule::new());
    let security = Arc::new(
        SecurityDiagnosticsModule::new(identity).with_transport(Arc::clone(&transport)),
    );

    let mut all_modules: Vec<Arc<dyn RoasdModule>> = Vec::with_capacity(20);
    // M01 & M20 (roasd-transport)
    all_modules.push(transport.clone());
    all_modules.push(security.clone());
    // M02..M05 (roasd-transfer)
    all_modules.push(Arc::new(ResumableTransferModule::new()));
    all_modules.push(Arc::new(DropZoneSyncModule::new()));
    all_modules.push(Arc::new(LiveFilesystemModule::new()));
    all_modules.push(Arc::new(SmartClipboardModule::new()));
    // M06..M11 (roasd-media)
    all_modules.extend(create_media_modules());
    // M12..M19 (roasd-smart)
    all_modules.extend(all_smart_modules());

    let mut modules_map: HashMap<ModuleId, Arc<dyn RoasdModule>> = HashMap::with_capacity(20);
    for module in all_modules {
        let id = module.id();
        if let Err(err) = module.start(ctx.clone()).await {
            warn!(module = ?id, error = %err, "Module start returned warning; continuing in degraded mode");
        } else {
            info!(module_num = id.number(), module = id.title(), "Module started");
        }
        modules_map.insert(id, module);
    }

    let state = Arc::new(DaemonState {
        started_at: Instant::now(),
        local_device,
        connected_peer: RwLock::new(None),
        modules: modules_map,
        transport,
        security,
        ctx,
    });

    let ui_dir = resolve_ui_dist_dir();
    let api_state = Arc::clone(&state);
    let peer_state = Arc::clone(&state);

    let router_handle = tokio::spawn(async move {
        peer_server::run_envelope_router(peer_state).await;
    });

    let api_handle = tokio::spawn(async move {
        if let Err(err) = api::run_http_api(api_state, ports::DESKTOP_UI_HTTP, ui_dir).await {
            error!(error = %err, "Desktop UI HTTP/WS server exited with error");
        }
    });

    info!(
        control_port = ports::CONTROL_TLS_TCP,
        ui_url = %format!("http://127.0.0.1:{}", ports::DESKTOP_UI_HTTP),
        modules = state.modules.len(),
        "Roasd-Mobile daemon ready"
    );

    tokio::signal::ctrl_c().await?;
    info!("Shutdown signal received; stopping all 20 modules...");

    router_handle.abort();
    api_handle.abort();

    for id in ModuleId::ALL {
        if let Some(module) = state.get_module(id) {
            if let Err(err) = module.stop().await {
                warn!(module = ?id, error = %err, "Error while stopping module");
            }
        }
    }

    info!("Roasd-Mobile daemon stopped cleanly.");
    Ok(())
}
