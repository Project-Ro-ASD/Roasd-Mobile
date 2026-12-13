package com.roasd.mobile.modules

import android.content.Context
import com.roasd.mobile.core.DeviceInfo
import com.roasd.mobile.core.DiagnosticsReportData
import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.PairRequestData
import com.roasd.mobile.core.PairResponseData
import com.roasd.mobile.core.PairingQrPayload
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import com.roasd.mobile.core.RoasdCrypto
import com.roasd.mobile.core.RoasdJson
import com.roasd.mobile.core.RoasdPorts
import com.roasd.mobile.core.TransportKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class TrustedPeer(
    val deviceId: String,
    val name: String,
    val os: String,
    val publicKeyB64: String,
    val fingerprint: String,
    val lastHostIp: String? = null,
    val pairedAtMs: Long = System.currentTimeMillis()
)

data class PairingDiagnosticsState(
    val localDevice: DeviceInfo? = null,
    val trustedPeers: List<TrustedPeer> = emptyList(),
    val lastDiagnostics: DiagnosticsReportData? = null,
    val pairingStatusMessage: String = "Fedora QR kodunu okutun veya JSON yapıştırın",
    val pendingNonce: String? = null
)

/**
 * Module M20: QR TLS/Ed25519 Pairing, Trusted Peer Store, and Link Diagnostics.
 */
