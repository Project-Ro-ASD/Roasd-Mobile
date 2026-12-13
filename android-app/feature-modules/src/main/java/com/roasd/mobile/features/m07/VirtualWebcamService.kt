package com.roasd.mobile.features.m07

import android.annotation.SuppressLint
import android.content.Context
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
    BACK_WIDE("back_wide", "Arka Geniş (50 MP)"),
    BACK_ULTRAWIDE("back_ultrawide", "Arka Ultra Geniş (12 MP)"),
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
    val statusMessage: String = "Hazır (UDP ${RoasdPorts.WEBCAM_STREAM_UDP} → v4l2loopback)",
    val lastError: String? = null,
)

/**
 * M07: Samsung Galaxy S24 FE Camera2 Virtual Webcam streamer.
 *
 * Selects S24 FE back wide, back ultrawide, or front camera sensor, captures YUV_420_888
 * frames, compresses to low-latency MJPEG chunks, and transmits over UDP port 47895
 * for Fedora `v4l2loopback` (`/dev/video10`).
 */
class VirtualWebcamService(
    private val context: Context,
    private val bridge: FeatureBridge,
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val running = AtomicBoolean(false)
    private val frameSeq = AtomicInteger(0)

    private val _state = MutableStateFlow(WebcamState())
    val state: StateFlow<WebcamState> = _state.asStateFlow()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var udpSocket: DatagramSocket? = null

    fun updateConfig(transform: (WebcamConfig) -> WebcamConfig) {
        val next = transform(_state.value.config)
        _state.value = _state.value.copy(config = next)
    }

    @SuppressLint("MissingPermission")
    fun startStreaming(config: WebcamConfig = _state.value.config) {
        if (running.getAndSet(true)) return

        val cameraId = resolveCameraId(config.lens)
        if (cameraId == null) {
            running.set(false)
            _state.value = _state.value.copy(lastError = "Seçilen lens bulunamadı: ${config.lens.label}")
            return
        }

        sendControlPayload(action = "start", config = config)

        val thread = HandlerThread("RoasdWebcamCamera2").also { it.start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        val socket = DatagramSocket()
        udpSocket = socket

        val reader = ImageReader.newInstance(config.width, config.height, ImageFormat.YUV_420_888, 3)
        imageReader = reader

        val targetHost = bridge.peerHostAddress.value.ifBlank { "127.0.0.1" }
        val targetAddr = runCatching { InetAddress.getByName(targetHost) }.getOrNull()

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (running.get() && targetAddr != null) {
                    val jpeg = yuv420ToJpeg(image, config.jpegQuality)
                    sendFragmentedFrame(socket, targetAddr, config.udpPort, jpeg)
                    val count = _state.value.framesSent + 1
                    if (count % 15L == 0L || count == 1L) {
                        _state.value = _state.value.copy(framesSent = count)
                    }
                }
            } catch (_: Exception) {
                // Drop transient frame error to preserve real-time cadence
            } finally {
                image.close()
            }
        }, handler)

        _state.value = _state.value.copy(
            isStreaming = true,
            config = config,
            activeCameraId = cameraId,
            framesSent = 0L,
            lastError = null,
            statusMessage = "Canlı: ${config.lens.label} (${config.width}x${config.height}@${config.fps}fps)",
        )

        try {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        createCaptureSession(camera, reader, config, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        stopStreaming()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        _state.value = _state.value.copy(lastError = "Camera2 hata kodu: $error")
                        stopStreaming()
                    }
                },
                handler,
            )
        } catch (ex: SecurityException) {
            _state.value = _state.value.copy(lastError = "Kamera izni gerekli (CAMERA)")
            stopStreaming()
        } catch (ex: Exception) {
            _state.value = _state.value.copy(lastError = ex.message ?: "Kamera açılamadı")
            stopStreaming()
        }
    }

    fun switchLens(lens: WebcamLens) {
        val updated = _state.value.config.copy(lens = lens)
        _state.value = _state.value.copy(config = updated)
        sendControlPayload(action = "switch_lens", config = updated)
        if (running.get()) {
            stopStreaming(notifyDaemon = false)
            startStreaming(updated)
        }
    }

    fun toggleTorch(enabled: Boolean) {
        val updated = _state.value.config.copy(torchEnabled = enabled)
        _state.value = _state.value.copy(config = updated)
        sendControlPayload(action = "torch", config = updated)

        val activeId = _state.value.activeCameraId ?: resolveCameraId(updated.lens)
        if (running.get()) {
            // Apply FLASH_MODE_TORCH inside active Camera2 repeating request
            val camera = cameraDevice
            val session = captureSession
            val surface = imageReader?.surface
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
        } else if (activeId != null) {
            runCatching { cameraManager.setTorchMode(activeId, enabled) }
        }
    }

    fun handleIncomingControl(data: JSONObject) {
        val action = data.optString("action")
        val lensWire = data.optString("lens", _state.value.config.lens.wireValue)
        val parsedLens = WebcamLens.entries.firstOrNull { it.wireValue == lensWire } ?: _state.value.config.lens
        val width = data.optInt("width", _state.value.config.width)
        val height = data.optInt("height", _state.value.config.height)
        val fps = data.optInt("fps", _state.value.config.fps)
        val port = data.optInt("udp_port", _state.value.config.udpPort)

        when (action) {
            "start" -> startStreaming(
                _state.value.config.copy(lens = parsedLens, width = width, height = height, fps = fps, udpPort = port),
            )
            "stop" -> stopStreaming(notifyDaemon = false)
            "switch_lens" -> switchLens(parsedLens)
            "torch" -> toggleTorch(!_state.value.config.torchEnabled)
        }
    }

    fun stopStreaming(notifyDaemon: Boolean = true) {
        val wasRunning = running.getAndSet(false)
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        runCatching { imageReader?.close() }
        imageReader = null

        runCatching { udpSocket?.close() }
        udpSocket = null

        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
        cameraHandler = null

        if (wasRunning && notifyDaemon) {
            sendControlPayload(action = "stop", config = _state.value.config)
        }
        _state.value = _state.value.copy(
            isStreaming = false,
            statusMessage = "Durduruldu",
        )
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(
        camera: CameraDevice,
        reader: ImageReader,
        config: WebcamConfig,
        handler: Handler,
    ) {
        val surface = reader.surface
        camera.createCaptureSession(
            listOf(surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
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
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    _state.value = _state.value.copy(lastError = "Camera2 oturumu yapılandırılamadı")
                    stopStreaming()
                }
            },
            handler,
        )
    }

    /**
     * Resolves Samsung Galaxy S24 FE Camera2 IDs by facing and minimum/standard focal length.
     */
    private fun resolveCameraId(lens: WebcamLens): String? {
        val ids = runCatching { cameraManager.cameraIdList }.getOrDefault(emptyArray())
        if (lens == WebcamLens.FRONT) {
            return ids.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            }
        }

        val backCameras = ids.mapNotNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 4.0f
                id to focal
            } else {
                null
            }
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
        val seq = frameSeq.incrementAndGet()
        val maxChunk = 1380 // Safe MTU budget under 1500B Ethernet/Wi-Fi
        val totalChunks = ((jpegBytes.size + maxChunk - 1) / maxChunk).coerceAtLeast(1)

        var offset = 0
        for (chunkIdx in 0 until totalChunks) {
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
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // Copy Y plane
        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var dstPos = 0
        for (row in 0 until height) {
            yBuffer.position(row * yRowStride)
            yBuffer.get(nv21, dstPos, width)
            dstPos += width
        }

        // Interleave VU for NV21
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uvRowStride = vPlane.rowStride
        val uvPixelStride = vPlane.pixelStride
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                val idx = row * uvRowStride + col * uvPixelStride
                if (idx < vBuffer.limit() && idx < uBuffer.limit()) {
                    nv21[dstPos++] = vBuffer.get(idx)
                    nv21[dstPos++] = uBuffer.get(idx)
                }
            }
        }

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream(width * height / 4)
        yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return out.toByteArray()
    }

    private fun sendControlPayload(action: String, config: WebcamConfig) {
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
