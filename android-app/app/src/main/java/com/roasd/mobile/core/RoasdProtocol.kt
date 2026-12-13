package com.roasd.mobile.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.UUID

/**
 * Fixed local port assignments shared between Fedora daemon (`roasd-proto::ports`)
 * and the Samsung Galaxy S24 FE Android host app.
 */
object RoasdPorts {
    const val DISCOVERY_UDP: Int = 47890
    const val CONTROL_TLS_TCP: Int = 47891
    const val DESKTOP_UI_HTTP: Int = 47892
    const val WEBDAV_FS_HTTP: Int = 47893
    const val SCREEN_STREAM_TCP: Int = 47894
    const val WEBCAM_STREAM_UDP: Int = 47895
    const val AUDIO_BRIDGE_UDP: Int = 47896

    const val MDNS_SERVICE_TYPE: String = "_roasd._tcp."
    const val PROTOCOL_VERSION: Int = 1

    val ALL_PORTS: List<Int> = listOf(
        DISCOVERY_UDP,
        CONTROL_TLS_TCP,
        DESKTOP_UI_HTTP,
        WEBDAV_FS_HTTP,
        SCREEN_STREAM_TCP,
        WEBCAM_STREAM_UDP,
        AUDIO_BRIDGE_UDP
    )
}

/**
 * Shared kotlinx.serialization JSON configuration aligned with Rust `serde_json`.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object RoasdJson {
    val codec: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }
}

/**
 * Unique identifier for all 20 Roasd-Mobile integration modules.
 * Serialized names match `roasd_proto::ModuleId` (`#[serde(rename_all = "snake_case")]`) byte-for-byte.
 */
@Serializable
enum class ModuleId(
    val number: Int,
    val wireName: String,
    val title: String,
    val category: String
) {
    @SerialName("m01_multi_transport")
    M01MultiTransport(1, "m01_multi_transport", "Multi-Transport Fallback (Wi-Fi / BT / USB-ADB)", "A"),

    @SerialName("m02_resumable_transfer")
    M02ResumableTransfer(2, "m02_resumable_transfer", "Resumable Chunked File Transfer", "A"),

    @SerialName("m03_drop_zone_sync")
    M03DropZoneSync(3, "m03_drop_zone_sync", "Bidirectional Drop Zone Folder Sync", "A"),

    @SerialName("m04_live_filesystem")
    M04LiveFilesystem(4, "m04_live_filesystem", "Live Filesystem Mount (WebDAV/FUSE)", "A"),

    @SerialName("m05_smart_clipboard")
    M05SmartClipboard(5, "m05_smart_clipboard", "Smart Rich Clipboard & Privacy Filter", "A"),

    @SerialName("m06_screen_mirror")
    M06ScreenMirror(6, "m06_screen_mirror", "Low-Latency Screen & App Mirror (DeX-like)", "B"),

    @SerialName("m07_virtual_webcam")
    M07VirtualWebcam(7, "m07_virtual_webcam", "S24 FE Virtual Webcam (v4l2loopback)", "B"),

    @SerialName("m08_audio_bridge")
    M08AudioBridge(8, "m08_audio_bridge", "Bidirectional Opus Audio Bridge", "B"),

    @SerialName("m09_pipe_wire_mixer")
    M09PipeWireMixer(9, "m09_pipe_wire_mixer", "Per-App PipeWire Audio Mixer", "B"),

    @SerialName("m10_wayland_input")
    M10WaylandInput(10, "m10_wayland_input", "Wayland Multi-Touch Touchpad & Gyro Pointer", "B"),

    @SerialName("m11_macro_deck_monitor")
    M11MacroDeckMonitor(11, "m11_macro_deck_monitor", "Touch Macro Deck & System Monitor", "B"),

    @SerialName("m12_smart_notifications")
    M12SmartNotifications(12, "m12_smart_notifications", "DND Sync & Rich Notification Archive", "C"),

    @SerialName("m13_otp_capture")
    M13OtpCapture(13, "m13_otp_capture", "Operator-Free 2FA/OTP Capture", "C"),

    @SerialName("m14_ble_proximity_lock")
    M14BleProximityLock(14, "m14_ble_proximity_lock", "BLE Proximity & Biometric Lock/Unlock", "C"),

    @SerialName("m15_battery_thermal")
    M15BatteryThermal(15, "m15_battery_thermal", "Battery, Thermal & 80% Charge Guard", "C"),

    @SerialName("m16_localhost_tunnel")
    M16LocalhostTunnel(16, "m16_localhost_tunnel", "One-Click Localhost Port Tunnel", "D"),

    @SerialName("m17_smart_handoff")
    M17SmartHandoff(17, "m17_smart_handoff", "Timestamped Handoff & Reading Queue", "D"),

    @SerialName("m18_offline_ocr_qr")
    M18OfflineOcrQr(18, "m18_offline_ocr_qr", "Offline On-Device OCR & QR Injector", "D"),

    @SerialName("m19_automation_engine")
    M19AutomationEngine(19, "m19_automation_engine", "Local Event-Action Automation Engine", "D"),

    @SerialName("m20_security_diagnostics")
    M20SecurityDiagnostics(20, "m20_security_diagnostics", "firewalld Diagnostics & QR TLS/Ed25519 Pairing", "E");

    companion object {
        fun fromWireName(name: String): ModuleId? {
            val normalized = name.trim().lowercase()
            return entries.firstOrNull {
                it.wireName == normalized ||
                    it.name.equals(normalized, ignoreCase = true) ||
                    "m%02d".format(it.number) == normalized ||
                    (normalized == "m09_pipewire_mixer" && it == M09PipeWireMixer)
            }
        }
    }
}