class M20QrPairingDiagnostics(
    private val context: Context,
    private val identity: RoasdCrypto.DeviceIdentityKey,
    private val sendEnvelope: suspend (Envelope) -> Boolean,
    private val connectPeer: suspend (host: String, port: Int) -> Boolean
) {
    private val trustStoreFile: File by lazy {
        File(context.filesDir, "roasd_trusted_peers.json")
    }

    private val pendingNonces = ConcurrentHashMap<String, PairingQrPayload>()

    private val _state = MutableStateFlow(
        PairingDiagnosticsState(
            localDevice = identity.toDeviceInfo(),
            trustedPeers = loadTrustedPeers()
        )
    )
    val state: StateFlow<PairingDiagnosticsState> = _state.asStateFlow()

    /**
     * Parses a scanned or pasted QR pairing payload, connects to the Fedora host,
     * and dispatches an Ed25519-signed `PairRequest`.
     */
    suspend fun pairFromQrRaw(rawQr: String): Result<PairingQrPayload> {
        val parsed = RoasdCrypto.parsePairingQrPayload(rawQr)
        val payload = parsed.getOrElse { err ->
            _state.update { it.copy(pairingStatusMessage = "QR geçersiz: ${err.message}") }
            return Result.failure(err)
        }

        _state.update {
            it.copy(
                pairingStatusMessage = "${payload.name} (${payload.fingerprint}) bağlanılıyor...",
                pendingNonce = payload.pairingNonce
            )
        }

        var connected = false
        for (ip in payload.hostIps) {
            if (connectPeer(ip, payload.port)) {
                connected = true
                break
            }
        }
        if (!connected) {
            // Try USB-ADB fallback automatically if LAN IP unreachable
            connected = connectPeer("127.0.0.1", payload.port)
        }

        if (!connected) {
            val msg = "Fedora ana bilgisayarına bağlanılamadı (${payload.hostIps.joinToString()})"
            _state.update { it.copy(pairingStatusMessage = msg) }
            return Result.failure(IllegalStateException(msg))
        }

        pendingNonces[payload.deviceId] = payload

        val localDev = identity.toDeviceInfo()
        val sigPayload = buildPairRequestMessage(localDev, payload.pairingNonce)
        val signature = identity.signB64(sigPayload)

        val request = PairRequestData(
            device = localDev,
            nonce = payload.pairingNonce,
            signatureB64 = signature
        )
        sendEnvelope(
            Envelope.create(
                module = ModuleId.M20SecurityDiagnostics,
                sourceDevice = identity.deviceId,
                targetDevice = payload.deviceId,
                payload = Payload.of(PayloadTypes.PAIR_REQUEST, request)
            )
        )

        _state.update {
            it.copy(pairingStatusMessage = "Ed25519 eşleştirme isteği gönderildi — onay bekleniyor")
        }
        return Result.success(payload)
    }

    suspend fun handleEnvelope(envelope: Envelope) {
        when (envelope.payload.type) {
            PayloadTypes.PAIR_RESPONSE -> {
                val resp = runCatching { envelope.payload.decodeData<PairResponseData>() }.getOrNull() ?: return
                handlePairResponse(resp)
            }
            PayloadTypes.DIAGNOSTICS_REPORT -> {
                val report = runCatching { envelope.payload.decodeData<DiagnosticsReportData>() }.getOrNull() ?: return
                _state.update { it.copy(lastDiagnostics = report) }
            }
        }
    }

    fun updateLocalDiagnostics(
        activeTransport: TransportKind,
        rttMs: Float,
        jitterMs: Float,
        connected: Boolean
    ) {
        val existing = _state.value.lastDiagnostics
        val updated = DiagnosticsReportData(
            firewalldOk = existing?.firewalldOk ?: connected,
            openPorts = existing?.openPorts?.ifEmpty { RoasdPorts.ALL_PORTS } ?: if (connected) RoasdPorts.ALL_PORTS else emptyList(),
            activeTransport = activeTransport,
            rttMs = rttMs,
            jitterMs = jitterMs,
            bandwidthMbps = existing?.bandwidthMbps ?: 0f
        )
        _state.update { it.copy(lastDiagnostics = updated) }
    }

    fun removeTrustedPeer(deviceId: String) {
        val next = _state.value.trustedPeers.filterNot { it.deviceId == deviceId }
        saveTrustedPeers(next)
        _state.update { it.copy(trustedPeers = next) }
    }

    fun isPeerTrusted(deviceId: String, publicKeyB64: String): Boolean {
        return _state.value.trustedPeers.any {
            it.deviceId == deviceId && it.publicKeyB64 == publicKeyB64
        }
    }

    private fun handlePairResponse(resp: PairResponseData) {
        val pending = pendingNonces.remove(resp.device.deviceId)
        if (!resp.accepted) {
            _state.update {
                it.copy(
                    pairingStatusMessage = "${resp.device.name} eşleştirme isteğini reddetti",
                    pendingNonce = null
                )
            }
            return
        }

        // Verify fingerprint matches public key
        val computedFp = runCatching { RoasdCrypto.fingerprintFromPubB64(resp.device.publicKeyB64) }.getOrNull()
        if (computedFp == null || !computedFp.equals(resp.device.fingerprint, ignoreCase = true)) {
            _state.update {
                it.copy(
                    pairingStatusMessage = "Güvenlik uyarısı: Ed25519 parmak izi uyuşmadı!",
                    pendingNonce = null
                )
            }
            return
        }

        // Verify signature against pending nonce if present (matching roasd-transport::m20_security)
        if (pending != null) {
            val expectedMsg = buildPairResponseMessage(
                accepted = resp.accepted,
                device = resp.device,
                peerDeviceId = identity.deviceId,
                nonce = pending.pairingNonce
            )
            val sigOk = RoasdCrypto.verifyB64(resp.device.publicKeyB64, expectedMsg, resp.signatureB64)
            if (!sigOk) {
                _state.update {
                    it.copy(
                        pairingStatusMessage = "Güvenlik uyarısı: Ed25519 yanıt imzası doğrulanamadı!",
                        pendingNonce = null
                    )
                }
                return
            }
        }

        val trusted = TrustedPeer(
            deviceId = resp.device.deviceId,
            name = resp.device.name,
            os = resp.device.os,
            publicKeyB64 = resp.device.publicKeyB64,
            fingerprint = resp.device.fingerprint,
            lastHostIp = pending?.hostIps?.firstOrNull()
        )
        val next = (_state.value.trustedPeers.filterNot { it.deviceId == trusted.deviceId }) + trusted
        saveTrustedPeers(next)
        _state.update {
            it.copy(
                trustedPeers = next,
                pairingStatusMessage = "${trusted.name} güvenilir cihaz olarak eşleştirildi",
                pendingNonce = null
            )
        }
    }

    private fun loadTrustedPeers(): List<TrustedPeer> {
        return runCatching {
            if (!trustStoreFile.exists()) return emptyList()
            val text = trustStoreFile.readText(Charsets.UTF_8)
            RoasdJson.codec.decodeFromString<List<TrustedPeer>>(text)
        }.getOrDefault(emptyList())
    }

    private fun saveTrustedPeers(peers: List<TrustedPeer>) {
        runCatching {
            val text = RoasdJson.codec.encodeToString(peers)
            trustStoreFile.writeText(text, Charsets.UTF_8)
        }
    }

    companion object {
        fun buildPairRequestMessage(device: DeviceInfo, nonce: String): ByteArray =
            "roasd-pair-req-v1|${device.deviceId}|${device.publicKeyB64}|${device.fingerprint}|$nonce"
                .toByteArray(Charsets.UTF_8)

        fun buildPairResponseMessage(
            accepted: Boolean,
            device: DeviceInfo,
            peerDeviceId: String,
            nonce: String
        ): ByteArray =
            "roasd-pair-resp-v1|$accepted|${device.deviceId}|${device.publicKeyB64}|$peerDeviceId|$nonce"
                .toByteArray(Charsets.UTF_8)
    }
}
