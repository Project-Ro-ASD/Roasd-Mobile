//! Ed25519 device identity, pairing signatures, and SHA-256 fingerprints (M20 core).

use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use rand::rngs::OsRng;
use sha2::{Digest, Sha256};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum IdentityError {
    #[error("invalid base64 encoding: {0}")]
    Base64(#[from] base64::DecodeError),
    #[error("invalid ed25519 key or signature")]
    InvalidCrypto,
}

#[derive(Clone)]
pub struct DeviceIdentity {
    signing_key: SigningKey,
}

impl DeviceIdentity {
    pub fn generate() -> Self {
        let mut csprng = OsRng;
        let signing_key = SigningKey::generate(&mut csprng);
        Self { signing_key }
    }

    pub fn from_secret_b64(secret_b64: &str) -> Result<Self, IdentityError> {
        let raw = B64.decode(secret_b64)?;
        let bytes: [u8; 32] = raw.try_into().map_err(|_| IdentityError::InvalidCrypto)?;
        Ok(Self {
            signing_key: SigningKey::from_bytes(&bytes),
        })
    }

    pub fn secret_b64(&self) -> String {
        B64.encode(self.signing_key.to_bytes())
    }

    pub fn public_key_b64(&self) -> String {
        B64.encode(self.signing_key.verifying_key().to_bytes())
    }

    /// Short human-readable SHA-256 fingerprint (8 colon-separated hex pairs) shown on QR pairing UI.
    pub fn fingerprint(&self) -> String {
        fingerprint_from_pub_bytes(&self.signing_key.verifying_key().to_bytes())
    }

    pub fn sign_b64(&self, message: &[u8]) -> String {
        let sig = self.signing_key.sign(message);
        B64.encode(sig.to_bytes())
    }

    pub fn verify_b64(
        public_key_b64: &str,
        message: &[u8],
        signature_b64: &str,
    ) -> Result<bool, IdentityError> {
        let pk_raw = B64.decode(public_key_b64)?;
        let pk_bytes: [u8; 32] = pk_raw.try_into().map_err(|_| IdentityError::InvalidCrypto)?;
        let vk = VerifyingKey::from_bytes(&pk_bytes).map_err(|_| IdentityError::InvalidCrypto)?;

        let sig_raw = B64.decode(signature_b64)?;
        let sig_bytes: [u8; 64] = sig_raw
            .try_into()
            .map_err(|_| IdentityError::InvalidCrypto)?;
        let sig = Signature::from_bytes(&sig_bytes);

        Ok(vk.verify(message, &sig).is_ok())
    }
}

pub fn fingerprint_from_pub_bytes(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    digest[..8]
        .iter()
        .map(|b| format!("{:02X}", b))
        .collect::<Vec<_>>()
        .join(":")
}
