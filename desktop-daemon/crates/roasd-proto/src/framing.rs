//! Length-prefixed wire framing supporting JSON control envelopes and zero-copy binary media chunks.
//!
//! Wire layout:
//! [4 bytes big-endian payload length][1 byte FrameKind][payload bytes]

use bytes::{BufMut, Bytes, BytesMut};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

use crate::Envelope;

pub const MAX_FRAME_SIZE: usize = 16 * 1024 * 1024; // 16 MiB

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameKind {
    JsonEnvelope = 0x01,
    BinaryFileChunk = 0x02,
    BinaryVideoPacket = 0x03,
    BinaryAudioOpus = 0x04,
}

impl TryFrom<u8> for FrameKind {
    type Error = FrameError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0x01 => Ok(Self::JsonEnvelope),
            0x02 => Ok(Self::BinaryFileChunk),
            0x03 => Ok(Self::BinaryVideoPacket),
            0x04 => Ok(Self::BinaryAudioOpus),
            other => Err(FrameError::UnknownKind(other)),
        }
    }
}

#[derive(Debug, Error)]
pub enum FrameError {
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("frame exceeds maximum allowed size ({0} bytes)")]
    TooLarge(usize),
    #[error("unknown frame kind: 0x{0:02x}")]
    UnknownKind(u8),
    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone)]
pub struct Frame {
    pub kind: FrameKind,
    pub body: Bytes,
}

impl Frame {
    pub fn from_envelope(envelope: &Envelope) -> Result<Self, FrameError> {
        let json = serde_json::to_vec(envelope)?;
        Ok(Self {
            kind: FrameKind::JsonEnvelope,
            body: Bytes::from(json),
        })
    }

    pub fn into_envelope(&self) -> Result<Envelope, FrameError> {
        Ok(serde_json::from_slice(&self.body)?)
    }

    pub fn encode(&self) -> Result<Bytes, FrameError> {
        if self.body.len() > MAX_FRAME_SIZE {
            return Err(FrameError::TooLarge(self.body.len()));
        }
        let mut buf = BytesMut::with_capacity(5 + self.body.len());
        buf.put_u32(self.body.len() as u32);
        buf.put_u8(self.kind as u8);
        buf.put_slice(&self.body);
        Ok(buf.freeze())
    }

    pub async fn write_to<W: AsyncWrite + Unpin>(&self, writer: &mut W) -> Result<(), FrameError> {
        let encoded = self.encode()?;
        writer.write_all(&encoded).await?;
        writer.flush().await?;
        Ok(())
    }

    pub async fn read_from<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Self, FrameError> {
        let mut header = [0u8; 5];
        reader.read_exact(&mut header).await?;
        let len = u32::from_be_bytes([header[0], header[1], header[2], header[3]]) as usize;
        if len > MAX_FRAME_SIZE {
            return Err(FrameError::TooLarge(len));
        }
        let kind = FrameKind::try_from(header[4])?;
        let mut body = vec![0u8; len];
        reader.read_exact(&mut body).await?;
        Ok(Self {
            kind,
            body: Bytes::from(body),
        })
    }
}
