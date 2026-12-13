package com.roasd.mobile.features.m14

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

enum class ProximityZone(val wireValue: String, val label: String) {
    IMMEDIATE("immediate", "Çok Yakın (<1m)"),
    NEAR("near", "Yakın (1–3m)"),
    FAR("far", "Uzak (3–7m)"),
    LOST("lost", "Kapsama Dışı"),
}

data class ProximityState(
    val isAdvertising: Boolean = false,
    val rssiDbm: Int = -60,
    val smoothedRssi: Float = -60f,
    val zone: ProximityZone = ProximityZone.NEAR,
    val pendingChallengeNonce: String? = null,
    val lastAuthResult: String = "Henüz biyometrik onay istenmedi",
    val lastError: String? = null,
)

/**
 * Pure RSSI exponential smoothing and proximity zone classifier matching Fedora `roasd-smart`.
 */
object ProximityRssiTracker {
    fun smooth(previous: Float, rawRssi: Int, alpha: Float = 0.35f): Float =
        previous + alpha * (rawRssi.toFloat() - previous)

    fun classifyZone(smoothedRssi: Float): ProximityZone = when {
        smoothedRssi >= -58f -> ProximityZone.IMMEDIATE
        smoothedRssi >= -74f -> ProximityZone.NEAR
        smoothedRssi >= -88f -> ProximityZone.FAR
        else -> ProximityZone.LOST
    }
}

/**
 * M14: BLE Proximity Beacon (`BluetoothLeAdvertiser`) + Samsung Galaxy S24 FE
 * `BiometricPrompt` (under-display fingerprint) unlock approval controller.
 */
class BleProximityBiometric(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    companion object {
        val ROASD_BLE_SERVICE_UUID: UUID = UUID.fromString("0000A5D0-0000-1000-8000-00805F9B34FB")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null

    private val _state = MutableStateFlow(ProximityState())
    val state: StateFlow<ProximityState> = _state.asStateFlow()

    fun isBiometricAvailable(): Boolean {
        val bm = BiometricManager.from(context)
        val res = bm.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK,
        )
        return res == BiometricManager.BIOMETRIC_SUCCESS
    }

    @SuppressLint("MissingPermission")
    fun startBeacon() {
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _state.value = _state.value.copy(lastError = "Bluetooth kapalı veya desteklenmiyor")
            return
        }
        val bleAdvertiser = adapter.bluetoothLeAdvertiser
        if (bleAdvertiser == null) {
            _state.value = _state.value.copy(lastError = "BLE reklam (Advertising) desteklenmiyor")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(false)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(ROASD_BLE_SERVICE_UUID))
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                _state.value = _state.value.copy(isAdvertising = true, lastError = null)
            }

            override fun onStartFailure(errorCode: Int) {
                _state.value = _state.value.copy(
                    isAdvertising = false,
                    lastError = "BLE beacon başlatılamadı (kod: $errorCode)",
                )
            }
        }

        advertiser = bleAdvertiser
        advertiseCallback = callback
        runCatching {
            bleAdvertiser.startAdvertising(settings, data, callback)
        }.onFailure { ex ->
            _state.value = _state.value.copy(lastError = ex.message ?: "BLUETOOTH_ADVERTISE izni gerekli")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBeacon() {
        val cb = advertiseCallback
        if (cb != null) {
            runCatching { advertiser?.stopAdvertising(cb) }
        }
        advertiseCallback = null
        advertiser = null
        _state.value = _state.value.copy(isAdvertising = false)
    }

    /**
     * Updates smoothed RSSI telemetry and reports `proximity_telemetry` to Fedora.
     */
    fun reportRssiSample(rawRssiDbm: Int) {
        val smoothed = ProximityRssiTracker.smooth(_state.value.smoothedRssi, rawRssiDbm)
        val zone = ProximityRssiTracker.classifyZone(smoothed)
        _state.value = _state.value.copy(
            rssiDbm = rawRssiDbm,
            smoothedRssi = smoothed,
            zone = zone,
        )
        bridge.sendJson(FeatureModuleIds.M14_BLE_PROXIMITY_LOCK, "proximity_telemetry") {
            put("rssi_dbm", rawRssiDbm)
            put("smoothed_rssi", smoothed.toDouble())
            put("distance_zone", zone.wireValue)
        }
    }

    fun handleIncomingEnvelope(type: String, data: JSONObject) {
        when (type) {
            "proximity_telemetry" -> {
                val rssi = data.optInt("rssi_dbm", _state.value.rssiDbm)
                val smoothed = data.optDouble("smoothed_rssi", _state.value.smoothedRssi.toDouble()).toFloat()
                val zoneWire = data.optString("distance_zone", ProximityZone.NEAR.wireValue)
                val zone = ProximityZone.entries.firstOrNull { it.wireValue == zoneWire }
                    ?: ProximityRssiTracker.classifyZone(smoothed)
                _state.value = _state.value.copy(
                    rssiDbm = rssi,
                    smoothedRssi = smoothed,
                    zone = zone,
                )
            }
            "biometric_unlock_approval" -> {
                val nonce = data.optString("challenge_nonce")
                if (nonce.isNotBlank()) {
                    _state.value = _state.value.copy(pendingChallengeNonce = nonce)
                }
            }
        }
    }

    /**
     * Displays Samsung Galaxy S24 FE fingerprint BiometricPrompt and sends signed approval to Fedora.
     */
    fun promptBiometricUnlock(
        activity: FragmentActivity?,
        challengeNonce: String,
    ) {
        if (activity == null) {
            // Non-FragmentActivity host fallback: reject safely instead of crashing
            dispatchApproval(challengeNonce, approved = false)
            _state.value = _state.value.copy(lastError = "BiometricPrompt için FragmentActivity gerekli")
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    dispatchApproval(challengeNonce, approved = true)
                    _state.value = _state.value.copy(
                        pendingChallengeNonce = null,
                        lastAuthResult = "Parmak izi onaylandı — Fedora kilidi açılıyor",
                        lastError = null,
                    )
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    dispatchApproval(challengeNonce, approved = false)
                    _state.value = _state.value.copy(
                        pendingChallengeNonce = null,
                        lastAuthResult = "Biyometrik onay iptal edildi: $errString",
                    )
                }

                override fun onAuthenticationFailed() {
                    _state.value = _state.value.copy(lastAuthResult = "Parmak izi eşleşmedi, tekrar deneyin")
                }
            },
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Fedora Oturum Kilidini Aç")
            .setSubtitle("Galaxy S24 FE parmak izi ile Roasd-Mobile isteğini onaylayın")
            .setNegativeButtonText("İptal")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK,
            )
            .build()

        prompt.authenticate(promptInfo)
    }

    fun dispatchApproval(challengeNonce: String, approved: Boolean) {
        val signature = if (approved) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("roasd-biometric-v1:$challengeNonce".toByteArray(Charsets.UTF_8))
            Base64.encodeToString(digest, Base64.NO_WRAP)
        } else {
            ""
        }
        bridge.sendJson(FeatureModuleIds.M14_BLE_PROXIMITY_LOCK, "biometric_unlock_approval") {
            put("challenge_nonce", challengeNonce)
            put("approved", approved)
            put("signature_b64", signature)
        }
    }
}
