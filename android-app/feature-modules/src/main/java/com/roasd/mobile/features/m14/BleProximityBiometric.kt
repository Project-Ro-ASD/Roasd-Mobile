package com.roasd.mobile.features.m14

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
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
 * Pure RSSI exponential smoothing and proximity zone classifier matching desktop daemon.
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
 * BLE Proximity Beacon (`BluetoothLeAdvertiser`) + `BiometricPrompt` unlock approval controller.
 */
class BleProximityBiometric(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    companion object {
        val ROASD_BLE_SERVICE_UUID: UUID = UUID.fromString("0000A5D0-0000-1000-8000-00805F9B34FB")

        /**
         * Safely unwraps a [Context] chain to locate a hosting [FragmentActivity] without ever
         * performing an unsafe cast that could throw [ClassCastException].
         */
        fun findFragmentActivity(context: Context?): FragmentActivity? {
            var current = context
            var guard = 0
            while (current != null && guard < 16) {
                if (current is FragmentActivity) return current
                current = (current as? ContextWrapper)?.baseContext
                guard++
            }
            return null
        }
    }

    private val appContext: Context = context.applicationContext
    private val bluetoothManager: BluetoothManager? =
        runCatching { appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager }.getOrNull()

    @Volatile
    private var advertiser: BluetoothLeAdvertiser? = null

    @Volatile
    private var advertiseCallback: AdvertiseCallback? = null

    private val _state = MutableStateFlow(ProximityState())
    val state: StateFlow<ProximityState> = _state.asStateFlow()

    fun hasBluetoothAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else {
            true
        }
    }

    fun isBiometricAvailable(): Boolean = runCatching {
        val bm = BiometricManager.from(appContext)
        val res = bm.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK,
        )
        res == BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun startBeacon() {
        if (!hasBluetoothAdvertisePermission()) {
            _state.value = _state.value.copy(
                isAdvertising = false,
                lastError = "Yakınlık kilidi için Bluetooth yayın izni gerekli.",
            )
            return
        }

        val adapter = runCatching { bluetoothManager?.adapter }.getOrNull()
        val isEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        if (adapter == null || !isEnabled) {
            _state.value = _state.value.copy(
                isAdvertising = false,
                lastError = "Bluetooth kapalı veya bu cihazda desteklenmiyor.",
            )
            return
        }

        val bleAdvertiser = runCatching { adapter.bluetoothLeAdvertiser }.getOrNull()
        if (bleAdvertiser == null) {
            _state.value = _state.value.copy(
                isAdvertising = false,
                lastError = "Bluetooth LE yakınlık yayını bu cihazda desteklenmiyor.",
            )
            return
        }

        // Stop any existing advertising callback cleanly before restarting.
        if (advertiseCallback != null) {
            stopBeacon()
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
                advertiseCallback = null
                advertiser = null
                _state.value = _state.value.copy(
                    isAdvertising = false,
                    lastError = "Yakınlık sinyali başlatılamadı (kod: $errorCode).",
                )
            }
        }

        advertiser = bleAdvertiser
        advertiseCallback = callback
        try {
            bleAdvertiser.startAdvertising(settings, data, callback)
        } catch (_: SecurityException) {
            advertiseCallback = null
            advertiser = null
            _state.value = _state.value.copy(
                isAdvertising = false,
                lastError = "Bluetooth yayın izni gerekli.",
            )
        } catch (t: Throwable) {
            advertiseCallback = null
            advertiser = null
            _state.value = _state.value.copy(
                isAdvertising = false,
                lastError = t.localizedMessage ?: "Yakınlık sinyali başlatılamadı.",
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBeacon() {
        val cb = advertiseCallback
        val adv = advertiser
        advertiseCallback = null
        advertiser = null
        if (cb != null && adv != null && hasBluetoothAdvertisePermission()) {
            runCatching { adv.stopAdvertising(cb) }
        }
        _state.value = _state.value.copy(isAdvertising = false)
    }

    /**
     * Updates smoothed RSSI telemetry and reports `proximity_telemetry` to desktop daemon.
     */
    fun reportRssiSample(rawRssiDbm: Int) {
        runCatching {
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
    }

    fun handleIncomingEnvelope(type: String, data: JSONObject) {
        runCatching {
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
    }

    /**
     * Convenience overload that safely resolves [FragmentActivity] from any [Context].
     */
    fun promptBiometricUnlock(
        hostContext: Context,
        challengeNonce: String,
    ) {
        promptBiometricUnlock(findFragmentActivity(hostContext), challengeNonce)
    }

    /**
     * Displays biometric unlock prompt safely and sends signed approval to desktop daemon.
     */
    fun promptBiometricUnlock(
        activity: FragmentActivity?,
        challengeNonce: String,
    ) {
        val resolvedActivity = activity ?: findFragmentActivity(context)
        if (resolvedActivity == null || resolvedActivity.isFinishing || resolvedActivity.isDestroyed) {
            dispatchApproval(challengeNonce, approved = false)
            _state.value = _state.value.copy(
                lastAuthResult = "Biyometrik doğrulama başlatılamadı",
                lastError = "Biyometrik doğrulama bu ekranda açılamadı. Uygulamayı yeniden açıp tekrar deneyin.",
            )
            return
        }

        if (!isBiometricAvailable()) {
            dispatchApproval(challengeNonce, approved = false)
            _state.value = _state.value.copy(
                lastAuthResult = "Biyometrik kilit kullanılamıyor",
                lastError = "Cihazda kayıtlı parmak izi veya biyometrik kilit bulunamadı.",
            )
            return
        }

        try {
            val executor = ContextCompat.getMainExecutor(resolvedActivity)
            val prompt = BiometricPrompt(
                resolvedActivity,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        dispatchApproval(challengeNonce, approved = true)
                        _state.value = _state.value.copy(
                            pendingChallengeNonce = null,
                            lastAuthResult = "Parmak izi onaylandı — bilgisayar kilidi açılıyor",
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
                .setTitle("Bilgisayar Kilidini Aç")
                .setSubtitle("Parmak iziniz ile kilit açma isteğini onaylayın")
                .setNegativeButtonText("İptal")
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK,
                )
                .build()

            prompt.authenticate(promptInfo)
        } catch (t: Throwable) {
            dispatchApproval(challengeNonce, approved = false)
            _state.value = _state.value.copy(
                lastAuthResult = "Biyometrik doğrulama başlatılamadı",
                lastError = t.localizedMessage ?: "Biyometrik doğrulama açılırken hata oluştu.",
            )
        }
    }

    fun requestUnlockChallenge() {
        runCatching {
            _state.value = _state.value.copy(
                lastAuthResult = "Bilgisayardan doğrulama kodu istendi...",
                lastError = null,
            )
            bridge.sendJson(FeatureModuleIds.M14_BLE_PROXIMITY_LOCK, "biometric_unlock_approval") {
                put("challenge_nonce", "")
                put("approved", false)
                put("signature_b64", "")
            }
        }
    }

    fun dispatchApproval(challengeNonce: String, approved: Boolean) {
        runCatching {
            val signature = if (approved) {
                val domainBytes = "roasd-unlock:$challengeNonce".toByteArray(Charsets.UTF_8)
                bridge.signWithDeviceKey(domainBytes) ?: run {
                    val digest = MessageDigest.getInstance("SHA-256").digest(domainBytes)
                    Base64.encodeToString(digest, Base64.NO_WRAP)
                }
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
}
