package com.roasd.mobile.features.m15

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.math.abs

enum class BatteryGuardAlertKind {
    NONE,
    CHARGE_LIMIT_REACHED,
    OVERHEAT,
    LOW_BATTERY,
}

data class BatteryTelemetrySnapshot(
    val deviceRole: String = "phone", // phone | laptop
    val percent: Int = 0,
    val charging: Boolean = false,
    val currentMa: Int = 0,
    val voltageMv: Int = 0,
    val temperatureC: Float = 25f,
    val chargeLimitPercent: Int? = 80,
)

data class BatteryGuardEvaluation(
    val alertKind: BatteryGuardAlertKind,
    val shouldNotifyNow: Boolean,
    val message: String,
)

/**
 * Pure Kotlin 80% Battery Protection & thermal guard logic (directly unit-tested).
 */
class BatteryGuardEvaluator(
    val overheatThresholdC: Float = 42.0f,
    val lowBatteryThresholdPercent: Int = 15,
    val chargeLimitHysteresisPercent: Int = 3,
) {
    private var chargeLimitNotified: Boolean = false

    fun reset() {
        chargeLimitNotified = false
    }

    fun evaluate(snapshot: BatteryTelemetrySnapshot): BatteryGuardEvaluation {
        val limit = snapshot.chargeLimitPercent

        // Reset hysteresis once unplugged or discharged below (limit - hysteresis)
        if (limit == null || !snapshot.charging || snapshot.percent <= (limit - chargeLimitHysteresisPercent)) {
            chargeLimitNotified = false
        }

        if (snapshot.temperatureC >= overheatThresholdC) {
            return BatteryGuardEvaluation(
                alertKind = BatteryGuardAlertKind.OVERHEAT,
                shouldNotifyNow = true,
                message = "Yüksek pil sıcaklığı: ${"%.1f".format(snapshot.temperatureC)}°C (≥${overheatThresholdC.toInt()}°C)",
            )
        }

        if (limit != null && snapshot.charging && snapshot.percent >= limit) {
            val triggerNow = !chargeLimitNotified
            chargeLimitNotified = true
            return BatteryGuardEvaluation(
                alertKind = BatteryGuardAlertKind.CHARGE_LIMIT_REACHED,
                shouldNotifyNow = triggerNow,
                message = "Pil koruması %$limit hedefine ulaşıldı (%${snapshot.percent}) — şarjı çıkarabilirsiniz.",
            )
        }

        if (!snapshot.charging && snapshot.percent in 1..lowBatteryThresholdPercent) {
            return BatteryGuardEvaluation(
                alertKind = BatteryGuardAlertKind.LOW_BATTERY,
                shouldNotifyNow = true,
                message = "Düşük pil seviyesi: %${snapshot.percent}",
            )
        }

        return BatteryGuardEvaluation(
            alertKind = BatteryGuardAlertKind.NONE,
            shouldNotifyNow = false,
            message = if (snapshot.charging) "Şarj oluyor (%${snapshot.percent})" else "Normal çalışma",
        )
    }

    companion object {
        /**
         * Normalizes Android `BATTERY_PROPERTY_CURRENT_NOW` across devices reporting µA vs mA.
         */
        fun normalizeCurrentToMa(rawCurrentNow: Int): Int {
            if (rawCurrentNow == Int.MIN_VALUE) return 0
            return if (abs(rawCurrentNow) > 20_000) rawCurrentNow / 1000 else rawCurrentNow
        }
    }
}

data class BatteryMonitorUiState(
    val phone: BatteryTelemetrySnapshot = BatteryTelemetrySnapshot(deviceRole = "phone"),
    val laptop: BatteryTelemetrySnapshot? = null,
    val guardEvaluation: BatteryGuardEvaluation = BatteryGuardEvaluation(
        alertKind = BatteryGuardAlertKind.NONE,
        shouldNotifyNow = false,
        message = "İzleme hazır",
    ),
    val chargeGuardEnabled: Boolean = true,
    val chargeLimitPercent: Int = 80,
)

/**
 * Live `BatteryManager` + Thermal + Charge Guard monitor hardened for Android 14–17.
 */
