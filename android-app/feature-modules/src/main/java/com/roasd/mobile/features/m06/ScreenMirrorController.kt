package com.roasd.mobile.features.m06

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Surface
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.RoasdPorts
import com.roasd.mobile.features.bridge.sendJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

enum class VideoCodecKind(val mimeType: String, val label: String) {
    H264(MediaFormat.MIMETYPE_VIDEO_AVC, "H.264 (AVC)"),
    H265(MediaFormat.MIMETYPE_VIDEO_HEVC, "H.265 (HEVC)"),
}

data class ScreenMirrorConfig(
    val width: Int = 1080,
    val height: Int = 1920,
    val fps: Int = 60,
    val bitrateKbps: Int = 8000,
    val codec: VideoCodecKind = VideoCodecKind.H264,
    val streamPort: Int = RoasdPorts.SCREEN_STREAM_TCP,
    val packageName: String? = null,
)

data class ScreenMirrorState(
    val isStreaming: Boolean = false,
    val activePackage: String? = null,
    val config: ScreenMirrorConfig = ScreenMirrorConfig(),
    val encodedFrames: Long = 0L,
    val bytesSent: Long = 0L,
    val statusMessage: String = "Hazır (TCP ${RoasdPorts.SCREEN_STREAM_TCP})",
    val lastError: String? = null,
)

/**
 * M06: Low-latency Samsung Galaxy S24 FE Screen & Single-App Mirroring controller.
 *
 * Captures screen via [MediaProjection] + [VirtualDisplay], encodes hardware H.264/H.265
 * via [MediaCodec], and streams length-prefixed NAL frames to Fedora on TCP port 47894.
 */