/**
 * Active transport channel matching `roasd_proto::TransportKind`.
 */
@Serializable
enum class TransportKind(val label: String) {
    @SerialName("wifi_lan")
    WifiLan("Wi-Fi LAN"),

    @SerialName("bluetooth_rfcomm")
    BluetoothRfcomm("Bluetooth RFCOMM"),

    @SerialName("bluetooth_ble")
    BluetoothBle("Bluetooth LE"),

    @SerialName("usb_adb")
    UsbAdb("USB-ADB")
}

/**
 * Module lifecycle state matching `roasd_proto::ModuleState`.
 */
@Serializable
enum class ModuleState {
    @SerialName("inactive")
    Inactive,

    @SerialName("ready")
    Ready,

    @SerialName("active")
    Active,

    @SerialName("degraded")
    Degraded,

    @SerialName("error")
    Error
}

@Serializable
data class ModuleStatusSnapshot(
    val id: ModuleId,
    val state: ModuleState,
    val enabled: Boolean = true,
    val summary: String = ""
)

@Serializable
data class DeviceInfo(
    @SerialName("device_id") val deviceId: String,
    val name: String,
    val os: String,
    val model: String,
    @SerialName("public_key_b64") val publicKeyB64: String,
    val fingerprint: String,
    @SerialName("protocol_version") val protocolVersion: Int = RoasdPorts.PROTOCOL_VERSION
)

@Serializable
data class PairingQrPayload(
    @SerialName("device_id") val deviceId: String,
    val name: String,
    @SerialName("host_ips") val hostIps: List<String>,
    val port: Int = RoasdPorts.CONTROL_TLS_TCP,
    @SerialName("public_key_b64") val publicKeyB64: String,
    val fingerprint: String,
    @SerialName("pairing_nonce") val pairingNonce: String,
    @SerialName("expires_at") val expiresAt: String
)

/**
 * Wire payload matching Rust `#[serde(tag = "type", content = "data", rename_all = "snake_case")]`.
 */
@Serializable
data class Payload(
    val type: String,
    val data: JsonElement = JsonObject(emptyMap())
) {
    inline fun <reified T> decodeData(): T = RoasdJson.codec.decodeFromJsonElement(data)

    companion object {
        inline fun <reified T> of(type: String, value: T): Payload =
            Payload(type = type, data = RoasdJson.codec.encodeToJsonElement(value))

        fun fromRawJson(type: String, jsonData: String): Payload {
            val trimmed = jsonData.trim()
            val element = if (trimmed.isEmpty()) {
                JsonObject(emptyMap())
            } else {
                RoasdJson.codec.parseToJsonElement(trimmed)
            }
            return Payload(type = type, data = element)
        }
    }
}

/**
 * Top-level JSON control/data envelope matching `roasd_proto::Envelope`.
 */
@Serializable
data class Envelope(
    val id: String = UUID.randomUUID().toString(),
    val module: ModuleId,
    @SerialName("source_device") val sourceDevice: String,
    @SerialName("target_device") val targetDevice: String? = null,
    val timestamp: String = Instant.now().toString(),
    val payload: Payload
) {
    companion object {
        fun create(
            module: ModuleId,
            sourceDevice: String,
            payload: Payload,
            targetDevice: String? = null
        ): Envelope = Envelope(
            id = UUID.randomUUID().toString(),
            module = module,
            sourceDevice = sourceDevice,
            targetDevice = targetDevice,
            timestamp = Instant.now().toString(),
            payload = payload
        )
    }
}

// =============================================================================
// Typed Payload Data Models matching `desktop-daemon/crates/roasd-proto/src/envelope.rs`
// =============================================================================

object PayloadTypes {
    const val HELLO = "hello"
    const val PING = "ping"
    const val PONG = "pong"
    const val TRANSPORT_SWITCH_REQUEST = "transport_switch_request"
    const val PAIR_REQUEST = "pair_request"
    const val PAIR_RESPONSE = "pair_response"
    const val DIAGNOSTICS_REPORT = "diagnostics_report"