class BatteryThermalMonitor(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val appContext: Context = context.applicationContext
    private val batteryManager: BatteryManager? =
        runCatching { appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager }.getOrNull()
    private val evaluator = BatteryGuardEvaluator()

    private val _state = MutableStateFlow(BatteryMonitorUiState())
    val state: StateFlow<BatteryMonitorUiState> = _state.asStateFlow()

    @Volatile
    private var receiver: BroadcastReceiver? = null

    fun setChargeGuard(enabled: Boolean, limitPercent: Int = _state.value.chargeLimitPercent) {
        val clamped = limitPercent.coerceIn(70, 95)
        evaluator.reset()
        _state.value = _state.value.copy(
            chargeGuardEnabled = enabled,
            chargeLimitPercent = clamped,
        )
        pollNowAndDispatch()
    }

    fun startMonitoring() {
        if (receiver != null) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val br = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                processBatteryIntent(intent)
            }
        }
        receiver = br
        val sticky = try {
            ContextCompat.registerReceiver(
                appContext,
                br,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (_: Throwable) {
            receiver = null
            null
        }

        if (sticky != null) {
            processBatteryIntent(sticky)
        } else {
            pollNowAndDispatch()
        }
    }

    fun stopMonitoring() {
        val current = receiver
        receiver = null
        if (current != null) {
            try {
                appContext.unregisterReceiver(current)
            } catch (_: IllegalArgumentException) {
                // Already unregistered — safe to ignore.
            } catch (_: Throwable) {
                // Prevent teardown crashes on any Android version.
            }
        }
    }

    fun pollNowAndDispatch() {
        val sticky = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (sticky != null) {
            processBatteryIntent(sticky)
        }
    }

    fun handleIncomingTelemetry(data: JSONObject) {
        runCatching {
            val role = data.optString("device_role", "laptop")
            if (role == "laptop") {
                val laptopSnap = BatteryTelemetrySnapshot(
                    deviceRole = "laptop",
                    percent = data.optInt("percent", 0).coerceIn(0, 100),
                    charging = data.optBoolean("charging", false),
                    currentMa = data.optInt("current_ma", 0),
                    voltageMv = data.optInt("voltage_mv", 0),
                    temperatureC = data.optDouble("temperature_c", 0.0).toFloat(),
                    chargeLimitPercent = if (data.isNull("charge_limit_percent")) null else data.optInt("charge_limit_percent"),
                )
                _state.value = _state.value.copy(laptop = laptopSnap)
            }
        }
    }

    private fun processBatteryIntent(intent: Intent) {
        runCatching {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = if (level >= 0) {
                ((level * 100) / scale).coerceIn(0, 100)
            } else {
                runCatching {
                    batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
                }.getOrDefault(0).coerceIn(0, 100)
            }

            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL

            val rawCurrent = runCatching {
                batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
            }.getOrDefault(0)
            val currentMa = BatteryGuardEvaluator.normalizeCurrentToMa(rawCurrent)
            val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
            val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250)
            val tempC = tempTenths / 10.0f

            val limit = if (_state.value.chargeGuardEnabled) _state.value.chargeLimitPercent else null
            val snapshot = BatteryTelemetrySnapshot(
                deviceRole = "phone",
                percent = pct,
                charging = charging,
                currentMa = currentMa,
                voltageMv = voltageMv,
                temperatureC = tempC,
                chargeLimitPercent = limit,
            )

            val evaluation = evaluator.evaluate(snapshot)
            _state.value = _state.value.copy(
                phone = snapshot,
                guardEvaluation = evaluation,
            )

            runCatching {
                bridge.sendJson(FeatureModuleIds.M15_BATTERY_THERMAL, "battery_telemetry") {
                    put("device_role", "phone")
                    put("percent", snapshot.percent)
                    put("charging", snapshot.charging)
                    put("current_ma", snapshot.currentMa)
                    put("voltage_mv", snapshot.voltageMv)
                    put("temperature_c", snapshot.temperatureC.toDouble())
                    put("charge_limit_percent", snapshot.chargeLimitPercent ?: JSONObject.NULL)
                }
            }
        }
    }
}
