package com.roasd.mobile.features.m19

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.bridge.toJsonObjectList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class LocalAutomationRule(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val trigger: String,
    val action: String,
    val paramsJson: String = "{}",
)

data class TriggerLogEntry(
    val ruleId: String,
    val trigger: String,
    val actionSummary: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class AutomationState(
    val rules: List<LocalAutomationRule> = DefaultAutomationRules,
    val inPhoneCall: Boolean = false,
    val isWatchingTriggers: Boolean = false,
    val recentTriggers: List<TriggerLogEntry> = emptyList(),
)

val DefaultAutomationRules: List<LocalAutomationRule> = listOf(
    LocalAutomationRule(
        id = "rule_call_duck_audio",
        name = "Çağrı Gelince Bilgisayar Sesini %15'e Kıs",
        enabled = true,
        trigger = "incoming_call",
        action = "duck_audio_and_pause_media",
        paramsJson = """{"volume_percent":15,"pause_mpris":true}""",
    ),
    LocalAutomationRule(
        id = "rule_call_restore_audio",
        name = "Çağrı Bitince Bilgisayar Sesini Geri Yükle",
        enabled = true,
        trigger = "call_ended",
        action = "restore_audio_and_resume_media",
        paramsJson = """{"resume_mpris":true}""",
    ),
    LocalAutomationRule(
        id = "rule_fullscreen_dnd_on",
        name = "Bilgisayar Tam Ekrandayken Sessiz Modu Aç",
        enabled = true,
        trigger = "fullscreen_entered",
        action = "set_phone_dnd",
        paramsJson = """{"enabled":true}""",
    ),
    LocalAutomationRule(
        id = "rule_fullscreen_dnd_off",
        name = "Tam Ekrandan Çıkınca Sessiz Modu Kapat",
        enabled = true,
        trigger = "fullscreen_exited",
        action = "set_phone_dnd",
        paramsJson = """{"enabled":false}""",
    ),
    LocalAutomationRule(
        id = "rule_device_connected_cmd",
        name = "Bağlantı Kurulunca Bildirim Gönder",
        enabled = false,
        trigger = "device_connected",
        action = "run_command",
        paramsJson = """{"command":"notify-send 'Roasd-Mobile' 'Telefon bağlandı'"}""",
    ),
)

/**
 * Local Event-Action Automation Trigger manager.
 *
 * Monitors phone call state (`TelephonyCallback.CallStateListener` on API 31+ when
 * `READ_PHONE_STATE` is granted, plus `AudioManager.MODE_IN_CALL` fallback) and link
 * connection changes, dispatching `automation_trigger_fired` and `automation_rule_sync`.
 */
class AutomationTriggersManager(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val telephonyManager: TelephonyManager? =
        runCatching { appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }.getOrNull()
    private val audioManager: AudioManager? =
        runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()

    private val _state = MutableStateFlow(AutomationState())
    val state: StateFlow<AutomationState> = _state.asStateFlow()

    @Volatile
    private var telephonyCallback: Any? = null

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var connectionWatchJob: Job? = null

    @Volatile
    private var lastConnectedState: Boolean? = null

    fun hasReadPhoneStatePermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun startWatching() {
        val tm = telephonyManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            tm != null &&
            telephonyCallback == null &&
            hasReadPhoneStatePermission()
        ) {
            runCatching { registerApi31CallStateCallback(tm) }
        }

        if (_state.value.isWatchingTriggers) return
        _state.value = _state.value.copy(isWatchingTriggers = true)

        // AudioManager.MODE_IN_CALL monitor works safely even without READ_PHONE_STATE permission
        pollJob = scope.launch {
            while (isActive) {
                val mode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
                    .getOrDefault(AudioManager.MODE_NORMAL)
                val activeCall = mode == AudioManager.MODE_IN_CALL ||
                    mode == AudioManager.MODE_IN_COMMUNICATION ||
                    mode == AudioManager.MODE_RINGTONE
                updateCallState(activeCall)
                delay(1500L)
            }
        }

        // Watch desktop connection transitions
        connectionWatchJob = scope.launch {
            bridge.isConnected.collect { connected ->
                val prev = lastConnectedState
                lastConnectedState = connected
                if (prev == false && connected) {
                    fireMatchingTrigger(
                        trigger = "device_connected",
                        summary = "Telefon bilgisayara bağlandı",
                    )
                } else if (prev == true && !connected) {
                    fireMatchingTrigger(
                        trigger = "device_disconnected",
                        summary = "Bilgisayar bağlantısı kesildi",
                    )
                }
            }
        }
    }

    fun stopWatching() {
        val currentPoll = pollJob
        val currentConn = connectionWatchJob
        pollJob = null
        connectionWatchJob = null
        runCatching { currentPoll?.cancel() }
        runCatching { currentConn?.cancel() }

        val existingCb = telephonyCallback
        telephonyCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && existingCb is TelephonyCallback) {
            try {
                telephonyManager?.unregisterTelephonyCallback(existingCb)
            } catch (_: IllegalArgumentException) {
                // Callback was not registered — safe to ignore.
            } catch (_: Throwable) {
                // Prevent teardown crash.
            }
        }
        _state.value = _state.value.copy(isWatchingTriggers = false)
    }

    fun toggleRule(ruleId: String, enabled: Boolean) {
        val updated = _state.value.rules.map { rule ->
            if (rule.id == ruleId) rule.copy(enabled = enabled) else rule
        }
        _state.value = _state.value.copy(rules = updated)
        syncRulesToFedora(updated)
    }

    fun syncRulesToFedora(rules: List<LocalAutomationRule> = _state.value.rules) {
        runCatching {
            val arr = JSONArray()
            rules.forEach { r ->
                arr.put(
                    JSONObject().apply {
                        put("id", r.id)
                        put("name", r.name)
                        put("enabled", r.enabled)
                        put("trigger", r.trigger)
                        put("action", r.action)
                        put("params", runCatching { JSONObject(r.paramsJson) }.getOrDefault(JSONObject()))
                    },
                )
            }
            bridge.sendJson(FeatureModuleIds.M19_AUTOMATION_ENGINE, "automation_rule_sync") {
                put("rules", arr)
            }
        }
    }

    fun handleIncomingEnvelope(type: String, data: JSONObject) {
        runCatching {
            when (type) {
                "automation_rule_sync" -> {
                    val arr = data.optJSONArray("rules") ?: return
                    val parsed = arr.toJsonObjectList().map { obj ->
                        LocalAutomationRule(
                            id = obj.optString("id"),
                            name = obj.optString("name"),
                            enabled = obj.optBoolean("enabled", true),
                            trigger = obj.optString("trigger"),
                            action = obj.optString("action"),
                            paramsJson = obj.optJSONObject("params")?.toString() ?: "{}",
                        )
                    }
                    if (parsed.isNotEmpty()) {
                        _state.value = _state.value.copy(rules = parsed)
                    }
                }
                "automation_trigger_fired" -> {
                    val entry = TriggerLogEntry(
                        ruleId = data.optString("rule_id"),
                        trigger = data.optString("trigger"),
                        actionSummary = data.optString("action_summary"),
                    )
                    _state.value = _state.value.copy(
                        recentTriggers = (listOf(entry) + _state.value.recentTriggers).take(20),
                    )
                }
            }
        }
    }

    fun simulateCallAudioDuckTest() {
        fireMatchingTrigger(
            trigger = "incoming_call",
            summary = "Çağrı algılandı — bilgisayar sesi %15'e kısılıyor",
        )
    }

    internal fun updateCallState(isInCall: Boolean) {
        val prev = _state.value.inPhoneCall
        if (prev == isInCall) return
        _state.value = _state.value.copy(inPhoneCall = isInCall)
        if (isInCall) {
            fireMatchingTrigger(
                trigger = "incoming_call",
                summary = "Çağrı aktif — bilgisayar sesi %15'e kısıldı",
            )
        } else {
            fireMatchingTrigger(
                trigger = "call_ended",
                summary = "Çağrı sonlandı — bilgisayar sesi geri yüklendi",
            )
        }
    }

    private fun fireMatchingTrigger(trigger: String, summary: String) {
        val matchingRules = _state.value.rules.filter { it.enabled && it.trigger == trigger }
        matchingRules.forEach { rule ->
            runCatching {
                bridge.sendJson(FeatureModuleIds.M19_AUTOMATION_ENGINE, "automation_trigger_fired") {
                    put("rule_id", rule.id)
                    put("trigger", trigger)
                    put("action_summary", summary)
                }
            }
            val entry = TriggerLogEntry(rule.id, trigger, summary)
            _state.value = _state.value.copy(
                recentTriggers = (listOf(entry) + _state.value.recentTriggers).take(20),
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun registerApi31CallStateCallback(tm: TelephonyManager) {
        if (!hasReadPhoneStatePermission()) return
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                val active = state == TelephonyManager.CALL_STATE_RINGING ||
                    state == TelephonyManager.CALL_STATE_OFFHOOK
                updateCallState(active)
            }
        }
        try {
            tm.registerTelephonyCallback(appContext.mainExecutor, cb)
            telephonyCallback = cb
        } catch (_: SecurityException) {
            telephonyCallback = null
        } catch (_: Throwable) {
            telephonyCallback = null
        }
    }
}
