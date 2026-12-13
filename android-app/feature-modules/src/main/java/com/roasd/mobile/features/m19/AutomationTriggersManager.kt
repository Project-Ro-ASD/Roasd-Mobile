package com.roasd.mobile.features.m19

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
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
        id = "call_audio_duck",
        name = "Çağrı Gelince Fedora Sesini %15'e Kıs (Audio Ducking)",
        enabled = true,
        trigger = "phone_call_started",
        action = "duck_pipewire_audio",
        paramsJson = """{"duck_volume":0.15,"pause_mpris":true}""",
    ),
    LocalAutomationRule(
        id = "call_audio_restore",
        name = "Çağrı Bitince Fedora Sesini Geri Yükle",
        enabled = true,
        trigger = "phone_call_ended",
        action = "restore_pipewire_audio",
        paramsJson = """{"resume_mpris":true}""",
    ),
    LocalAutomationRule(
        id = "fullscreen_dnd",
        name = "Fedora Tam Ekran Sunum/Oyunda S24 FE DND Aç",
        enabled = true,
        trigger = "fedora_fullscreen_entered",
        action = "enable_phone_dnd",
        paramsJson = """{}""",
    ),
    LocalAutomationRule(
        id = "connected_dropzone",
        name = "Bağlantı Kurulunca Drop Zone Senkronize Et",
        enabled = true,
        trigger = "device_connected",
        action = "sync_drop_zone",
        paramsJson = """{}""",
    ),
)

/**
 * M19: Local Event-Action Automation Trigger manager.
 *
 * Monitors Samsung Galaxy S24 FE phone call state (`TelephonyCallback.CallStateListener` on API 31+
 * plus `AudioManager.MODE_IN_CALL` fallback) and link connection changes, dispatching
 * `automation_trigger_fired` and `automation_rule_sync` to Fedora `roasd-smart`.
 */
class AutomationTriggersManager(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _state = MutableStateFlow(AutomationState())
    val state: StateFlow<AutomationState> = _state.asStateFlow()

    private var telephonyCallback: Any? = null
    private var pollJob: Job? = null
    private var connectionWatchJob: Job? = null
    private var lastConnectedState: Boolean? = null

    @SuppressLint("MissingPermission")
    fun startWatching() {
        if (_state.value.isWatchingTriggers) return
        _state.value = _state.value.copy(isWatchingTriggers = true)

        val tm = telephonyManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && tm != null) {
            runCatching {
                registerApi31CallStateCallback(tm)
            }
        }

        // AudioManager.MODE_IN_CALL monitor works even without READ_PHONE_STATE permission
        pollJob = scope.launch {
            while (isActive) {
                val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                val activeCall = mode == AudioManager.MODE_IN_CALL ||
                    mode == AudioManager.MODE_IN_COMMUNICATION ||
                    mode == AudioManager.MODE_RINGTONE
                updateCallState(activeCall)
                delay(1500L)
            }
        }

        // Watch Fedora connection transitions
        connectionWatchJob = scope.launch {
            bridge.isConnected.collect { connected ->
                val prev = lastConnectedState
                lastConnectedState = connected
                if (prev == false && connected) {
                    fireMatchingTrigger(
                        trigger = "device_connected",
                        summary = "S24 FE Fedora'ya bağlandı — otomatik senkronizasyon tetiklendi",
                    )
                }
            }
        }
    }

    fun stopWatching() {
        pollJob?.cancel()
        pollJob = null
        connectionWatchJob?.cancel()
        connectionWatchJob = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = telephonyCallback as? TelephonyCallback
            if (cb != null) {
                runCatching { telephonyManager?.unregisterTelephonyCallback(cb) }
            }
        }
        telephonyCallback = null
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

    fun handleIncomingEnvelope(type: String, data: JSONObject) {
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

    fun simulateCallAudioDuckTest() {
        fireMatchingTrigger(
            trigger = "phone_call_started",
            summary = "Test: Gelen çağrı algılandı → Fedora PipeWire sesi %15'e kısılıyor",
        )
    }

    internal fun updateCallState(isInCall: Boolean) {
        val prev = _state.value.inPhoneCall
        if (prev == isInCall) return
        _state.value = _state.value.copy(inPhoneCall = isInCall)
        if (isInCall) {
            fireMatchingTrigger(
                trigger = "phone_call_started",
                summary = "S24 FE çağrı aktif → Fedora PipeWire Audio Ducking (%15) tetiklendi",
            )
        } else {
            fireMatchingTrigger(
                trigger = "phone_call_ended",
                summary = "S24 FE çağrı sonlandı → Fedora PipeWire sesi geri yükleniyor",
            )
        }
    }

    private fun fireMatchingTrigger(trigger: String, summary: String) {
        val matchingRules = _state.value.rules.filter { it.enabled && it.trigger == trigger }
        matchingRules.forEach { rule ->
            bridge.sendJson(FeatureModuleIds.M19_AUTOMATION_ENGINE, "automation_trigger_fired") {
                put("rule_id", rule.id)
                put("trigger", trigger)
                put("action_summary", summary)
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
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                val active = state == TelephonyManager.CALL_STATE_RINGING ||
                    state == TelephonyManager.CALL_STATE_OFFHOOK
                updateCallState(active)
            }
        }
        telephonyCallback = cb
        tm.registerTelephonyCallback(context.mainExecutor, cb)
    }
}
