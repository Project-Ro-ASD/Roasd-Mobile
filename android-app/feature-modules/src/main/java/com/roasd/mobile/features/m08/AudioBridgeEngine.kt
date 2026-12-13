package com.roasd.mobile.features.m08

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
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
        description = "S24 FE mikrofonunu Fedora'da kablosuz PipeWire mikrofonu olarak kullanır.",
    ),
    PC_TO_PHONE_SPEAKER(
        wireValue = "pc_to_phone_speaker",
        label = "PC → Telefon Hoparlör",
        description = "Fedora sesini S24 FE hoparlörüne veya kulaklığına aktarır.",
    ),
    DUPLEX(
        wireValue = "duplex",
        label = "Çift Yönlü (Duplex)",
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
    val statusMessage: String = "Hazır (UDP ${RoasdPorts.AUDIO_BRIDGE_UDP} · 20ms frame)",
    val lastError: String? = null,
)

/**
 * M08: Low-latency Bidirectional Audio Bridge over UDP port 47896.
 *
 * Uses Android [AudioRecord] (`VOICE_COMMUNICATION` with hardware echo cancellation)
 * and low-latency [AudioTrack] streaming 20ms 48kHz PCM/Opus-ready frames to Fedora PipeWire.
 */
class AudioBridgeEngine(
    private val bridge: FeatureBridge,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)

    private val _state = MutableStateFlow(AudioBridgeState())
    val state: StateFlow<AudioBridgeState> = _state.asStateFlow()

    private var txJob: Job? = null
    private var rxJob: Job? = null
    private var udpSocket: DatagramSocket? = null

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
    fun start(config: AudioBridgeConfig = _state.value.config) {
        if (active.getAndSet(true)) return

        sendControlPayload(action = "start", config = config)

        val socket = try {
            DatagramSocket(config.udpPort).apply {
                soTimeout = 100
                reuseAddress = true
            }
        } catch (_: Exception) {
            // Fallback to ephemeral local port when receiving via NAT/ADB
            DatagramSocket().apply { soTimeout = 100 }
        }
        udpSocket = socket

        _state.value = _state.value.copy(
            isActive = true,
            config = config,
            packetsSent = 0L,
            packetsReceived = 0L,
            lastError = null,
            statusMessage = "Aktif: ${config.direction.label} (${config.sampleRate}Hz)",
        )

        val needTx = config.direction == AudioDirection.PHONE_TO_PC_MIC ||
            config.direction == AudioDirection.DUPLEX
        val needRx = config.direction == AudioDirection.PC_TO_PHONE_SPEAKER ||
            config.direction == AudioDirection.DUPLEX

        if (needTx) {
            txJob = scope.launch { runMicCaptureLoop(socket, config) }
        }
        if (needRx) {
            rxJob = scope.launch { runSpeakerPlaybackLoop(socket, config) }
        }
    }

    fun handleIncomingControl(data: JSONObject) {
        val action = data.optString("action")
        val dirWire = data.optString("direction", _state.value.config.direction.wireValue)
        val direction = AudioDirection.entries.firstOrNull { it.wireValue == dirWire }
            ?: _state.value.config.direction
        val sampleRate = data.optInt("sample_rate", _state.value.config.sampleRate)
        val channels = data.optInt("channels", _state.value.config.channels).coerceIn(1, 2)
        val port = data.optInt("udp_port", _state.value.config.udpPort)

        when (action) {
            "start" -> start(AudioBridgeConfig(direction, sampleRate, channels, port))
            "stop" -> stop(notifyDaemon = false)
        }
    }

    fun stop(notifyDaemon: Boolean = true) {
        val wasActive = active.getAndSet(false)
        txJob?.cancel()
        rxJob?.cancel()
        txJob = null
        rxJob = null

        runCatching { udpSocket?.close() }
        udpSocket = null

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
    private fun runMicCaptureLoop(socket: DatagramSocket, config: AudioBridgeConfig) {
        val channelConfig = if (config.channels == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        // 20ms PCM16 frame size = sampleRate / 50 * channels * 2 bytes
        val frameBytes = (config.sampleRate / 50) * config.channels * 2
        val minBuf = AudioRecord.getMinBufferSize(
            config.sampleRate,
            channelConfig,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(frameBytes * 2)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                config.sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        } catch (ex: Exception) {
            _state.value = _state.value.copy(lastError = "Mikrofon başlatılamadı: ${ex.message}")
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            _state.value = _state.value.copy(lastError = "AudioRecord başlatılamadı (RECORD_AUDIO izni gerekli)")
            return
        }

        val host = bridge.peerHostAddress.value.ifBlank { "127.0.0.1" }
        val targetAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
        val pcmBuffer = ByteArray(frameBytes)
        var sentCount = 0L

        try {
            recorder.startRecording()
            while (active.get() && scope.isActive) {
                val read = recorder.read(pcmBuffer, 0, frameBytes)
                if (read > 0 && targetAddr != null) {
                    val seq = txSeq.incrementAndGet()
                    val headerAndBody = ByteBuffer.allocate(12 + read).order(ByteOrder.BIG_ENDIAN).apply {
                        put('R'.code.toByte())
                        put('A'.code.toByte())
                        put('U'.code.toByte())
                        put('1'.code.toByte())
                        putInt(seq)
                        putShort(config.sampleRate.toShort())
                        put(config.channels.toByte())
                        put(0.toByte()) // 0 = PCM16LE (Opus-ready header flag)
                        put(pcmBuffer, 0, read)
                    }.array()

                    socket.send(DatagramPacket(headerAndBody, headerAndBody.size, targetAddr, config.udpPort))
                    sentCount++
                    if (sentCount % 5L == 0L) {
                        _state.value = _state.value.copy(
                            inputLevel = computeNormalizedRms(pcmBuffer, read),
                            packetsSent = sentCount,
                        )
                    }
                }
            }
        } catch (ex: Exception) {
            if (active.get()) {
                _state.value = _state.value.copy(lastError = "Ses gönderim hatası: ${ex.message}")
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun runSpeakerPlaybackLoop(socket: DatagramSocket, config: AudioBridgeConfig) {
        val channelMask = if (config.channels == 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val frameBytes = (config.sampleRate / 50) * config.channels * 2
        val minBuf = AudioTrack.getMinBufferSize(
            config.sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(frameBytes * 2)

        val track = AudioTrack.Builder()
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

        val rxBuf = ByteArray(4096)
        val packet = DatagramPacket(rxBuf, rxBuf.size)
        var recvCount = 0L

        try {
            track.play()
            while (active.get() && scope.isActive) {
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
        } catch (ex: Exception) {
            if (active.get()) {
                _state.value = _state.value.copy(lastError = "Ses alım hatası: ${ex.message}")
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private fun computeNormalizedRms(pcm16Le: ByteArray, length: Int): Float {
        if (length < 2) return 0f
        var sumSq = 0.0
        val sampleCount = length / 2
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
        bridge.sendJson(FeatureModuleIds.M08_AUDIO_BRIDGE, "audio_bridge_control") {
            put("action", action)
            put("direction", config.direction.wireValue)
            put("sample_rate", config.sampleRate)
            put("channels", config.channels)
            put("udp_port", config.udpPort)
        }
    }
}
