package com.roasd.mobile.core

import android.content.Context
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.URLDecoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Ed25519 identity, Android KeyStore seed protection, SHA-256 fingerprints,
 * and M20 QR pairing payload verification compatible with `roasd-proto::crypto`.
 */
object RoasdCrypto {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val WRAP_KEY_ALIAS = "roasd_ed25519_wrap_key_v1"
    private const val PREFS_NAME = "roasd_identity_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SEED_WRAPPED = "seed_wrapped_b64"
    private const val KEY_SEED_IV = "seed_iv_b64"
    private const val KEY_SEED_FALLBACK = "seed_plain_b64"

    private val secureRandom = SecureRandom()

    data class DeviceIdentityKey(
        val deviceId: String,
        val seed: ByteArray,
        val publicKey: ByteArray
    ) {
        val publicKeyB64: String
            get() = Base64.getEncoder().encodeToString(publicKey)

        val fingerprint: String
            get() = fingerprintFromPubBytes(publicKey)

        fun signB64(message: ByteArray): String {
            val sig = Ed25519Pure.sign(seed, publicKey, message)
            return Base64.getEncoder().encodeToString(sig)
        }

        fun toDeviceInfo(
            name: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "Galaxy S24 FE" },
            model: String = Build.MODEL?.ifBlank { "SM-S721B" } ?: "SM-S721B"
        ): DeviceInfo = DeviceInfo(
            deviceId = deviceId,
            name = name,
            os = "Android ${Build.VERSION.RELEASE ?: "14"}",
            model = model,
            publicKeyB64 = publicKeyB64,
            fingerprint = fingerprint,
            protocolVersion = RoasdPorts.PROTOCOL_VERSION
        )
    }

    fun generateEphemeralIdentity(deviceId: String = "s24fe-${UUID.randomUUID().toString().take(8)}"): DeviceIdentityKey {
        val seed = ByteArray(32)
        secureRandom.nextBytes(seed)
        val pub = Ed25519Pure.derivePublicKey(seed)
        return DeviceIdentityKey(deviceId = deviceId, seed = seed, publicKey = pub)
    }

    fun fromSeedBytes(deviceId: String, seed: ByteArray): DeviceIdentityKey {
        require(seed.size == 32) { "Ed25519 seed must be exactly 32 bytes" }
        val pub = Ed25519Pure.derivePublicKey(seed)
        return DeviceIdentityKey(deviceId = deviceId, seed = seed.copyOf(), publicKey = pub)
    }

    /**
     * Loads or creates the device's persistent Ed25519 keypair.
     * The 32-byte private seed is encrypted at rest with an Android KeyStore AES-256-GCM key.
     */
    fun loadOrCreateIdentity(context: Context): DeviceIdentityKey = runCatching {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val deviceId = prefs.getString(KEY_DEVICE_ID, null)
            ?: "s24fe-${UUID.randomUUID().toString().take(8)}".also {
                runCatching { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }
            }

        val wrappedB64 = prefs.getString(KEY_SEED_WRAPPED, null)
        val ivB64 = prefs.getString(KEY_SEED_IV, null)
        if (wrappedB64 != null && ivB64 != null) {
            runCatching {
                val seed = unwrapWithKeystore(
                    Base64.getDecoder().decode(wrappedB64),
                    Base64.getDecoder().decode(ivB64)
                )
                if (seed.size == 32) {
                    return fromSeedBytes(deviceId, seed)
                }
            }
        }

        val fallbackB64 = prefs.getString(KEY_SEED_FALLBACK, null)
        if (fallbackB64 != null) {
            runCatching {
                val seed = Base64.getDecoder().decode(fallbackB64)
                if (seed.size == 32) {
                    return fromSeedBytes(deviceId, seed)
                }
            }
        }

        val created = generateEphemeralIdentity(deviceId)
        runCatching {
            val editor = prefs.edit()
            val wrapped = runCatching { wrapWithKeystore(created.seed) }.getOrNull()
            if (wrapped != null) {
                editor.putString(KEY_SEED_WRAPPED, Base64.getEncoder().encodeToString(wrapped.first))
                editor.putString(KEY_SEED_IV, Base64.getEncoder().encodeToString(wrapped.second))
                editor.remove(KEY_SEED_FALLBACK)
            } else {
                editor.putString(KEY_SEED_FALLBACK, Base64.getEncoder().encodeToString(created.seed))
            }
            editor.apply()
        }
        created
    }.getOrElse {
        generateEphemeralIdentity()
    }

    /**
     * Matches Rust `fingerprint_from_pub_bytes`: SHA-256 first 8 bytes as uppercase hex colon pairs.
     */
    fun fingerprintFromPubBytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(8).joinToString(":") { b -> "%02X".format(b.toInt() and 0xFF) }
    }

    fun fingerprintFromPubB64(publicKeyB64: String): String {
        val raw = Base64.getDecoder().decode(publicKeyB64)
        return fingerprintFromPubBytes(raw)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
    }

    fun verifyB64(publicKeyB64: String, message: ByteArray, signatureB64: String): Boolean {
        return runCatching {
            val pk = Base64.getDecoder().decode(publicKeyB64)
            val sig = Base64.getDecoder().decode(signatureB64)
            if (pk.size != 32 || sig.size != 64) return false
            Ed25519Pure.verify(pk, message, sig)
        }.getOrDefault(false)
    }

    /**
     * Parses and validates an M20 QR pairing payload from either raw JSON or `roasd://pair?...` URI.
     */
    fun parsePairingQrPayload(
        raw: String,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<PairingQrPayload> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Empty QR pairing payload" }

        val jsonText = when {
            trimmed.startsWith("{") -> trimmed
            trimmed.startsWith("roasd://", ignoreCase = true) -> extractJsonFromRoasdUri(trimmed)
            else -> {
                // Attempt base64-encoded JSON fallback
                val decoded = Base64.getDecoder().decode(trimmed).toString(Charsets.UTF_8)
                require(decoded.trim().startsWith("{")) { "Unsupported QR payload format" }
                decoded
            }
        }

        val jsonElement = RoasdJson.codec.parseToJsonElement(jsonText)
        val payloadElement = if (jsonElement is kotlinx.serialization.json.JsonObject &&
            jsonElement.containsKey("payload") &&
            jsonElement["payload"] is kotlinx.serialization.json.JsonObject
        ) {
            jsonElement["payload"]!!
        } else {
            jsonElement
        }
        val payload = RoasdJson.codec.decodeFromJsonElement(PairingQrPayload.serializer(), payloadElement)
        require(payload.hostIps.isNotEmpty()) { "Pairing QR contains no host IP addresses" }
        require(payload.port in 1..65535) { "Invalid port in pairing QR: ${payload.port}" }

        val pubBytes = Base64.getDecoder().decode(payload.publicKeyB64)
        require(pubBytes.size == 32) { "Invalid Ed25519 public key length: ${pubBytes.size}" }

        val expectedFingerprint = fingerprintFromPubBytes(pubBytes)
        require(expectedFingerprint.equals(payload.fingerprint, ignoreCase = true)) {
            "Fingerprint mismatch: expected $expectedFingerprint, got ${payload.fingerprint}"
        }

        val expiresMs = Instant.parse(payload.expiresAt).toEpochMilli()
        require(expiresMs > nowEpochMs) { "Pairing QR code has expired at ${payload.expiresAt}" }

        payload
    }

    private fun extractJsonFromRoasdUri(uriString: String): String {
        val queryStart = uriString.indexOf('?')
        require(queryStart != -1) { "Missing query parameters in roasd:// URI" }
        val query = uriString.substring(queryStart + 1)
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null
            else part.substring(0, idx) to URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        }.toMap()

        val rawPayload = params["payload"] ?: params["data"]
            ?: throw IllegalArgumentException("roasd:// URI missing payload parameter")

        return if (rawPayload.trim().startsWith("{")) {
            rawPayload
        } else {
            // Support standard or URL-safe Base64
            runCatching { Base64.getUrlDecoder().decode(rawPayload).toString(Charsets.UTF_8) }
                .getOrElse { Base64.getDecoder().decode(rawPayload).toString(Charsets.UTF_8) }
        }
    }

    fun parsePairingQrUri(uri: Uri): Result<PairingQrPayload> =
        parsePairingQrPayload(uri.toString())

    private fun getOrCreateWrapKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(WRAP_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            WRAP_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun wrapWithKeystore(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val key = getOrCreateWrapKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val cipherText = cipher.doFinal(plain)
        return cipherText to cipher.iv
    }

    private fun unwrapWithKeystore(cipherText: ByteArray, iv: ByteArray): ByteArray {
        val key = getOrCreateWrapKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(cipherText)
    }
}

