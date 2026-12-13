package com.roasd.mobile.features.m07

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.RoasdPorts
import com.roasd.mobile.features.bridge.sendJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class WebcamLens(val wireValue: String, val label: String) {
    BACK_WIDE("back_wide", "Arka Geniş"),
    BACK_ULTRAWIDE("back_ultrawide", "Arka Ultra Geniş"),
    FRONT("front", "Ön Kamera"),
}

data class WebcamConfig(
    val lens: WebcamLens = WebcamLens.BACK_WIDE,
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 30,
    val jpegQuality: Int = 78,
    val torchEnabled: Boolean = false,
    val udpPort: Int = RoasdPorts.WEBCAM_STREAM_UDP,
)

data class WebcamState(
    val isStreaming: Boolean = false,
    val config: WebcamConfig = WebcamConfig(),
    val framesSent: Long = 0L,
    val activeCameraId: String? = null,
    val statusMessage: String = "Hazır",
    val lastError: String? = null,
)

/**
 * Camera2 Virtual Webcam streamer.
 *
 * Selects back wide, back ultrawide, or front camera sensor, captures YUV_420_888
 * frames, compresses to low-latency MJPEG chunks, and transmits over UDP.
 */
class VirtualWebcamService(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val appContext: Context = context.applicationContext
    private val cameraManager: CameraManager? =
        runCatching { appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager }.getOrNull()
    private val running = AtomicBoolean(false)
    private val frameSeq = AtomicInteger(0)

    private val _state = MutableStateFlow(WebcamState())
    val state: StateFlow<WebcamState> = _state.asStateFlow()

    @Volatile
    private var cameraThread: HandlerThread? = null

    @Volatile
    private var cameraHandler: Handler? = null

    @Volatile
    private var cameraDevice: CameraDevice? = null

    @Volatile
    private var captureSession: CameraCaptureSession? = null

    @Volatile
    private var imageReader: ImageReader? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    fun hasCameraPermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun updateConfig(transform: (WebcamConfig) -> WebcamConfig) {
        runCatching {
            val next = transform(_state.value.config)
            _state.value = _state.value.copy(config = next)
        }
    }

    @SuppressLint("MissingPermission")
    fun startStreaming(
        config: WebcamConfig = _state.value.config,
        notifyDaemon: Boolean = true,
    ) {
        val targetHost = bridge.peerHostAddress.value.trim()
        if (targetHost.isBlank()) {
            _state.value = _state.value.copy(
                isStreaming = false,
                lastError = "Bilgisayar bağlantısı bulunamadı. Önce bilgisayara bağlanın.",
                statusMessage = "Bağlantı yok",
            )
            return
        }

        if (!hasCameraPermission()) {
            _state.value = _state.value.copy(
                isStreaming = false,
                lastError = "Kamera izni gerekli. Lütfen kamera iznini onaylayın.",
                statusMessage = "Kamera izni bekleniyor",
            )
            return
        }

        val cm = cameraManager
        if (cm == null) {
            _state.value = _state.value.copy(
                isStreaming = false,
                lastError = "Bu cihazda kamera servisi kullanılamıyor.",
                statusMessage = "Kamera kullanılamıyor",
            )
            return
        }

        if (running.getAndSet(true)) return

        val cameraId = resolveCameraId(config.lens)
        if (cameraId == null) {
            running.set(false)
            _state.value = _state.value.copy(
                isStreaming = false,
                lastError = "${config.lens.label} bu cihazda bulunamadı.",
                statusMessage = "Lens bulunamadı",
            )
            return
        }

        val safeWidth = config.width.coerceIn(320, 1920)
        val safeHeight = config.height.coerceIn(240, 1080)
        val safeFps = config.fps.coerceIn(15, 60)
        val safeQuality = config.jpegQuality.coerceIn(40, 95)
        val safePort = config.udpPort.coerceIn(1024, 65535)
        val safeConfig = config.copy(
            width = safeWidth,
            height = safeHeight,
            fps = safeFps,
            jpegQuality = safeQuality,
            udpPort = safePort,
        )

        val thread: HandlerThread
        val handler: Handler
        val socket: DatagramSocket
        val reader: ImageReader
        try {
            thread = HandlerThread("RoasdWebcamCamera2").also { it.start() }
            handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler

            socket = DatagramSocket()
            udpSocket = socket

            reader = ImageReader.newInstance(safeWidth, safeHeight, ImageFormat.YUV_420_888, 3)
            imageReader = reader
        } catch (t: Throwable) {
            stopStreamingInternal(
                notifyDaemon = false,
                finalStatus = "Başlatılamadı",
                errorMessage = "Kamera akışı hazırlanamadı: ${t.localizedMessage ?: "Bilinmeyen hata"}",
            )
            return
        }

        if (notifyDaemon) {
            sendControlPayload(action = "start", config = safeConfig)
        }

        val targetAddr = runCatching { InetAddress.getByName(targetHost) }.getOrNull()

        reader.setOnImageAvailableListener({ r ->
            if (!running.get()) return@setOnImageAvailableListener
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (running.get() && targetAddr != null && !socket.isClosed) {
                    val jpeg = yuv420ToJpeg(image, safeConfig.jpegQuality)
                    if (jpeg.isNotEmpty()) {
                        sendFragmentedFrame(socket, targetAddr, safeConfig.udpPort, jpeg)
                        val count = _state.value.framesSent + 1
                        if (count % 15L == 0L || count == 1L) {
                            _state.value = _state.value.copy(framesSent = count)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Drop transient frame errors to keep real-time cadence and avoid crashing.
            } finally {
                runCatching { image.close() }
            }
        }, handler)

        _state.value = _state.value.copy(
            isStreaming = true,
            config = safeConfig,
            activeCameraId = cameraId,
            framesSent = 0L,
            lastError = null,
            statusMessage = "Canlı: ${safeConfig.lens.label} (${safeWidth}×${safeHeight} · ${safeFps} FPS)",
        )

        try {
            cm.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!running.get()) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        createCaptureSession(camera, reader, safeConfig, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        stopStreamingInternal(
                            notifyDaemon = true,
                            finalStatus = "Kamera bağlantısı kesildi",
                            errorMessage = null,
                        )
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        stopStreamingInternal(
                            notifyDaemon = true,
                            finalStatus = "Kamera hatası",
                            errorMessage = "Kamera açılamadı (hata kodu: $error).",
                        )
                    }
                },
                handler,
            )
        } catch (_: SecurityException) {
            stopStreamingInternal(
                notifyDaemon = false,
                finalStatus = "Kamera izni gerekli",
                errorMessage = "Kamera izni gerekli. Lütfen kamera iznini onaylayın.",
            )
        } catch (t: Throwable) {
            stopStreamingInternal(
                notifyDaemon = false,
                finalStatus = "Kamera açılamadı",
                errorMessage = t.localizedMessage ?: "Kamera açılamadı.",
            )
        }
    }

    fun switchLens(lens: WebcamLens, notifyDaemon: Boolean = true) {
        val updated = _state.value.config.copy(lens = lens)
        _state.value = _state.value.copy(config = updated)
        if (notifyDaemon) {
            sendControlPayload(action = "switch_lens", config = updated)
        }
        if (running.get()) {
            stopStreaming(notifyDaemon = false)
            startStreaming(updated, notifyDaemon = false)
        }
    }

    fun toggleTorch(enabled: Boolean, notifyDaemon: Boolean = true) {
        val updated = _state.value.config.copy(torchEnabled = enabled)
        _state.value = _state.value.copy(config = updated)
        if (notifyDaemon) {
            sendControlPayload(action = "torch", config = updated)
        }

        val cm = cameraManager ?: return
        val activeId = _state.value.activeCameraId ?: resolveCameraId(updated.lens) ?: return
        val hasFlash = runCatching {
            cm.getCameraCharacteristics(activeId).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }.getOrDefault(false)
        if (!hasFlash) {
            if (enabled) {
                _state.value = _state.value.copy(
                    config = updated.copy(torchEnabled = false),
                    lastError = "Seçili kamerada flaş desteği bulunmuyor.",
                )
            }
            return
        }

        if (running.get()) {
            val camera = cameraDevice
            val session = captureSession
            val surface = runCatching { imageReader?.surface }.getOrNull()
            if (camera != null && session != null && surface != null) {
                runCatching {
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surface)
                        set(
                            CaptureRequest.FLASH_MODE,
                            if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                        )
                    }
                    session.setRepeatingRequest(req.build(), null, cameraHandler)
                }
            }
        } else {
            runCatching { cm.setTorchMode(activeId, enabled) }
        }
    }

    fun handleIncomingControl(data: JSONObject) {
        runCatching {
            val action = data.optString("action")
            val lensWire = data.optString("lens", _state.value.config.lens.wireValue)
            val parsedLens = WebcamLens.entries.firstOrNull { it.wireValue == lensWire } ?: _state.value.config.lens
            val width = data.optInt("width", _state.value.config.width).coerceIn(320, 1920)
            val height = data.optInt("height", _state.value.config.height).coerceIn(240, 1080)
            val fps = data.optInt("fps", _state.value.config.fps).coerceIn(15, 60)
            val port = data.optInt("udp_port", _state.value.config.udpPort).coerceIn(1024, 65535)

            when (action) {
                "start" -> startStreaming(
                    config = _state.value.config.copy(
                        lens = parsedLens,
                        width = width,
                        height = height,
                        fps = fps,
                        udpPort = port,
                    ),
                    notifyDaemon = false,
                )
                "stop" -> stopStreaming(notifyDaemon = false)
                "switch_lens" -> switchLens(parsedLens, notifyDaemon = false)
                "torch" -> toggleTorch(!_state.value.config.torchEnabled, notifyDaemon = false)
            }
        }
    }

    fun stopStreaming(notifyDaemon: Boolean = true) {
        stopStreamingInternal(
            notifyDaemon = notifyDaemon,
            finalStatus = "Durduruldu",
            errorMessage = null,
        )
    }

    private fun stopStreamingInternal(
        notifyDaemon: Boolean,
        finalStatus: String,
        errorMessage: String?,
    ) {
        val wasRunning = running.getAndSet(false)

        val session = captureSession
        captureSession = null
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }

        val camera = cameraDevice
        cameraDevice = null
        runCatching { camera?.close() }

        val reader = imageReader
        imageReader = null
        runCatching { reader?.close() }

        val sock = udpSocket
        udpSocket = null
        runCatching { sock?.close() }

        val thread = cameraThread
        cameraThread = null
        cameraHandler = null
        runCatching { thread?.quitSafely() }

        if (wasRunning && notifyDaemon) {
            sendControlPayload(action = "stop", config = _state.value.config)
        }
        _state.value = _state.value.copy(
            isStreaming = false,
            statusMessage = finalStatus,
            lastError = errorMessage,
        )
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(
        camera: CameraDevice,
        reader: ImageReader,
        config: WebcamConfig,
        handler: Handler,
    ) {
        try {
            if (!running.get()) return
            val surface = reader.surface
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running.get()) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        runCatching {
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(
                                    CaptureRequest.FLASH_MODE,
                                    if (config.torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                                )
                            }
                            session.setRepeatingRequest(request.build(), null, handler)
                        }.onFailure { t ->
                            stopStreamingInternal(
                                notifyDaemon = true,
                                finalStatus = "Kamera başlatılamadı",
                                errorMessage = t.localizedMessage ?: "Kamera akışı başlatılamadı.",
                            )
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        stopStreamingInternal(
                            notifyDaemon = true,
                            finalStatus = "Yapılandırma başarısız",
                            errorMessage = "Kamera oturumu yapılandırılamadı. Daha düşük bir çözünürlük deneyin.",
                        )
                    }
                },
                handler,
            )
        } catch (t: Throwable) {
            stopStreamingInternal(
                notifyDaemon = true,
                finalStatus = "Kamera oturumu hatası",
                errorMessage = t.localizedMessage ?: "Kamera oturumu başlatılamadı.",
            )
        }
    }

    /**
     * Resolves Camera2 IDs safely by facing and focal length, gracefully falling back
     * when a device lacks an ultrawide sensor or restricts certain camera IDs.
     */
    private fun resolveCameraId(lens: WebcamLens): String? {
        val cm = cameraManager ?: return null
        val ids = runCatching { cm.cameraIdList }.getOrDefault(emptyArray())
        if (ids.isEmpty()) return null

        if (lens == WebcamLens.FRONT) {
            return ids.firstOrNull { id ->
                runCatching {
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
                }.getOrDefault(false)
            }
        }

        val backCameras = ids.mapNotNull { id ->
            runCatching {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 4.0f
                    id to focal
                } else {
                    null
                }
            }.getOrNull()
        }.sortedBy { it.second }

        return when (lens) {
            WebcamLens.BACK_ULTRAWIDE -> backCameras.firstOrNull()?.first
            WebcamLens.BACK_WIDE -> backCameras.getOrNull(1)?.first ?: backCameras.firstOrNull()?.first
            WebcamLens.FRONT -> null
        }
    }

    private fun sendFragmentedFrame(
        socket: DatagramSocket,
        address: InetAddress,
        port: Int,
        jpegBytes: ByteArray,
    ) {
        if (socket.isClosed) return
        val seq = frameSeq.incrementAndGet()
        val maxChunk = 1380 // Safe MTU budget under 1500B Ethernet/Wi-Fi
        val totalChunks = ((jpegBytes.size + maxChunk - 1) / maxChunk).coerceAtLeast(1)

        var offset = 0
        for (chunkIdx in 0 until totalChunks) {
            if (!running.get() || socket.isClosed) return
            val len = minOf(maxChunk, jpegBytes.size - offset)
            val packetBuf = ByteBuffer.allocate(12 + len)
            packetBuf.put('R'.code.toByte())
            packetBuf.put('W'.code.toByte())
            packetBuf.put('C'.code.toByte())
            packetBuf.put('1'.code.toByte())
            packetBuf.putInt(seq)
            packetBuf.putShort(chunkIdx.toShort())
            packetBuf.putShort(totalChunks.toShort())
            packetBuf.put(jpegBytes, offset, len)
            val bytes = packetBuf.array()
            socket.send(DatagramPacket(bytes, bytes.size, address, port))
            offset += len
        }
    }

    private fun yuv420ToJpeg(image: Image, quality: Int): ByteArray {
        val planes = image.planes
        if (planes.size < 3) return ByteArray(0)

        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return ByteArray(0)

        val ySize = width * height
        val uvSize = (width * height) / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        // Copy Y plane safely
        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var dstPos = 0
        for (row in 0 until height) {
            val rowStart = row * yRowStride
            if (rowStart + width > yBuffer.limit()) break
            yBuffer.position(rowStart)
            yBuffer.get(nv21, dstPos, width)
            dstPos += width
        }

        // Interleave VU for NV21 safely
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uvRowStride = vPlane.rowStride
        val uvPixelStride = vPlane.pixelStride
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                val idx = row * uvRowStride + col * uvPixelStride
                if (dstPos + 1 < nv21.size && idx < vBuffer.limit() && idx < uBuffer.limit()) {
                    nv21[dstPos++] = vBuffer.get(idx)
                    nv21[dstPos++] = uBuffer.get(idx)
                }
            }
        }

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream((width * height / 4).coerceAtLeast(4096))
        yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return out.toByteArray()
    }

    private fun sendControlPayload(action: String, config: WebcamConfig) {
        runCatching {
            bridge.sendJson(FeatureModuleIds.M07_VIRTUAL_WEBCAM, "webcam_control") {
                put("action", action)
                put("lens", config.lens.wireValue)
                put("width", config.width)
                put("height", config.height)
                put("fps", config.fps)
                put("udp_port", config.udpPort)
            }
        }
    }
}
