package com.roasd.mobile.features.m15

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.core.app.NotificationCompat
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
 * Shared persisted Battery Guard settings accessible by both `BatteryThermalMonitor`
 * and `:app`'s `RoasdCoreService`.
 */
object BatteryGuardPrefs {
    private const val PREFS_NAME = "roasd_battery_guard_prefs"
    private const val KEY_ENABLED = "charge_guard_enabled"
    private const val KEY_LIMIT = "charge_limit_percent"

    fun isEnabled(context: Context): Boolean = runCatching {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }.getOrDefault(true)

    fun getLimitPercent(context: Context): Int = runCatching {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LIMIT, 80)
            .coerceIn(70, 95)
    }.getOrDefault(80)

    fun save(context: Context, enabled: Boolean, limitPercent: Int) {
        val clamped = limitPercent.coerceIn(70, 95)
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putInt(KEY_LIMIT, clamped)
                .apply()
        }
    }
}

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

    private val _state = MutableStateFlow(
        BatteryMonitorUiState(
            chargeGuardEnabled = BatteryGuardPrefs.isEnabled(appContext),
            chargeLimitPercent = BatteryGuardPrefs.getLimitPercent(appContext),
        )
    )
    val state: StateFlow<BatteryMonitorUiState> = _state.asStateFlow()

    @Volatile
    private var receiver: BroadcastReceiver? = null

    fun setChargeGuard(enabled: Boolean, limitPercent: Int = _state.value.chargeLimitPercent) {
        val clamped = limitPercent.coerceIn(70, 95)
        evaluator.reset()
        BatteryGuardPrefs.save(appContext, enabled, clamped)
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
            } else if (role == "phone" && data.has("charge_limit_percent") && !data.isNull("charge_limit_percent")) {
                val remoteLimit = data.optInt("charge_limit_percent", 80)
                val enabled = remoteLimit < 100
                val clamped = remoteLimit.coerceIn(70, 95)
                BatteryGuardPrefs.save(appContext, enabled, clamped)
                evaluator.reset()
                _state.value = _state.value.copy(
                    chargeGuardEnabled = enabled,
                    chargeLimitPercent = clamped,
                )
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

            if (evaluation.shouldNotifyNow) {
                postBatteryAlertNotification(evaluation)
            }

            runCatching {
                bridge.sendJson(FeatureModuleIds.M15_BATTERY_THERMAL, "battery_telemetry") {
                    put("device_role", "phone")
                    put("percent", snapshot.percent)
                    put("charging", snapshot.charging)
                    put("current_ma", snapshot.currentMa)
                    put("voltage_mv", snapshot.voltageMv)
                    put("temperature_c", snapshot.temperatureC.toDouble())
                    put("charge_limit_percent", snapshot.chargeLimitPercent ?: 100)
                }
            }
        }
    }

    private fun postBatteryAlertNotification(evaluation: BatteryGuardEvaluation) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "roasd_battery_guard"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "Pil Koruması",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Şarj sınırı ve sıcaklık uyarıları"
                }
                nm.createNotificationChannel(channel)
            }
            val title = when (evaluation.alertKind) {
                BatteryGuardAlertKind.OVERHEAT -> "Yüksek Pil Sıcaklığı"
                BatteryGuardAlertKind.CHARGE_LIMIT_REACHED -> "Şarj Sınırına Ulaşıldı"
                BatteryGuardAlertKind.LOW_BATTERY -> "Düşük Pil Uyarısı"
                BatteryGuardAlertKind.NONE -> return
            }
            val notification = NotificationCompat.Builder(appContext, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(evaluation.message)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(47915 + evaluation.alertKind.ordinal, notification)
        }
    }
}