class ScreenMirrorController(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streaming = AtomicBoolean(false)

    private val _state = MutableStateFlow(ScreenMirrorState())
    val state: StateFlow<ScreenMirrorState> = _state.asStateFlow()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var streamJob: Job? = null
    private var socket: Socket? = null

    fun createCaptureIntent(): Intent {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return manager.createScreenCaptureIntent()
    }

    fun updateConfig(transform: (ScreenMirrorConfig) -> ScreenMirrorConfig) {
        val updated = transform(_state.value.config)
        _state.value = _state.value.copy(config = updated)
        if (streaming.get()) {
            sendControlPayload(action = "resize", config = updated)
        }
    }

    /**
     * Starts hardware-encoded mirroring using the [MediaProjection] permission result.
     */
    fun startMirroring(
        resultCode: Int,
        resultData: Intent,
        config: ScreenMirrorConfig = _state.value.config,
    ) {
        if (streaming.getAndSet(true)) return

        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            streaming.set(false)
            _state.value = _state.value.copy(lastError = "MediaProjection izni alınamadı")
            return
        }

        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopMirroring()
            }
        }, null)

        // Notify Fedora daemon to open TCP listener on port 47894 before connecting
        sendControlPayload(
            action = if (config.packageName != null) "launch_app" else "start",
            config = config,
        )

        config.packageName?.let { pkg -> launchSingleApp(pkg) }

        _state.value = _state.value.copy(
            isStreaming = true,
            activePackage = config.packageName,
            config = config,
            encodedFrames = 0L,
            bytesSent = 0L,
            lastError = null,
            statusMessage = "TCP ${bridge.peerHostAddress.value}:${config.streamPort} akışı başlatılıyor…",
        )

        streamJob = scope.launch {
            runEncodeAndStreamLoop(projection, config)
        }
    }

    /**
     * Launches a target app on the S24 FE in DeX-like single-app focus mode and notifies Fedora.
     */
    fun launchSingleApp(packageName: String) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { context.startActivity(launchIntent) }
        }
        val nextCfg = _state.value.config.copy(packageName = packageName)
        _state.value = _state.value.copy(config = nextCfg, activePackage = packageName)
        sendControlPayload(action = "launch_app", config = nextCfg)
    }

    /**
     * Requests a keyframe immediately (useful when Fedora viewer attaches or resizes).
     */
    fun requestSyncFrame() {
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            mediaCodec?.setParameters(params)
        }
    }

    fun handleIncomingControl(data: JSONObject) {
        when (data.optString("action")) {
            "stop" -> stopMirroring()
            "launch_app" -> {
                val pkg = data.optString("package_name")
                if (pkg.isNotBlank()) launchSingleApp(pkg)
            }
            "resize" -> {
                val w = data.optInt("width", _state.value.config.width).coerceIn(480, 2340)
                val h = data.optInt("height", _state.value.config.height).coerceIn(480, 2340)
                val fps = data.optInt("fps", _state.value.config.fps).coerceIn(15, 120)
                val bitrate = data.optInt("bitrate_kbps", _state.value.config.bitrateKbps).coerceIn(1000, 24000)
                _state.value = _state.value.copy(
                    config = _state.value.config.copy(width = w, height = h, fps = fps, bitrateKbps = bitrate),
                )
                requestSyncFrame()
            }
        }
    }

    fun stopMirroring() {
        val wasStreaming = streaming.getAndSet(false)
        streamJob?.cancel()
        streamJob = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { mediaCodec?.stop() }
        runCatching { mediaCodec?.release() }
        mediaCodec = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        runCatching { socket?.close() }
        socket = null

        if (wasStreaming) {
            sendControlPayload(action = "stop", config = _state.value.config)
        }
        _state.value = _state.value.copy(
            isStreaming = false,
            activePackage = null,
            statusMessage = "Durduruldu",
        )
    }

    private fun runEncodeAndStreamLoop(projection: MediaProjection, config: ScreenMirrorConfig) {
        try {
            val format = MediaFormat.createVideoFormat(config.codec.mimeType, config.width, config.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
            }

            val codec = MediaCodec.createEncoderByType(config.codec.mimeType)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            mediaCodec = codec
            inputSurface = surface

            val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            virtualDisplay = projection.createVirtualDisplay(
                "RoasdMirrorDisplay",
                config.width,
                config.height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null,
            )

            val host = bridge.peerHostAddress.value.ifBlank { "127.0.0.1" }
            val tcpSocket = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, config.streamPort), 4000)
            }
            socket = tcpSocket
            val out = DataOutputStream(BufferedOutputStream(tcpSocket.getOutputStream(), 65536))

            // Stream header: 4B magic "RSM1", 2B width, 2B height, 1B codec (0=H264, 1=H265)
            out.writeBytes("RSM1")
            out.writeShort(config.width)
            out.writeShort(config.height)
            out.writeByte(if (config.codec == VideoCodecKind.H265) 1 else 0)
            out.flush()

            _state.value = _state.value.copy(
                statusMessage = "Canlı Akış: ${config.width}x${config.height}@${config.fps}fps (${config.codec.label})",
            )

            val bufferInfo = MediaCodec.BufferInfo()
            var frames = 0L
            var totalBytes = 0L

            while (streaming.get() && scope.isActive) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 16_000L)
                if (outIndex >= 0) {
                    val outputBuf = codec.getOutputBuffer(outIndex)
                    if (outputBuf != null && bufferInfo.size > 0) {
                        outputBuf.position(bufferInfo.offset)
                        outputBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val chunk = ByteArray(bufferInfo.size)
                        outputBuf.get(chunk)

                        // Length-prefixed frame: [4B BE len][8B BE ptsUs][1B flags][NAL bytes]
                        out.writeInt(chunk.size)
                        out.writeLong(bufferInfo.presentationTimeUs)
                        out.writeByte(bufferInfo.flags)
                        out.write(chunk)
                        out.flush()

                        frames++
                        totalBytes += chunk.size
                        if (frames % 30L == 0L) {
                            _state.value = _state.value.copy(
                                encodedFrames = frames,
                                bytesSent = totalBytes,
                            )
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                }
            }
        } catch (ex: Exception) {
            if (streaming.get()) {
                _state.value = _state.value.copy(
                    lastError = ex.message ?: "Ekran akışı hatası",
                    statusMessage = "Bağlantı kesildi (TCP ${config.streamPort})",
                )
            }
        } finally {
            stopMirroring()
        }
    }

    private fun sendControlPayload(action: String, config: ScreenMirrorConfig) {
        bridge.sendJson(FeatureModuleIds.M06_SCREEN_MIRROR, "screen_mirror_control") {
            put("action", action)
            put("package_name", config.packageName ?: JSONObject.NULL)
            put("width", config.width)
            put("height", config.height)
            put("fps", config.fps)
            put("bitrate_kbps", config.bitrateKbps)
            put("stream_port", config.streamPort)
        }
    }
}
