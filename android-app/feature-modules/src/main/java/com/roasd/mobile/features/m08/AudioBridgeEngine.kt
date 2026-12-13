package com.roasd.mobile.features.m08

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

enum class AudioDirection(val wireValue: String, val label: String, val description: String) {
    PHONE_TO_PC_MIC(
        wireValue = "phone_to_pc_mic",
        label = "Telefon → PC Mikrofon",
        description = "Telefon mikrofonunu bilgisayarda kablosuz mikrofon olarak kullanır.",
    ),
    PC_TO_PHONE_SPEAKER(
        wireValue = "pc_to_phone_speaker",
        label = "PC → Telefon Hoparlör",
        description = "Bilgisayar sesini telefon hoparlörüne veya kulaklığına aktarır.",
    ),
    DUPLEX(
        wireValue = "duplex",
        label = "Çift Yönlü",
        description = "Hem kablosuz mikrofon hem hoparlör olarak eşzamanlı çalışır.",
    ),
}

data class AudioBridgeConfig(
    val direction: AudioDirection = AudioDirection.PHONE_TO_PC_MIC,
    val sampleRate: Int = 48_000,
    val channels: Int = 1,
    val udpPort: Int = RoasdPorts.AUDIO_BRIDGE_UDP,
)

data class AudioBridgeState(
    val isActive: Boolean = false,
    val config: AudioBridgeConfig = AudioBridgeConfig(),
    val inputLevel: Float = 0f,
    val outputLevel: Float = 0f,
    val packetsSent: Long = 0L,
    val packetsReceived: Long = 0L,
    val statusMessage: String = "Hazır",
    val lastError: String? = null,
)

/**
 * Low-latency Bidirectional Audio Bridge over UDP.
 *
 * Uses Android [AudioRecord] (`VOICE_COMMUNICATION` with hardware echo cancellation)
 * and low-latency [AudioTrack] streaming 20ms 48kHz PCM frames.
 *
 * Accepts an optional [context] (backward-compatible with 1-arg callers) to verify
 * `RECORD_AUDIO` permission explicitly before initializing [AudioRecord].
 */