    const val TRANSFER_OFFER = "transfer_offer"
    const val TRANSFER_RESUME_ACK = "transfer_resume_ack"
    const val TRANSFER_CHUNK_META = "transfer_chunk_meta"
    const val TRANSFER_COMPLETE = "transfer_complete"

    const val SYNC_MANIFEST = "sync_manifest"
    const val SYNC_FILE_CHANGED = "sync_file_changed"
    const val FILESYSTEM_MOUNT_INFO = "filesystem_mount_info"
    const val CLIPBOARD_UPDATE = "clipboard_update"

    const val SCREEN_MIRROR_CONTROL = "screen_mirror_control"
    const val WEBCAM_CONTROL = "webcam_control"
    const val AUDIO_BRIDGE_CONTROL = "audio_bridge_control"
    const val MIXER_SNAPSHOT = "mixer_snapshot"
    const val MIXER_SET_STREAM = "mixer_set_stream"
    const val INPUT_POINTER = "input_pointer"
    const val INPUT_GYRO_LASER = "input_gyro_laser"
    const val INPUT_KEYBOARD = "input_keyboard"
    const val SYSTEM_STATS = "system_stats"
    const val MACRO_TRIGGER = "macro_trigger"
    const val MACRO_DECK_LAYOUT = "macro_deck_layout"
    const val DND_STATE = "dnd_state"
    const val NOTIFICATION_EVENT = "notification_event"
    const val NOTIFICATION_REPLY = "notification_reply"
    const val OTP_DETECTED = "otp_detected"
    const val PROXIMITY_TELEMETRY = "proximity_telemetry"
    const val BIOMETRIC_UNLOCK_APPROVAL = "biometric_unlock_approval"
    const val BATTERY_TELEMETRY = "battery_telemetry"
    const val TUNNEL_CONTROL = "tunnel_control"
    const val HANDOFF_ITEM = "handoff_item"
    const val OCR_QR_RESULT = "ocr_qr_result"
    const val AUTOMATION_RULE_SYNC = "automation_rule_sync"
    const val AUTOMATION_TRIGGER_FIRED = "automation_trigger_fired"
}

@Serializable
data class PingData(
    val seq: Long,
    @SerialName("sent_unix_ms") val sentUnixMs: Long
)

@Serializable
data class PongData(
    val seq: Long,
    @SerialName("sent_unix_ms") val sentUnixMs: Long,
    @SerialName("recv_unix_ms") val recvUnixMs: Long
)

@Serializable
data class TransportSwitchRequestData(
    val preferred: TransportKind,
    val reason: String
)

@Serializable
data class PairRequestData(
    val device: DeviceInfo,
    val nonce: String,
    @SerialName("signature_b64") val signatureB64: String
)

@Serializable
data class PairResponseData(
    val accepted: Boolean,
    val device: DeviceInfo,
    @SerialName("signature_b64") val signatureB64: String
)

@Serializable
data class DiagnosticsReportData(
    @SerialName("firewalld_ok") val firewalldOk: Boolean,
    @SerialName("open_ports") val openPorts: List<Int>,
    @SerialName("active_transport") val activeTransport: TransportKind,
    @SerialName("rtt_ms") val rttMs: Float,
    @SerialName("jitter_ms") val jitterMs: Float,
    @SerialName("bandwidth_mbps") val bandwidthMbps: Float
)

@Serializable
data class TransferOfferData(
    @SerialName("transfer_id") val transferId: String,
    @SerialName("relative_path") val relativePath: String,
    @SerialName("total_bytes") val totalBytes: Long,
    @SerialName("chunk_size") val chunkSize: Int,
    @SerialName("sha256_hex") val sha256Hex: String
)

@Serializable
data class TransferResumeAckData(
    @SerialName("transfer_id") val transferId: String,
    @SerialName("resume_offset") val resumeOffset: Long,
    val accepted: Boolean
)

@Serializable
data class TransferChunkMetaData(
    @SerialName("transfer_id") val transferId: String,
    val offset: Long,
    val length: Int,
    @SerialName("data_b64") val dataB64: String
)

@Serializable
data class TransferCompleteData(
    @SerialName("transfer_id") val transferId: String,
    @SerialName("verified_sha256") val verifiedSha256: Boolean
)

@Serializable
data class SyncEntry(
    @SerialName("relative_path") val relativePath: String,
    @SerialName("sha256_hex") val sha256Hex: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("modified_unix_ms") val modifiedUnixMs: Long
)

@Serializable
data class SyncManifestData(
    @SerialName("zone_name") val zoneName: String,
    val entries: List<SyncEntry>
)

@Serializable
data class SyncFileChangedData(
    @SerialName("zone_name") val zoneName: String,
    @SerialName("relative_path") val relativePath: String,
    @SerialName("sha256_hex") val sha256Hex: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val deleted: Boolean
)

