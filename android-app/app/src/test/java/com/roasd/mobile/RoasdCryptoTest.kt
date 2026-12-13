package com.roasd.mobile

import com.roasd.mobile.core.Ed25519Pure
import com.roasd.mobile.core.PairingQrPayload
import com.roasd.mobile.core.RoasdCrypto
import com.roasd.mobile.core.RoasdJson
import com.roasd.mobile.core.RoasdPorts
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64

class RoasdCryptoTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun ed25519MatchesRfc8032TestVector1() {
        // RFC 8032 Section 7.1 TEST 1 (empty message)
        val seed = hexToBytes("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val expectedPub = hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val expectedSig = hexToBytes(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )

        val derivedPub = Ed25519Pure.derivePublicKey(seed)
        assertArrayEquals(expectedPub, derivedPub)

        val sig = Ed25519Pure.sign(seed, derivedPub, ByteArray(0))
        assertArrayEquals(expectedSig, sig)
        assertTrue(Ed25519Pure.verify(derivedPub, ByteArray(0), sig))
    }

    @Test
    fun identitySignVerifyAndFingerprint() {
        val id = RoasdCrypto.generateEphemeralIdentity("s24fe-unit")
        val message = "nonce-12345:s24fe-unit".toByteArray(Charsets.UTF_8)
        val sig = id.signB64(message)

        assertTrue(RoasdCrypto.verifyB64(id.publicKeyB64, message, sig))
        assertFalse(RoasdCrypto.verifyB64(id.publicKeyB64, "tampered".toByteArray(), sig))

        // Fingerprint format: 8 uppercase hex pairs joined by ':' -> length 23
        val fp = id.fingerprint
        assertEquals(23, fp.length)
        assertEquals(8, fp.split(":").size)
        assertEquals(fp, RoasdCrypto.fingerprintFromPubB64(id.publicKeyB64))
    }

    @Test
    fun parsesValidAndRejectsExpiredQrPairingPayload() {
        val hostId = RoasdCrypto.generateEphemeralIdentity("fedora-host-1")
        val futureExpiry = Instant.now().plusSeconds(300).toString()
        val payload = PairingQrPayload(
            deviceId = hostId.deviceId,
            name = "Fedora Workstation",
            hostIps = listOf("192.168.1.42"),
            port = RoasdPorts.CONTROL_TLS_TCP,
            publicKeyB64 = hostId.publicKeyB64,
            fingerprint = hostId.fingerprint,
            pairingNonce = "abc123nonce",
            expiresAt = futureExpiry
        )

        val json = RoasdJson.codec.encodeToString(payload)
        val parsedJson = RoasdCrypto.parsePairingQrPayload(json)
        assertTrue(parsedJson.isSuccess)
        assertEquals("Fedora Workstation", parsedJson.getOrThrow().name)

        // Test roasd://pair?payload=<base64url> deep link format
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        val parsedUri = RoasdCrypto.parsePairingQrPayload("roasd://pair?payload=$encoded")
        assertTrue(parsedUri.isSuccess)
        assertEquals(hostId.fingerprint, parsedUri.getOrThrow().fingerprint)

        // Expired QR should fail
        val expiredJson = RoasdJson.codec.encodeToString(
            payload.copy(expiresAt = Instant.now().minusSeconds(60).toString())
        )
        assertTrue(RoasdCrypto.parsePairingQrPayload(expiredJson).isFailure)

        // Tampered fingerprint should fail
        val tamperedJson = RoasdJson.codec.encodeToString(
            payload.copy(fingerprint = "00:00:00:00:00:00:00:00")
        )
        assertTrue(RoasdCrypto.parsePairingQrPayload(tamperedJson).isFailure)
    }
}
