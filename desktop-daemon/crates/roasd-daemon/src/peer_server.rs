//! Length-prefixed TCP peer control bridge (port 47891) connecting Samsung Galaxy S24 FE
//! to all 20 Rust modules over Wi-Fi LAN or USB-ADB reverse tunnel.

use std::net::SocketAddr;
use std::sync::Arc;

use anyhow::Result;
use roasd_proto::{Envelope, Frame, FrameKind, ModuleId, Payload};
use tokio::net::{TcpListener, TcpStream};
use tracing::{debug, info, warn};

use crate::DaemonState;

pub async fn run_tcp_control_server(state: Arc<DaemonState>, port: u16) -> Result<()> {
    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let listener = TcpListener::bind(addr).await?;
    info!(%addr, "Listening for S24 FE peer wire connections");

    loop {
        let (stream, peer_addr) = listener.accept().await?;
        let conn_state = Arc::clone(&state);
        tokio::spawn(async move {
            info!(%peer_addr, "Peer connected to Roasd control port");
            if let Err(err) = handle_peer_connection(stream, peer_addr, conn_state).await {
                debug!(%peer_addr, error = %err, "Peer connection closed");
            }
        });
    }
}

async fn handle_peer_connection(
    stream: TcpStream,
    peer_addr: SocketAddr,
    state: Arc<DaemonState>,
) -> Result<()> {
    let _ = stream.set_nodelay(true);
    let (mut reader, mut writer) = stream.into_split();

    // Send immediate Hello with local Fedora DeviceInfo
    let hello = Envelope::new(
        ModuleId::M01MultiTransport,
        state.local_device.device_id.clone(),
        Payload::Hello(state.local_device.clone()),
    );
    let hello_frame = Frame::from_envelope(&hello)?;
    hello_frame.write_to(&mut writer).await?;

    let mut outbound_rx = state.ctx.outbound_tx.subscribe();

    let writer_task = tokio::spawn(async move {
        while let Ok(env) = outbound_rx.recv().await {
            match Frame::from_envelope(&env) {
                Ok(frame) => {
                    if let Err(err) = frame.write_to(&mut writer).await {
                        debug!(%peer_addr, error = %err, "Outbound write failed");
                        break;
                    }
                }
                Err(err) => warn!(error = %err, "Failed to encode outbound frame"),
            }
        }
    });

    loop {
        let frame = match Frame::read_from(&mut reader).await {
            Ok(f) => f,
            Err(err) => {
                debug!(%peer_addr, error = %err, "Peer read loop ended");
                break;
            }
        };

        match frame.kind {
            FrameKind::JsonEnvelope => match frame.into_envelope() {
                Ok(envelope) => {
                    if let Some(reply) = state.dispatch_envelope(envelope).await {
                        let _ = state.ctx.outbound_tx.send(reply);
                    }
                }
                Err(err) => warn!(%peer_addr, error = %err, "Invalid JSON envelope from peer"),
            },
            FrameKind::BinaryFileChunk
            | FrameKind::BinaryVideoPacket
            | FrameKind::BinaryAudioOpus => {
                debug!(%peer_addr, kind = ?frame.kind, len = frame.body.len(), "Received binary media/file frame");
            }
        }
    }

    writer_task.abort();
    Ok(())
}