@Serializable
data class FilesystemMountInfoData(
    @SerialName("webdav_url") val webdavUrl: String,
    @SerialName("auth_token") val authToken: String,
    @SerialName("root_label") val rootLabel: String,
    @SerialName("read_only") val readOnly: Boolean
)

@Serializable
data class ClipboardUpdateData(
    @SerialName("entry_id") val entryId: String = UUID.randomUUID().toString(),
    @SerialName("mime_type") val mimeType: String,
    val text: String? = null,
    @SerialName("image_b64") val imageB64: String? = null,
    val sensitive: Boolean = false,
    @SerialName("source_app") val sourceApp: String? = null
)

@Serializable
data class NotificationEventData(
    @SerialName("notif_id") val notifId: String,
    @SerialName("app_name") val appName: String,
    @SerialName("package_name") val packageName: String,
    val title: String,
    val body: String,
    @SerialName("thumbnail_b64") val thumbnailB64: String? = null,
    val dismissed: Boolean = false
)

// =============================================================================
// 5-Byte Length + Kind Binary Framing matching Rust `framing.rs` byte-for-byte
// Wire layout: [4 bytes big-endian payload length][1 byte FrameKind][payload bytes]
// =============================================================================

enum class FrameKind(val code: Byte) {
    JsonEnvelope(0x01),
    BinaryFileChunk(0x02),
    BinaryVideoPacket(0x03),
    BinaryAudioOpus(0x04);

    companion object {
        fun fromByte(value: Byte): FrameKind =
            entries.firstOrNull { it.code == value }
                ?: throw FrameCodecException("Unknown frame kind: 0x%02x".format(value.toInt() and 0xFF))
    }
}

class FrameCodecException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class WireFrame(
    val kind: FrameKind,
    val body: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireFrame) return false
        return kind == other.kind && body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

object FrameCodec {
    const val HEADER_SIZE: Int = 5
    const val MAX_FRAME_SIZE: Int = 16 * 1024 * 1024 // 16 MiB matching Rust MAX_FRAME_SIZE

    fun fromEnvelope(envelope: Envelope): WireFrame {
        val jsonBytes = RoasdJson.codec.encodeToString(envelope).toByteArray(Charsets.UTF_8)
        return WireFrame(kind = FrameKind.JsonEnvelope, body = jsonBytes)
    }

    fun toEnvelope(frame: WireFrame): Envelope {
        if (frame.kind != FrameKind.JsonEnvelope) {
            throw FrameCodecException("Expected JsonEnvelope frame, got ${frame.kind}")
        }
        val text = frame.body.toString(Charsets.UTF_8)
        return RoasdJson.codec.decodeFromString(Envelope.serializer(), text)
    }

    fun encode(frame: WireFrame): ByteArray {
        val len = frame.body.size
        if (len > MAX_FRAME_SIZE) {
            throw FrameCodecException("Frame exceeds maximum allowed size ($len bytes)")
        }
        val buffer = ByteBuffer.allocate(HEADER_SIZE + len).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(len)
        buffer.put(frame.kind.code)
        buffer.put(frame.body)
        return buffer.array()
    }

    fun decode(bytes: ByteArray): WireFrame {
        if (bytes.size < HEADER_SIZE) {
            throw FrameCodecException("Buffer too short for 5-byte frame header: ${bytes.size}")
        }
        val header = ByteBuffer.wrap(bytes, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val len = header.int
        if (len < 0 || len > MAX_FRAME_SIZE) {
            throw FrameCodecException("Frame exceeds maximum allowed size ($len bytes)")
        }
        val kind = FrameKind.fromByte(header.get())
        if (bytes.size - HEADER_SIZE < len) {
            throw FrameCodecException("Incomplete frame body: expected $len bytes, got ${bytes.size - HEADER_SIZE}")
        }
        val body = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + len)
        return WireFrame(kind = kind, body = body)
    }

    @Throws(IOException::class)
    fun writeTo(frame: WireFrame, output: OutputStream) {
        val encoded = encode(frame)
        output.write(encoded)
        output.flush()
    }

    @Throws(IOException::class)
    fun readFrom(input: InputStream): WireFrame {
        val dataIn = if (input is DataInputStream) input else DataInputStream(input)
        val header = ByteArray(HEADER_SIZE)
        try {
            dataIn.readFully(header)
        } catch (e: EOFException) {
            throw e
        }
        val len = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (len < 0 || len > MAX_FRAME_SIZE) {
            throw FrameCodecException("Frame exceeds maximum allowed size ($len bytes)")
        }
        val kind = FrameKind.fromByte(header[4])
        val body = ByteArray(len)
        dataIn.readFully(body)
        return WireFrame(kind = kind, body = body)
    }
}
