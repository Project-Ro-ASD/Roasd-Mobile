//! Desktop-agnostic HTTP REST + WebSocket API (`127.0.0.1:47892`) and static UI host.

use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;

use anyhow::Result;
use axum::body::Body;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Path, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use roasd_proto::{DeviceInfo, ModuleId, ModuleStatus, TransportKind};
use serde::{Deserialize, Serialize};
use tower_http::cors::{Any, CorsLayer};
use tower_http::services::{ServeDir, ServeFile};
use tracing::{debug, info, warn};

use crate::DaemonState;

#[derive(Debug, Serialize)]
struct DaemonStatusResponse {
    daemon_version: String,
    local_device: DeviceInfo,
    connected_peer: Option<DeviceInfo>,
    active_transport: TransportKind,
    latency_ms: f32,
    uptime_secs: u64,
    modules_count: usize,
}

#[derive(Debug, Deserialize)]
struct ModuleActionRequest {
    action: String,
    #[serde(default)]
    params: serde_json::Value,
}

pub async fn run_http_api(
    state: Arc<DaemonState>,
    port: u16,
    ui_dist_dir: PathBuf,
) -> Result<()> {
    let cors = CorsLayer::new()
        .allow_origin(Any)
        .allow_methods(Any)
        .allow_headers(Any);

    let mut router = Router::new()
        .route("/api/status", get(get_status))
        .route("/api/modules", get(get_modules))
        .route("/api/modules/:id/action", post(post_module_action))
        .route("/api/pairing/qr", get(get_pairing_qr))
        .route("/api/v1/pairing/qr", get(get_pairing_qr))
        .route("/api/v1/webcam/frame.jpg", get(get_webcam_frame))
        .route("/api/webcam/frame.jpg", get(get_webcam_frame))
        .route("/ws", get(ws_handler))
        .layer(cors)
        .with_state(state);

    if ui_dist_dir.exists() {
        let index_file = ui_dist_dir.join("index.html");
        info!(path = %ui_dist_dir.display(), "Serving desktop-agnostic Web UI static bundle");
        let serve = ServeDir::new(&ui_dist_dir).not_found_service(ServeFile::new(index_file));
        router = router.fallback_service(serve);
    } else {
        debug!(path = %ui_dist_dir.display(), "UI dist directory not found; serving API-only mode");
    }

    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let listener = tokio::net::TcpListener::bind(addr).await?;
    info!(%addr, "Listening for Desktop UI REST & WebSocket connections");
    axum::serve(listener, router).await?;
    Ok(())
}

async fn get_status(State(state): State<Arc<DaemonState>>) -> Json<DaemonStatusResponse> {
    let snap = state.transport.snapshot().await;
    let peer = state.transport.connected_peer_info().await;
    {
        let mut cached = state.connected_peer.write().await;
        if cached.as_ref().map(|d| &d.device_id) != peer.as_ref().map(|d| &d.device_id) {
            *cached = peer.clone();
        }
    }

    Json(DaemonStatusResponse {
        daemon_version: env!("CARGO_PKG_VERSION").to_string(),
        local_device: state.local_device.clone(),
        connected_peer: peer,
        active_transport: snap.active_transport,
        latency_ms: snap.metrics.rtt_ms,
        uptime_secs: state.started_at.elapsed().as_secs(),
        modules_count: state.modules.len(),
    })
}

async fn get_modules(State(state): State<Arc<DaemonState>>) -> Json<Vec<ModuleStatus>> {
    let mut statuses = Vec::with_capacity(ModuleId::ALL.len());
    for id in ModuleId::ALL {
        if let Some(module) = state.get_module(id) {
            statuses.push(module.status().await);
        }
    }
    Json(statuses)
}

async fn post_module_action(
    State(state): State<Arc<DaemonState>>,
    Path(raw_id): Path<String>,
    Json(body): Json<ModuleActionRequest>,
) -> impl IntoResponse {
    let parsed_id: Result<ModuleId, _> = serde_json::from_value(serde_json::Value::String(raw_id.clone()));
    let module_id = match parsed_id {
        Ok(id) => id,
        Err(_) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({ "error": format!("unknown module id: {}", raw_id) })),
            );
        }
    };

    let Some(module) = state.get_module(module_id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": format!("module {:?} not registered", module_id) })),
        );
    };

    match module
        .handle_ui_action(&body.action, body.params, &state.ctx)
        .await
    {
        Ok(result) => (StatusCode::OK, Json(result)),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        ),
    }
}

async fn get_pairing_qr(State(state): State<Arc<DaemonState>>) -> impl IntoResponse {
    match state
        .security
        .generate_pairing_qr(
            &state.local_device,
            None,
            roasd_transport::DEFAULT_QR_TTL_SECS,
        )
        .await
    {
        Ok(signed) => {
            // Return both top-level PairingQrPayload fields (for existing UI compatibility)
            // and the full SignedPairingQr envelope (`session_id`, `payload`, `signature_b64`, `payload_sha256`, `qr_uri`).
            let payload_val = serde_json::to_value(&signed.payload).unwrap_or_default();
            let mut body = payload_val.clone();
            if let Some(map) = body.as_object_mut() {
                map.insert("session_id".to_string(), serde_json::json!(signed.session_id));
                map.insert("payload".to_string(), payload_val);
                map.insert(
                    "signature_b64".to_string(),
                    serde_json::json!(signed.signature_b64),
                );
                map.insert(
                    "payload_sha256".to_string(),
                    serde_json::json!(signed.payload_sha256),
                );
                map.insert("qr_uri".to_string(), serde_json::json!(signed.qr_uri));
            }
            (StatusCode::OK, Json(body))
        }
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        ),
    }
}

async fn get_webcam_frame() -> Response {
    match roasd_media::m07_webcam::latest_webcam_jpeg() {
        Some(bytes) if !bytes.is_empty() => Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, "image/jpeg")
            .header(header::CACHE_CONTROL, "no-store")
            .body(Body::from(bytes))
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response()),
        _ => StatusCode::NO_CONTENT.into_response(),
    }
}

async fn ws_handler(
    ws: WebSocketUpgrade,
    State(state): State<Arc<DaemonState>>,
) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_ws_client(socket, state))
}

async fn handle_ws_client(mut socket: WebSocket, state: Arc<DaemonState>) {
    let mut rx = state.ctx.event_tx.subscribe();
    debug!("Desktop UI WebSocket client connected");

    loop {
        tokio::select! {
            evt = rx.recv() => {
                match evt {
                    Ok(daemon_event) => {
                        match serde_json::to_string(&daemon_event) {
                            Ok(text) => {
                                if socket.send(Message::Text(text)).await.is_err() {
                                    break;
                                }
                            }
                            Err(err) => warn!(error = %err, "Failed to serialize DaemonEvent"),
                        }
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                        warn!(skipped, "WebSocket client lagged behind DaemonEvent bus");
                    }
                    Err(_) => break,
                }
            }
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Ping(data))) => {
                        if socket.send(Message::Pong(data)).await.is_err() {
                            break;
                        }
                    }
                    Some(Ok(Message::Close(_))) | None => break,
                    Some(Err(_)) => break,
                    _ => {}
                }
            }
        }
    }
    debug!("Desktop UI WebSocket client disconnected");
}
