//! Central envelope router bridging `M01 MultiTransportModule` (which owns TCP port 47891
//! and UDP discovery port 47890) to all 20 Rust modules (`M01..M20`) and `connected_peer` state.

use std::sync::Arc;

use roasd_proto::{DaemonEvent, ModuleId, Payload};
use tracing::{debug, info, warn};

use crate::DaemonState;

/// Subscribes to `DaemonEvent::IncomingEnvelope` emitted by `M01 MultiTransportModule`
/// and dispatches each wire envelope to the target `RoasdModule`, forwarding any reply
/// envelope back over `ctx.outbound_tx` to the connected S24 FE peer.
pub async fn run_envelope_router(state: Arc<DaemonState>) {
    let mut rx = state.ctx.event_tx.subscribe();
    info!("Central 20-module envelope router started");

    loop {
        match rx.recv().await {
            Ok(DaemonEvent::IncomingEnvelope(envelope)) => {
                if let Payload::Hello(ref info) = envelope.payload {
                    let mut peer = state.connected_peer.write().await;
                    *peer = Some(info.clone());
                    info!(
                        device_id = %info.device_id,
                        name = %info.name,
                        model = %info.model,
                        "Peer handshake recorded in daemon state"
                    );
                }

                // M01 handles its own Hello/Ping/Pong directly on the socket, so route
                // all other modules (and M01 TransportSwitchRequest) to their registered module.
                let should_dispatch = match (envelope.module, &envelope.payload) {
                    (ModuleId::M01MultiTransport, Payload::Hello(_) | Payload::Ping { .. } | Payload::Pong { .. }) => false,
                    _ => true,
                };

                if should_dispatch {
                    if let Some(reply) = state.dispatch_envelope_only(envelope).await {
                        if let Err(err) = state.ctx.outbound_tx.send(reply) {
                            debug!(error = %err, "No active peer subscriber for module reply");
                        }
                    }
                }
            }
            Ok(DaemonEvent::TransportChanged { transport, peer_id, latency_ms }) => {
                debug!(?transport, ?peer_id, latency_ms, "Transport link updated");
                if peer_id.is_none() {
                    let mut peer = state.connected_peer.write().await;
                    if peer.take().is_some() {
                        info!("Cleared disconnected peer from daemon state");
                    }
                } else {
                    let live = state.transport.connected_peer_info().await;
                    let mut peer = state.connected_peer.write().await;
                    if live.is_some() {
                        *peer = live;
                    }
                }
            }
            Ok(_) => {}
            Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                warn!(skipped, "Envelope router lagged behind event bus");
            }
            Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
        }
    }
}