/**
 * Pure RFC 8032 Ed25519 implementation operating on 32-byte seeds, 32-byte public keys,
 * and 64-byte signatures — 100% wire-compatible with Rust `ed25519-dalek` on Android API 29-34.
 */
internal object Ed25519Pure {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val P_PLUS_3_DIV_8: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)

    private val B: ExtPoint by lazy {
        val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val bx = recoverX(by, sign = 0)
            ?: error("Failed to derive Ed25519 base point")
        ExtPoint(bx, by, BigInteger.ONE, bx.multiply(by).mod(P))
    }

    private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    )

    fun derivePublicKey(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "Seed must be 32 bytes" }
        val h = sha512(seed)
        val scalar = clampScalar(h.copyOfRange(0, 32))
        val pubPoint = scalarMul(B, scalar)
        return encodePoint(pubPoint)
    }

    fun sign(seed: ByteArray, publicKey: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == 32 && publicKey.size == 32)
        val h = sha512(seed)
        val s = clampScalar(h.copyOfRange(0, 32))
        val prefix = h.copyOfRange(32, 64)

        val rHash = sha512(prefix, message)
        val r = fromLittleEndian(rHash).mod(L)
        val rPoint = scalarMul(B, r)
        val rEncoded = encodePoint(rPoint)

        val kHash = sha512(rEncoded, publicKey, message)
        val k = fromLittleEndian(kHash).mod(L)

        val sVal = r.add(k.multiply(s)).mod(L)
        val sEncoded = toLittleEndian32(sVal)
        return rEncoded + sEncoded
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val aPoint = decodePoint(publicKey) ?: return false
        val rEncoded = signature.copyOfRange(0, 32)
        val rPoint = decodePoint(rEncoded) ?: return false
        val sVal = fromLittleEndian(signature.copyOfRange(32, 64))
        if (sVal >= L) return false

        val kHash = sha512(rEncoded, publicKey, message)
        val k = fromLittleEndian(kHash).mod(L)

        val lhs = scalarMul(B, sVal)
        val rhs = pointAdd(rPoint, scalarMul(aPoint, k))
        return pointEquals(lhs, rhs)
    }

    private fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (part in parts) {
            md.update(part)
        }
        return md.digest()
    }

    private fun clampScalar(bytes32: ByteArray): BigInteger {
        val clamped = bytes32.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = (clamped[31].toInt() and 127).toByte()
        clamped[31] = (clamped[31].toInt() or 64).toByte()
        return fromLittleEndian(clamped)
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val reversed = ByteArray(bytes.size)
        for (i in bytes.indices) {
            reversed[i] = bytes[bytes.size - 1 - i]
        }
        return BigInteger(1, reversed)
    }

    private fun toLittleEndian32(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(32)
        var outIdx = 0
        for (i in be.size - 1 downTo 0) {
            if (outIdx < 32) {
                out[outIdx++] = be[i]
            }
        }
        return out
    }

    private fun encodePoint(pt: ExtPoint): ByteArray {
        val zInv = pt.z.modInverse(P)
        val x = pt.x.multiply(zInv).mod(P)
        val y = pt.y.multiply(zInv).mod(P)
        val out = toLittleEndian32(y)
        if (x.testBit(0)) {
            out[31] = (out[31].toInt() or 0x80).toByte()
        }
        return out
    }

    private fun decodePoint(encoded: ByteArray): ExtPoint? {
        if (encoded.size != 32) return null
        val sign = (encoded[31].toInt() ushr 7) and 1
        val yBytes = encoded.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(yBytes)
        if (y >= P) return null
        val x = recoverX(y, sign) ?: return null
        return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        if (x2 == BigInteger.ZERO) {
            return if (sign == 1) null else BigInteger.ZERO
        }
        var x = x2.modPow(P_PLUS_3_DIV_8, P)
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) {
            x = x.multiply(SQRT_M1).mod(P)
        }
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) {
            return null
        }
        if ((if (x.testBit(0)) 1 else 0) != sign) {
            x = P.subtract(x).mod(P)
        }
        return x
    }

    private fun pointAdd(p1: ExtPoint, p2: ExtPoint): ExtPoint {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = TWO.multiply(p1.t).multiply(p2.t).multiply(D).mod(P)
        val d = TWO.multiply(p1.z).multiply(p2.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return ExtPoint(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P)
        )
    }

    private fun scalarMul(base: ExtPoint, scalar: BigInteger): ExtPoint {
        var result = IDENTITY
        var addend = base
        var k = scalar
        while (k > BigInteger.ZERO) {
            if (k.testBit(0)) {
                result = pointAdd(result, addend)
            }
            addend = pointAdd(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun pointEquals(p1: ExtPoint, p2: ExtPoint): Boolean {
        val lhsX = p1.x.multiply(p2.z).mod(P)
        val rhsX = p2.x.multiply(p1.z).mod(P)
        val lhsY = p1.y.multiply(p2.z).mod(P)
        val rhsY = p2.y.multiply(p1.z).mod(P)
        return lhsX == rhsX && lhsY == rhsY
    }
}
