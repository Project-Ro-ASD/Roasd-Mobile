package com.roasd.mobile.features.bridge

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fixed local port constants matching `desktop-daemon/crates/roasd-proto/src/lib.rs`.
 */
object RoasdPorts {
    const val DISCOVERY_UDP: Int = 47890
    const val CONTROL_TLS_TCP: Int = 47891
    const val DESKTOP_UI_HTTP: Int = 47892
    const val WEBDAV_FS_HTTP: Int = 47893
    const val SCREEN_STREAM_TCP: Int = 47894
    const val WEBCAM_STREAM_UDP: Int = 47895
    const val AUDIO_BRIDGE_UDP: Int = 47896
}

/**
 * Exact `serde(rename_all = "snake_case")` module identifiers matching Rust `ModuleId`.
 */
object FeatureModuleIds {
    const val M06_SCREEN_MIRROR = "m06_screen_mirror"
    const val M07_VIRTUAL_WEBCAM = "m07_virtual_webcam"
    const val M08_AUDIO_BRIDGE = "m08_audio_bridge"
    const val M09_PIPEWIRE_MIXER = "m09_pipe_wire_mixer"
    const val M10_WAYLAND_INPUT = "m10_wayland_input"
    const val M11_MACRO_DECK_MONITOR = "m11_macro_deck_monitor"
    const val M12_SMART_NOTIFICATIONS = "m12_smart_notifications"
    const val M13_OTP_CAPTURE = "m13_otp_capture"
    const val M14_BLE_PROXIMITY_LOCK = "m14_ble_proximity_lock"
    const val M15_BATTERY_THERMAL = "m15_battery_thermal"
    const val M16_LOCALHOST_TUNNEL = "m16_localhost_tunnel"
    const val M17_SMART_HANDOFF = "m17_smart_handoff"
    const val M18_OFFLINE_OCR_QR = "m18_offline_ocr_qr"
    const val M19_AUTOMATION_ENGINE = "m19_automation_engine"
}

/**
 * Wire-compatible envelope projection received from `:app`'s `RoasdCoreService`.
 *
 * Matches Rust `Envelope` + `#[serde(tag = "type", content = "data", rename_all = "snake_case")]`.
 */
data class FeatureEnvelope(
    val id: String,
    val moduleId: String,
    val type: String,
    val jsonData: String,
    val sourceDevice: String = "",
    val timestampIso: String = "",
) {
    fun dataAsJsonObject(): JSONObject = runCatching { JSONObject(jsonData) }.getOrDefault(JSONObject())
}

/**
 * Decoupled bridge between `:feature-modules` (M06..M19) and `:app`'s `RoasdCoreService`.
 * Zero circular dependencies: `:app` implements this interface and passes it into feature
 * controllers and Compose screens.
 */
interface FeatureBridge {
    /**
     * Dispatches a typed payload matching Rust `Payload` (`{"type": type, "data": <jsonData>}`).
     */
    fun sendPayload(moduleId: String, type: String, jsonData: String)

    /**
     * Stream of incoming envelopes dispatched by Fedora `roasd-daemon` for M06..M19.
     *
     * Hot, buffered (64, DROP_OLDEST) multi-subscriber stream: every collector receives EVERY
     * envelope, so high-frequency telemetry (`system_stats`, `battery_telemetry`) can never
     * overwrite a `mixer_snapshot` or `macro_deck_layout` as a single-slot StateFlow would.
     * Collect with `LaunchedEffect(bridge) { bridge.incomingEvents.collect { env -> ... } }`.
     */
    val incomingEvents: SharedFlow<FeatureEnvelope>

    /**
     * Signs [message] with this phone's persistent Ed25519 device identity key and returns the
     * standard Base64 signature, or `null` when no identity is available (previews/tests).
     * Used by M14 to answer `roasd-unlock:<nonce>` challenges verifiable by the daemon.
     */
    fun signWithDeviceKey(message: ByteArray): String? = null

    /**
     * Currently connected Fedora host IP/hostname (e.g. `192.168.1.42` or `127.0.0.1` over ADB).
     * Used by direct media/UDP/TCP stream engines (M06 port 47894, M07 port 47895, M08 port 47896).
     */
    val peerHostAddress: StateFlow<String>
        get() = MutableStateFlow("127.0.0.1")

    /**
     * Active link connectivity indicator for UI badges and M19 automation triggers.
     */
    val isConnected: StateFlow<Boolean>
        get() = MutableStateFlow(false)
}

/**
 * Convenience extension for sending a [JSONObject] payload via [FeatureBridge].
 */
fun FeatureBridge.sendJson(moduleId: String, type: String, block: JSONObject.() -> Unit) {
    val obj = JSONObject().apply(block)
    sendPayload(moduleId = moduleId, type = type, jsonData = obj.toString())
}

/**
 * Lightweight in-memory bridge useful for Compose previews, offline demo mode, and tests.
 */
class InMemoryFeatureBridge(
    initialHost: String = "127.0.0.1",
    initialConnected: Boolean = false,
) : FeatureBridge {
    private val _incoming = MutableSharedFlow<FeatureEnvelope>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incomingEvents: SharedFlow<FeatureEnvelope> = _incoming.asSharedFlow()

    private val _host = MutableStateFlow(initialHost)
    override val peerHostAddress: StateFlow<String> = _host.asStateFlow()

    private val _connected = MutableStateFlow(initialConnected)
    override val isConnected: StateFlow<Boolean> = _connected.asStateFlow()

    val sentPayloads: MutableList<Triple<String, String, String>> = mutableListOf()

    override fun sendPayload(moduleId: String, type: String, jsonData: String) {
        sentPayloads += Triple(moduleId, type, jsonData)
    }

    fun emitIncoming(envelope: FeatureEnvelope) {
        _incoming.tryEmit(envelope)
    }

    fun setConnection(connected: Boolean, host: String = _host.value) {
        _host.value = host
        _connected.value = connected
    }
}

internal fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key) || !has(key)) null else optString(key)

internal fun JSONObject.optLongOrNull(key: String): Long? =
    if (isNull(key) || !has(key)) null else optLong(key)

internal fun JSONObject.optFloatOrNull(key: String): Float? =
    if (isNull(key) || !has(key)) null else optDouble(key).toFloat()

internal fun JSONArray.toJsonObjectList(): List<JSONObject> =
    List(length()) { idx -> optJSONObject(idx) ?: JSONObject() }
