package com.roasd.mobile.features.m06

import android.app.Activity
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
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.delay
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
    val statusMessage: String = "Hazır",
    val lastError: String? = null,
)

/**
 * Low-latency Screen & Single-App Mirroring controller.
 *
 * Starts [ScreenMirrorForegroundService] (`FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`)
 * BEFORE obtaining [MediaProjection] so Android 14–17 (API 34–37) never throws a
 * `SecurityException`, encodes hardware H.264/H.265 via [MediaCodec], and streams
 * length-prefixed NAL frames over TCP.
 */
class ScreenMirrorController(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streaming = AtomicBoolean(false)

    private val _state = MutableStateFlow(ScreenMirrorState())
    val state: StateFlow<ScreenMirrorState> = _state.asStateFlow()

    private val _desktopStartRequested = MutableStateFlow(false)
    val desktopStartRequested: StateFlow<Boolean> = _desktopStartRequested.asStateFlow()

    fun dismissDesktopStartRequest() {
        _desktopStartRequested.value = false
    }

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var mediaCodec: MediaCodec? = null

    @Volatile
    private var inputSurface: Surface? = null

    @Volatile
    private var streamJob: Job? = null

    @Volatile
    private var socket: Socket? = null

    fun createCaptureIntent(): Intent {
        val manager = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: throw IllegalStateException("Ekran yansıtma servisi kullanılamıyor")
        return manager.createScreenCaptureIntent()
    }

    fun createCaptureIntentOrNull(): Intent? = runCatching { createCaptureIntent() }.getOrNull()

    fun updateConfig(transform: (ScreenMirrorConfig) -> ScreenMirrorConfig) {
        runCatching {
            val updated = transform(_state.value.config)
            _state.value = _state.value.copy(config = updated)
            if (streaming.get()) {
                sendControlPayload(action = "resize", config = updated)
            }
        }
    }

    /**
     * Starts hardware-encoded mirroring using the [MediaProjection] permission result.
     *
     * Safely promotes [ScreenMirrorForegroundService] with
     * `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` BEFORE calling
     * `MediaProjectionManager.getMediaProjection`.
     */
    fun startMirroring(
        resultCode: Int,
        resultData: Intent,
        config: ScreenMirrorConfig = _state.value.config,
    ) {
        if (resultCode != Activity.RESULT_OK) {
            _state.value = _state.value.copy(
                isStreaming = false,
                lastError = "Ekran yansıtma izni verilmedi.",
                statusMessage = "İzin bekleniyor",
            )
            return
        }
        if (streaming.getAndSet(true)) return
        _desktopStartRequested.value = false

        _state.value = _state.value.copy(
            isStreaming = false,
            activePackage = config.packageName,
            config = config,
            encodedFrames = 0L,
            bytesSent = 0L,
            lastError = null,
            statusMessage = "Ekran yansıtma servisi başlatılıyor…",
        )

        ScreenMirrorForegroundService.setOnStopRequestedListener {
            stopMirroring()
        }

        streamJob = scope.launch {
            try {
                // Step 1: Must promote foreground service with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                // BEFORE invoking MediaProjectionManager.getMediaProjection on Android 14–17.
                val fgReady = ScreenMirrorForegroundService.startAndAwaitForeground(appContext)
                if (!fgReady || !streaming.get()) {
                    val fgErr = ScreenMirrorForegroundService.lastErrorMessage()
                    val reason = if (!fgReady) {
                        if (!fgErr.isNullOrBlank()) {
                            "Ekran yansıtma servisi başlatılamadı: $fgErr"
                        } else {
                            "Ekran yansıtma servisi başlatılamadı. Bildirim iznini kontrol edip tekrar deneyin."
                        }
                    } else {
                        null
                    }
                    stopMirroringInternal(
                        notifyDaemon = false,
                        finalStatus = if (reason != null) "Başlatılamadı" else "Durduruldu",
                        errorMessage = reason,
                    )
                    return@launch
                }

                // Step 2: Obtain MediaProjection safely now that the FGS is active.
                val manager = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                if (manager == null) {
                    stopMirroringInternal(
                        notifyDaemon = false,
                        finalStatus = "Başlatılamadı",
                        errorMessage = "Bu cihazda ekran yansıtma servisi bulunamadı.",
                    )
                    return@launch
                }

                val projection = try {
                    manager.getMediaProjection(resultCode, resultData)
                } catch (t: Throwable) {
                    stopMirroringInternal(
                        notifyDaemon = false,
                        finalStatus = "Başlatılamadı",
                        errorMessage = "Ekran yansıtma oturumu açılamadı: ${t.localizedMessage ?: t.javaClass.simpleName}",
                    )
                    return@launch
                }

                if (projection == null || !streaming.get()) {
                    runCatching { projection?.stop() }
                    stopMirroringInternal(
                        notifyDaemon = false,
                        finalStatus = if (projection == null) "Başlatılamadı" else "Durduruldu",
                        errorMessage = if (projection == null) "Ekran yansıtma izni alınamadı." else null,
                    )
                    return@launch
                }

                mediaProjection = projection
                val mainHandler = Handler(Looper.getMainLooper())
                projection.registerCallback(
                    object : MediaProjection.Callback() {
                        override fun onStop() {
                            stopMirroring()
                        }
                    },
                    mainHandler,
                )

                // Step 3: Notify desktop daemon to open TCP listener before connecting.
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
                    statusMessage = "Bilgisayara bağlanılıyor…",
                )

                runEncodeAndStreamLoop(projection, config)
            } catch (t: Throwable) {
                stopMirroringInternal(
                    notifyDaemon = true,
                    finalStatus = "Bağlantı kesildi",
                    errorMessage = t.localizedMessage ?: "Ekran yansıtma sırasında beklenmeyen bir hata oluştu.",
                )
            }
        }
    }

    /**
     * Launches a target app in single-app focus mode and notifies the desktop daemon.
     */
    fun launchSingleApp(packageName: String) {
        runCatching {
            val launchIntent = appContext.packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                appContext.startActivity(launchIntent)
            }
            val nextCfg = _state.value.config.copy(packageName = packageName)
            _state.value = _state.value.copy(config = nextCfg, activePackage = packageName)
            sendControlPayload(action = "launch_app", config = nextCfg)
        }
    }

    /**
     * Requests a keyframe immediately (useful when desktop viewer attaches or resizes).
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
        runCatching {
            when (data.optString("action")) {
                "start" -> {
                    val w = data.optInt("width", _state.value.config.width).coerceIn(480, 2340)
                    val h = data.optInt("height", _state.value.config.height).coerceIn(480, 2340)
                    val fps = data.optInt("fps", _state.value.config.fps).coerceIn(15, 120)
                    val bitrate = data.optInt("bitrate_kbps", _state.value.config.bitrateKbps).coerceIn(1000, 24000)
                    val port = data.optInt("stream_port", _state.value.config.streamPort).coerceIn(1024, 65535)
                    val pkg = data.optString("package_name", "").takeIf { it.isNotBlank() && it != "null" }
                    _state.value = _state.value.copy(
                        config = _state.value.config.copy(
                            width = w,
                            height = h,
                            fps = fps,
                            bitrateKbps = bitrate,
                            streamPort = port,
                            packageName = pkg,
                        ),
                    )
                    if (!streaming.get()) {
                        _desktopStartRequested.value = true
                    }
                }
                "stop" -> {
                    _desktopStartRequested.value = false
                    stopMirroringInternal(
                        notifyDaemon = false,
                        finalStatus = "Durduruldu",
                        errorMessage = null,
                    )
                }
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
    }

    fun stopMirroring() {
        stopMirroringInternal(
            notifyDaemon = true,
            finalStatus = "Durduruldu",
            errorMessage = null,
        )
    }

    private fun stopMirroringInternal(
        notifyDaemon: Boolean,
        finalStatus: String,
        errorMessage: String?,
    ) {
        val wasStreaming = streaming.getAndSet(false)
        ScreenMirrorForegroundService.setOnStopRequestedListener(null)

        val currentJob = streamJob
        streamJob = null
        runCatching { currentJob?.cancel() }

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

        ScreenMirrorForegroundService.stop(appContext)

        if (wasStreaming && notifyDaemon) {
            sendControlPayload(action = "stop", config = _state.value.config)
        }

        _state.value = _state.value.copy(
            isStreaming = false,
            activePackage = null,
            statusMessage = finalStatus,
            lastError = errorMessage ?: _state.value.lastError.takeIf { finalStatus != "Durduruldu" },
        )
    }

    private suspend fun runEncodeAndStreamLoop(projection: MediaProjection, config: ScreenMirrorConfig) {
        var failureMessage: String? = null
        var finalStatus = "Durduruldu"
        try {
            val safeWidth = (config.width.coerceIn(320, 2340) / 2) * 2
            val safeHeight = (config.height.coerceIn(320, 2340) / 2) * 2
            val safeFps = config.fps.coerceIn(15, 120)
            val safeBitrate = config.bitrateKbps.coerceIn(1000, 24000)

            val format = MediaFormat.createVideoFormat(config.codec.mimeType, safeWidth, safeHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }

            val codec = MediaCodec.createEncoderByType(config.codec.mimeType)
            mediaCodec = codec
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()

            val densityDpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_MEDIUM)
            val display = projection.createVirtualDisplay(
                "RoasdMirrorDisplay",
                safeWidth,
                safeHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                Handler(Looper.getMainLooper()),
            )
            if (display == null) {
                throw IllegalStateException("Sanal ekran oluşturulamadı.")
            }
            virtualDisplay = display

            val host = bridge.peerHostAddress.value.ifBlank { "127.0.0.1" }
            val tcpSocket = connectTcpWithRetry(host, config.streamPort)
            socket = tcpSocket
            val out = DataOutputStream(BufferedOutputStream(tcpSocket.getOutputStream(), 65536))

            // Stream header: 4B magic "RSM1", 2B width, 2B height, 1B codec (0=H264, 1=H265)
            out.writeBytes("RSM1")
            out.writeShort(safeWidth)
            out.writeShort(safeHeight)
            out.writeByte(if (config.codec == VideoCodecKind.H265) 1 else 0)
            out.flush()

            _state.value = _state.value.copy(
                statusMessage = "Canlı akış: ${safeWidth}×${safeHeight} · ${safeFps} FPS",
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
        } catch (t: Throwable) {
            if (streaming.get()) {
                failureMessage = t.localizedMessage ?: "Ekran akışı sırasında bağlantı kesildi."
                finalStatus = "Bağlantı kesildi"
            }
        } finally {
            stopMirroringInternal(
                notifyDaemon = true,
                finalStatus = finalStatus,
                errorMessage = failureMessage,
            )
        }
    }

    private suspend fun connectTcpWithRetry(
        host: String,
        port: Int,
        maxRetries: Int = 5,
        retryDelayMs: Long = 250L,
    ): Socket {
        var lastError: Throwable? = null
        for (attempt in 0..maxRetries) {
            if (!streaming.get() || !scope.isActive) {
                throw IllegalStateException("Ekran yansıtma iptal edildi.")
            }
            val candidate = Socket()
            try {
                candidate.tcpNoDelay = true
                candidate.connect(InetSocketAddress(host, port), 4000)
                return candidate
            } catch (t: Throwable) {
                runCatching { candidate.close() }
                lastError = t
                if (attempt < maxRetries && streaming.get() && scope.isActive) {
                    delay(retryDelayMs)
                }
            }
        }
        throw lastError ?: IllegalStateException("Bilgisayara bağlanılamadı.")
    }

    private fun sendControlPayload(action: String, config: ScreenMirrorConfig) {
        runCatching {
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
}