class AudioBridgeEngine(
    private val bridge: FeatureBridge,
    private val context: Context? = null,
) {
    private val appContext: Context? = context?.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)

    private val _state = MutableStateFlow(AudioBridgeState())
    val state: StateFlow<AudioBridgeState> = _state.asStateFlow()

    @Volatile
    private var txJob: Job? = null

    @Volatile
    private var rxJob: Job? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    fun hasRecordAudioPermission(): Boolean {
        val ctx = appContext ?: return true
        return runCatching {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun setDirection(direction: AudioDirection) {
        val next = _state.value.config.copy(direction = direction)
        _state.value = _state.value.copy(config = next)
        if (active.get()) {
            stop(notifyDaemon = false)
            start(next)
        }
    }

    fun setChannels(channels: Int) {
        val clamped = channels.coerceIn(1, 2)
        val next = _state.value.config.copy(channels = clamped)
        _state.value = _state.value.copy(config = next)
    }

    @SuppressLint("MissingPermission")
    fun start(
        config: AudioBridgeConfig = _state.value.config,
        notifyDaemon: Boolean = true,
    ) {
        val needTx = config.direction == AudioDirection.PHONE_TO_PC_MIC ||
            config.direction == AudioDirection.DUPLEX
        val needRx = config.direction == AudioDirection.PC_TO_PHONE_SPEAKER ||
            config.direction == AudioDirection.DUPLEX

        if (needTx && !hasRecordAudioPermission()) {
            _state.value = _state.value.copy(
                isActive = false,
                lastError = "Mikrofon izni gerekli. Lütfen mikrofon iznini onaylayın.",
                statusMessage = "Mikrofon izni bekleniyor",
            )
            return
        }

        if (active.getAndSet(true)) return

        val safeSampleRate = if (config.sampleRate in listOf(16_000, 24_000, 44_100, 48_000)) {
            config.sampleRate
        } else {
            48_000
        }
        val safeChannels = config.channels.coerceIn(1, 2)
        val safePort = config.udpPort.coerceIn(1024, 65535)
        val safeConfig = config.copy(
            sampleRate = safeSampleRate,
            channels = safeChannels,
            udpPort = safePort,
        )

        val socket = try {
            try {
                DatagramSocket(safeConfig.udpPort).apply {
                    soTimeout = 100
                    reuseAddress = true
                }
            } catch (_: Throwable) {
                // Fallback to ephemeral local port when receiving via NAT/ADB
                DatagramSocket().apply { soTimeout = 100 }
            }
        } catch (t: Throwable) {
            active.set(false)
            _state.value = _state.value.copy(
                isActive = false,
                lastError = "Ses bağlantısı açılamadı: ${t.localizedMessage ?: "Soket hatası"}",
                statusMessage = "Başlatılamadı",
            )
            return
        }
        udpSocket = socket

        if (notifyDaemon) {
            sendControlPayload(action = "start", config = safeConfig)
        }

        _state.value = _state.value.copy(
            isActive = true,
            config = safeConfig,
            packetsSent = 0L,
            packetsReceived = 0L,
            lastError = null,
            statusMessage = "Aktif: ${safeConfig.direction.label}",
        )

        if (needTx) {
            txJob = scope.launch { runMicCaptureLoop(socket, safeConfig, stopAllOnInitFail = !needRx) }
        }
        if (needRx) {
            rxJob = scope.launch { runSpeakerPlaybackLoop(socket, safeConfig, stopAllOnInitFail = !needTx) }
        }
    }

    fun handleIncomingControl(data: JSONObject) {
        runCatching {
            val action = data.optString("action")
            val dirWire = data.optString("direction", _state.value.config.direction.wireValue)
            val direction = AudioDirection.entries.firstOrNull { it.wireValue == dirWire }
                ?: _state.value.config.direction
            val sampleRate = data.optInt("sample_rate", _state.value.config.sampleRate)
            val channels = data.optInt("channels", _state.value.config.channels).coerceIn(1, 2)
            val port = data.optInt("udp_port", _state.value.config.udpPort).coerceIn(1024, 65535)

            when (action) {
                "start" -> start(AudioBridgeConfig(direction, sampleRate, channels, port), notifyDaemon = false)
                "stop" -> stop(notifyDaemon = false)
            }
        }
    }

    fun stop(notifyDaemon: Boolean = true) {
        val wasActive = active.getAndSet(false)

        val currentTx = txJob
        val currentRx = rxJob
        txJob = null
        rxJob = null
        runCatching { currentTx?.cancel() }
        runCatching { currentRx?.cancel() }

        val sock = udpSocket
        udpSocket = null
        runCatching { sock?.close() }

        if (wasActive && notifyDaemon) {
            sendControlPayload(action = "stop", config = _state.value.config)
        }
        _state.value = _state.value.copy(
            isActive = false,
            inputLevel = 0f,
            outputLevel = 0f,
            statusMessage = "Durduruldu",
        )
    }

    @SuppressLint("MissingPermission")
    private fun runMicCaptureLoop(
        socket: DatagramSocket,
        config: AudioBridgeConfig,
        stopAllOnInitFail: Boolean,
    ) {
        if (!hasRecordAudioPermission()) {
            handleInitFailure("Mikrofon izni gerekli. Lütfen mikrofon iznini onaylayın.", stopAllOnInitFail)
            return
        }

        val channelConfig = if (config.channels == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        // 20ms PCM16 frame size = sampleRate / 50 * channels * 2 bytes
        val frameBytes = ((config.sampleRate / 50) * config.channels * 2).coerceAtLeast(320)
        val rawMinBuf = runCatching {
            AudioRecord.getMinBufferSize(
                config.sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }.getOrDefault(AudioRecord.ERROR)
        val minBuf = if (rawMinBuf > 0) rawMinBuf.coerceAtLeast(frameBytes * 2) else frameBytes * 4

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                config.sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        } catch (_: SecurityException) {
            handleInitFailure("Mikrofon izni gerekli. Lütfen mikrofon iznini onaylayın.", stopAllOnInitFail)
            return
        } catch (t: Throwable) {
            handleInitFailure("Mikrofon başlatılamadı: ${t.localizedMessage ?: "Donanım hatası"}", stopAllOnInitFail)
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            handleInitFailure("Mikrofon başlatılamadı. Mikrofon iznini ve başka uygulamaları kontrol edin.", stopAllOnInitFail)
            return
        }

        val host = bridge.peerHostAddress.value.ifBlank { "127.0.0.1" }
        val targetAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
        val pcmBuffer = ByteArray(frameBytes)
        var sentCount = 0L

        try {
            recorder.startRecording()
            while (active.get() && scope.isActive && !socket.isClosed) {
                val read = recorder.read(pcmBuffer, 0, frameBytes)
                if (read > 0 && targetAddr != null && !socket.isClosed) {
                    val seq = txSeq.incrementAndGet()
                    val headerAndBody = ByteBuffer.allocate(12 + read).order(ByteOrder.BIG_ENDIAN).apply {
                        put('R'.code.toByte())
                        put('A'.code.toByte())
                        put('U'.code.toByte())
                        put('1'.code.toByte())
                        putInt(seq)
                        putShort(config.sampleRate.toShort())
                        put(config.channels.toByte())
                        put(0.toByte())
                        put(pcmBuffer, 0, read)
                    }.array()

                    runCatching {
                        socket.send(DatagramPacket(headerAndBody, headerAndBody.size, targetAddr, config.udpPort))
                    }
                    sentCount++
                    if (sentCount % 5L == 0L) {
                        _state.value = _state.value.copy(
                            inputLevel = computeNormalizedRms(pcmBuffer, read),
                            packetsSent = sentCount,
                        )
                    }
                } else if (read < 0) {
                    break
                }
            }
        } catch (t: Throwable) {
            if (active.get()) {
                _state.value = _state.value.copy(
                    lastError = "Ses gönderim hatası: ${t.localizedMessage ?: "Bağlantı kesildi"}",
                )
            }
        } finally {
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder.release() }
        }
    }

    private fun runSpeakerPlaybackLoop(
        socket: DatagramSocket,
        config: AudioBridgeConfig,
        stopAllOnInitFail: Boolean,
    ) {
        val channelMask = if (config.channels == 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val frameBytes = ((config.sampleRate / 50) * config.channels * 2).coerceAtLeast(320)
        val rawMinBuf = runCatching {
            AudioTrack.getMinBufferSize(
                config.sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }.getOrDefault(AudioTrack.ERROR)
        val minBuf = if (rawMinBuf > 0) rawMinBuf.coerceAtLeast(frameBytes * 2) else frameBytes * 4

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(config.sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (t: Throwable) {
            handleInitFailure("Hoparlör çıkışı başlatılamadı: ${t.localizedMessage ?: "Donanım hatası"}", stopAllOnInitFail)
            return
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            handleInitFailure("Hoparlör çıkışı başlatılamadı.", stopAllOnInitFail)
            return
        }

        val rxBuf = ByteArray(4096)
        val packet = DatagramPacket(rxBuf, rxBuf.size)
        var recvCount = 0L

        val punchHeader = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            put('R'.code.toByte())
            put('A'.code.toByte())
            put('U'.code.toByte())
            put('1'.code.toByte())
            putInt(0)
            putShort(config.sampleRate.toShort())
            put(config.channels.toByte())
            put(0.toByte())
        }.array()
        var lastPunchMs = 0L

        fun maybeSendPunch() {
            val now = System.currentTimeMillis()
            if (now - lastPunchMs < 2_000L) return
            val host = bridge.peerHostAddress.value.trim()
            if (host.isBlank()) return
            val targetAddr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return
            lastPunchMs = now
            runCatching {
                socket.send(DatagramPacket(punchHeader, punchHeader.size, targetAddr, config.udpPort))
            }
        }

        try {
            track.play()
            maybeSendPunch()
            while (active.get() && scope.isActive && !socket.isClosed) {
                maybeSendPunch()
                try {
                    socket.receive(packet)
                    val len = packet.length
                    if (len > 12 &&
                        rxBuf[0] == 'R'.code.toByte() &&
                        rxBuf[1] == 'A'.code.toByte() &&
                        rxBuf[2] == 'U'.code.toByte()
                    ) {
                        val pcmLen = len - 12
                        track.write(rxBuf, 12, pcmLen, AudioTrack.WRITE_NON_BLOCKING)
                        recvCount++
                        if (recvCount % 5L == 0L) {
                            val slice = rxBuf.copyOfRange(12, len)
                            _state.value = _state.value.copy(
                                outputLevel = computeNormalizedRms(slice, pcmLen),
                                packetsReceived = recvCount,
                            )
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal poll timeout so cancellation stays responsive
                }
            }
        } catch (t: Throwable) {
            if (active.get()) {
                _state.value = _state.value.copy(
                    lastError = "Ses alım hatası: ${t.localizedMessage ?: "Bağlantı kesildi"}",
                )
            }
        } finally {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            }
            runCatching { track.release() }
        }
    }

    private fun handleInitFailure(message: String, stopAll: Boolean) {
        if (stopAll) {
            active.set(false)
            runCatching { udpSocket?.close() }
            udpSocket = null
            _state.value = _state.value.copy(
                isActive = false,
                inputLevel = 0f,
                outputLevel = 0f,
                statusMessage = "Başlatılamadı",
                lastError = message,
            )
        } else {
            _state.value = _state.value.copy(lastError = message)
        }
    }

    private fun computeNormalizedRms(pcm16Le: ByteArray, length: Int): Float {
        if (length < 2) return 0f
        var sumSq = 0.0
        val sampleCount = minOf(length, pcm16Le.size) / 2
        if (sampleCount <= 0) return 0f
        for (i in 0 until sampleCount) {
            val lo = pcm16Le[i * 2].toInt() and 0xFF
            val hi = pcm16Le[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
        }
        return (sqrt(sumSq / sampleCount) * 2.2).toFloat().coerceIn(0f, 1f)
    }

    private fun sendControlPayload(action: String, config: AudioBridgeConfig) {
        runCatching {
            bridge.sendJson(FeatureModuleIds.M08_AUDIO_BRIDGE, "audio_bridge_control") {
                put("action", action)
                put("direction", config.direction.wireValue)
                put("sample_rate", config.sampleRate)
                put("channels", config.channels)
                put("udp_port", config.udpPort)
            }
        }
    }
}
