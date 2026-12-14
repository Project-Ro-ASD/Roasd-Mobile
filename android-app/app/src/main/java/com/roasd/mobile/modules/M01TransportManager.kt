package com.roasd.mobile.modules

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.roasd.mobile.core.DeviceInfo
import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.FrameCodec
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import com.roasd.mobile.core.PingData
import com.roasd.mobile.core.PongData
import com.roasd.mobile.core.RoasdJson
import com.roasd.mobile.core.RoasdPorts
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.core.TransportSwitchRequestData
import com.roasd.mobile.core.WireFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@Serializable
data class DiscoveryBeacon(
    val deviceId: String,
    val name: String,
    val os: String,
    val port: Int = RoasdPorts.CONTROL_TLS_TCP,
    val fingerprint: String
)

data class DiscoveredPeer(
    val deviceId: String,
    val name: String,
    val host: String,
    val port: Int,
    val fingerprint: String = "",
    val source: String = "udp",
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class TransportStatus(
    val connected: Boolean = false,
    val activeTransport: TransportKind = TransportKind.WifiLan,
    val preferredTransport: TransportKind? = null,
    val peerHost: String? = null,
    val peerPort: Int = RoasdPorts.CONTROL_TLS_TCP,
    val peerDevice: DeviceInfo? = null,
    val rttMs: Float = 0f,
    val jitterMs: Float = 0f,
    val discoveredPeers: List<DiscoveredPeer> = emptyList(),
    val isSleeping: Boolean = false,
    val statusMessage: String = "Bağlantı bekleniyor"
)

/**
 * Ultra-low-power Multi-Transport Manager (Wi-Fi LAN -> USB -> Bluetooth).
 * Zero MulticastLock, zero continuous background retries, stops UDP discovery
 * once connected, and enters 0%-CPU sleep immediately when idle.
 */
class M01TransportManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceProvider: () -> DeviceInfo,
    private val onEnvelopeReceived: suspend (Envelope) -> Unit
) {
    companion object {
        val ROASD_RFCOMM_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val CONNECT_TIMEOUT_MS = 2200
        private const val HEARTBEAT_INTERVAL_MS = 25_000L
        private const val HEARTBEAT_TIMEOUT_MS = 75_000L
        private const val UDP_BROADCAST_INTERVAL_MS = 12_000L
        private const val MAX_RTT_SAMPLES = 20
        private const val PREFS_NAME = "roasd_transport_prefs"
        private const val KEY_LAST_HOST = "last_host"
        private const val KEY_LAST_PORT = "last_port"
    }

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun saveLastConnectedHost(host: String, port: Int) {
        if (host.isBlank() || host == "127.0.0.1" || host == "localhost") return
        runCatching {
            prefs.edit().putString(KEY_LAST_HOST, host.trim()).putInt(KEY_LAST_PORT, port).apply()
        }
    }

    fun getLastConnectedHost(): Pair<String, Int>? = runCatching {
        val host = prefs.getString(KEY_LAST_HOST, null)?.trim()
        if (host.isNullOrBlank()) null else host to prefs.getInt(KEY_LAST_PORT, RoasdPorts.CONTROL_TLS_TCP)
    }.getOrNull()

    private val _status = MutableStateFlow(TransportStatus())
    val status: StateFlow<TransportStatus> = _status.asStateFlow()

    private val writeMutex = Mutex()
    private val pingSequence = AtomicLong(0)
    private val pendingPings = ConcurrentHashMap<Long, Long>()
    private val rttSamples = ArrayDeque<Float>()
    private val peersMap = ConcurrentHashMap<String, DiscoveredPeer>()

    @Volatile
    private var activeConnection: ActiveChannel? = null

    @Volatile
    private var lastPongAtMs: Long = 0L

    @Volatile
    private var isStarted: Boolean = false

    @Volatile
    private var isSleeping: Boolean = false

    private var udpDiscoveryJob: Job? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectOnceJob: Job? = null

    private class ActiveChannel(
        val transport: TransportKind,
        val host: String,
        val port: Int,
        val input: InputStream,
        val output: OutputStream,
        val closable: Closeable
    ) : Closeable {
        override fun close() {
            runCatching { closable.close() }
        }
    }

    fun start() {
        isStarted = true
        isSleeping = false
        _status.update { it.copy(isSleeping = false) }
        if (activeConnection == null) {
            runCatching { startUdpDiscoveryLoop() }
            tryReconnectOnce()
        }
    }

    /**
     * Pauses all network discovery, heartbeats, and idle sockets so the phone
     * consumes 0% CPU and zero Wi-Fi radio wakeups while not actively used.
     */
    fun pauseForSleep() {
        isSleeping = true
        runCatching { reconnectOnceJob?.cancel() }
        reconnectOnceJob = null
        runCatching { stopHeartbeatLoop() }
        runCatching { stopUdpDiscoveryLoop() }
        runCatching { disconnectInternal("Uyku modunda", restartDiscovery = false) }
        _status.update { it.copy(isSleeping = true, statusMessage = "Derin uyku (0% güç)") }
    }

    /**
     * Wakes cleanly when the user returns to the app: resumes passive LAN discovery
     * and performs a single lightweight reconnect attempt to the last known PC.
     */
    fun resumeFromSleep() {
        if (!isStarted) {
            start()
            return
        }
        isSleeping = false
        _status.update { it.copy(isSleeping = false) }
        if (activeConnection == null) {
            runCatching { startUdpDiscoveryLoop() }
            tryReconnectOnce()
        }
    }

    private fun tryReconnectOnce() {
        if (activeConnection != null || isSleeping) return
        reconnectOnceJob?.cancel()
        reconnectOnceJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val peer = peersMap.values.maxByOrNull { it.lastSeenMs }
                if (peer != null && connectTcp(peer.host, peer.port, TransportKind.WifiLan)) {
                    return@launch
                }
                val last = getLastConnectedHost()
                if (last != null && connectTcp(last.first, last.second, TransportKind.WifiLan)) {
                    return@launch
                }
                // Optional USB ADB reverse check (instant loopback refusal if no cable)
                connectUsbAdb()
            }
        }
    }

    fun stop() {
        isStarted = false
        isSleeping = true
        runCatching { reconnectOnceJob?.cancel() }
        reconnectOnceJob = null
        runCatching { stopHeartbeatLoop() }
        runCatching { stopUdpDiscoveryLoop() }
        runCatching { disconnectInternal("Bağlantı kapatıldı", restartDiscovery = false) }
    }

    suspend fun connectTcp(
        host: String,
        port: Int = RoasdPorts.CONTROL_TLS_TCP,
        transport: TransportKind = if (host == "127.0.0.1" || host == "localhost") {
            TransportKind.UsbAdb
        } else {
            TransportKind.WifiLan
        }
    ): Boolean = withContext(Dispatchers.IO) {
        if (host.isBlank() || port !in 1..65535) return@withContext false
        try {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host.trim(), port), CONNECT_TIMEOUT_MS)

            val channel = ActiveChannel(
                transport = transport,
                host = host.trim(),
                port = port,
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                closable = socket
            )
            if (transport == TransportKind.WifiLan) {
                saveLastConnectedHost(host.trim(), port)
            }
            attachChannel(channel)
            true
        } catch (_: Exception) {
            _status.update {
                it.copy(statusMessage = "${transport.label} ile bağlanılamadı")
            }
            false
        }
    }

    suspend fun connectUsbAdb(): Boolean =
        connectTcp("127.0.0.1", RoasdPorts.CONTROL_TLS_TCP, TransportKind.UsbAdb)

    suspend fun connectBluetoothRfcomm(preferredMac: String? = null): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                _status.update { it.copy(statusMessage = "Bluetooth izni gerekli") }
                return@withContext false
            }

            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter = btManager?.adapter ?: run {
                _status.update { it.copy(statusMessage = "Bluetooth kullanılamıyor") }
                return@withContext false
            }

            if (!adapter.isEnabled) {
                _status.update { it.copy(statusMessage = "Bluetooth kapalı") }
                return@withContext false
            }

            val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())

            val target = bonded.firstOrNull { dev ->
                runCatching {
                    if (!preferredMac.isNullOrBlank()) {
                        dev.address.equals(preferredMac, ignoreCase = true)
                    } else {
                        val hasRoasdUuid = runCatching {
                            dev.uuids?.any { it.uuid == ROASD_RFCOMM_UUID } == true
                        }.getOrDefault(false)
                        val n = dev.name.orEmpty().lowercase()
                        hasRoasdUuid ||
                            n.contains("fedora") ||
                            n.contains("linux") ||
                            n.contains("roasd") ||
                            n.contains("desktop") ||
                            n.contains("laptop") ||
                            n.contains("workstation")
                    }
                }.getOrDefault(false)
            } ?: run {
                _status.update { it.copy(statusMessage = "Bağlantı bekleniyor") }
                return@withContext false
            }

            val socket: BluetoothSocket = target.createRfcommSocketToServiceRecord(ROASD_RFCOMM_UUID)
            socket.connect()
            val channel = ActiveChannel(
                transport = TransportKind.BluetoothRfcomm,
                host = target.address,
                port = 0,
                input = socket.inputStream,
                output = socket.outputStream,
                closable = socket
            )
            attachChannel(channel)
            true
        }.getOrElse {
            _status.update { it.copy(statusMessage = "Bluetooth ile bağlanılamadı") }
            false
        }
    }

    suspend fun attemptFailover(preferred: TransportKind? = null): Boolean {
        val order = when (preferred) {
            TransportKind.UsbAdb -> listOf(TransportKind.UsbAdb, TransportKind.WifiLan, TransportKind.BluetoothRfcomm)
            TransportKind.BluetoothRfcomm -> listOf(TransportKind.BluetoothRfcomm, TransportKind.WifiLan, TransportKind.UsbAdb)
            else -> listOf(TransportKind.WifiLan, TransportKind.UsbAdb, TransportKind.BluetoothRfcomm)
        }

        for (candidate in order) {
            val ok = runCatching {
                when (candidate) {
                    TransportKind.WifiLan -> {
                        val peer = peersMap.values.maxByOrNull { it.lastSeenMs }
                        val connectedPeer = peer != null && connectTcp(peer.host, peer.port, TransportKind.WifiLan)
                        if (connectedPeer) {
                            true
                        } else {
                            val last = getLastConnectedHost()
                            last != null && connectTcp(last.first, last.second, TransportKind.WifiLan)
                        }
                    }
                    TransportKind.UsbAdb -> connectUsbAdb()
                    TransportKind.BluetoothRfcomm -> connectBluetoothRfcomm()
                    TransportKind.BluetoothBle -> false
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    suspend fun requestTransportSwitch(preferred: TransportKind, reason: String) {
        runCatching {
            _status.update { it.copy(preferredTransport = preferred) }
            sendEnvelope(
                Envelope.create(
                    module = ModuleId.M01MultiTransport,
                    sourceDevice = localDeviceProvider().deviceId,
                    payload = Payload.of(
                        PayloadTypes.TRANSPORT_SWITCH_REQUEST,
                        TransportSwitchRequestData(preferred = preferred, reason = reason)
                    )
                )
            )
            disconnectInternal("${preferred.label} bağlantısına geçiliyor...")
            attemptFailover(preferred)
        }
    }

    suspend fun sendEnvelope(envelope: Envelope): Boolean {
        val frame = runCatching { FrameCodec.fromEnvelope(envelope) }.getOrNull() ?: return false
        return sendFrame(frame)
    }

    suspend fun sendFrame(frame: WireFrame): Boolean = withContext(Dispatchers.IO) {
        val channel = activeConnection ?: return@withContext false
        writeMutex.withLock {
            try {
                FrameCodec.writeTo(frame, channel.output)
                true
            } catch (_: Exception) {
                disconnectInternal("Bağlantı kesildi")
                false
            }
        }
    }

    suspend fun sendPingNow(): Boolean = runCatching {
        val seq = pingSequence.incrementAndGet()
        val now = System.currentTimeMillis()
        pendingPings[seq] = now
        val env = Envelope.create(
            module = ModuleId.M01MultiTransport,
            sourceDevice = localDeviceProvider().deviceId,
            payload = Payload.of(PayloadTypes.PING, PingData(seq = seq, sentUnixMs = now))
        )
        sendEnvelope(env)
    }.getOrDefault(false)

    suspend fun handleIncomingControl(envelope: Envelope) {
        runCatching {
            when (envelope.payload.type) {
                PayloadTypes.HELLO -> {
                    runCatching { envelope.payload.decodeData<DeviceInfo>() }.onSuccess { peer ->
                        _status.update {
                            it.copy(
                                peerDevice = peer,
                                statusMessage = "${peer.name} · ${it.activeTransport.label}"
                            )
                        }
                    }
                }
                PayloadTypes.PING -> {
                    runCatching { envelope.payload.decodeData<PingData>() }.onSuccess { ping ->
                        val pong = Envelope.create(
                            module = ModuleId.M01MultiTransport,
                            sourceDevice = localDeviceProvider().deviceId,
                            targetDevice = envelope.sourceDevice,
                            payload = Payload.of(
                                PayloadTypes.PONG,
                                PongData(
                                    seq = ping.seq,
                                    sentUnixMs = ping.sentUnixMs,
                                    recvUnixMs = System.currentTimeMillis()
                                )
                            )
                        )
                        sendEnvelope(pong)
                    }
                }
                PayloadTypes.PONG -> {
                    runCatching { envelope.payload.decodeData<PongData>() }.onSuccess { pong ->
                        recordPong(pong)
                    }
                }
                PayloadTypes.TRANSPORT_SWITCH_REQUEST -> {
                    runCatching { envelope.payload.decodeData<TransportSwitchRequestData>() }.onSuccess { req ->
                        scope.launch { attemptFailover(req.preferred) }
                    }
                    Unit
                }
                else -> Unit
            }
            Unit
        }
    }

    fun recordPong(pong: PongData, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            lastPongAtMs = nowMs
            val sentAt = pendingPings.remove(pong.seq) ?: pong.sentUnixMs
            val rtt = (nowMs - sentAt).coerceAtLeast(0L).toFloat()
            val (avgRtt, jitter) = synchronized(rttSamples) {
                rttSamples.addLast(rtt)
                while (rttSamples.size > MAX_RTT_SAMPLES) {
                    rttSamples.removeFirst()
                }
                val mean = rttSamples.average().toFloat()
                val jit = if (rttSamples.size >= 2) {
                    rttSamples.zipWithNext { a, b -> abs(b - a) }.average().toFloat()
                } else {
                    0f
                }
                mean to jit
            }
            _status.update { it.copy(rttMs = avgRtt, jitterMs = jitter) }
        }
    }

    fun triggerUdpDiscoveryBroadcast() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val info = localDeviceProvider()
                val deviceJson = org.json.JSONObject().apply {
                    put("device_id", info.deviceId)
                    put("name", info.name)
                    put("os", info.os)
                    put("model", info.model)
                    put("public_key_b64", info.publicKeyB64)
                    put("fingerprint", info.fingerprint)
                    put("protocol_version", info.protocolVersion)
                }
                val beaconJson = org.json.JSONObject().apply {
                    put("magic", "ROASD_DISCOVERY_V1")
                    put("device", deviceJson)
                    put("control_port", RoasdPorts.CONTROL_TLS_TCP)
                    put("sent_unix_ms", System.currentTimeMillis())
                }.toString()
                val bytes = beaconJson.toByteArray(Charsets.UTF_8)
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    val packet = DatagramPacket(
                        bytes,
                        bytes.size,
                        InetAddress.getByName("255.255.255.255"),
                        RoasdPorts.DISCOVERY_UDP
                    )
                    sock.send(packet)
                }
            }
        }
    }

    private fun attachChannel(channel: ActiveChannel) {
        disconnectInternal("Bağlanılıyor...", restartDiscovery = false)
        activeConnection = channel
        isSleeping = false
        lastPongAtMs = System.currentTimeMillis()
        // Stop UDP discovery completely once connected — zero idle sockets or broadcasts!
        runCatching { stopUdpDiscoveryLoop() }
        runCatching { startHeartbeatLoop() }
        _status.update {
            it.copy(
                connected = true,
                isSleeping = false,
                activeTransport = channel.transport,
                peerHost = channel.host,
                peerPort = channel.port,
                statusMessage = "${channel.transport.label} ile bağlı"
            )
        }

        scope.launch {
            runCatching {
                sendEnvelope(
                    Envelope.create(
                        module = ModuleId.M01MultiTransport,
                        sourceDevice = localDeviceProvider().deviceId,
                        payload = Payload.of(PayloadTypes.HELLO, localDeviceProvider())
                    )
                )
                sendPingNow()
            }
        }

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && activeConnection === channel) {
                    val frame = FrameCodec.readFrom(channel.input)
                    lastPongAtMs = System.currentTimeMillis()
                    if (frame.kind == com.roasd.mobile.core.FrameKind.JsonEnvelope) {
                        val envelope = runCatching { FrameCodec.toEnvelope(frame) }.getOrNull()
                        if (envelope != null) {
                            runCatching { onEnvelopeReceived(envelope) }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // normal shutdown
            } catch (_: Exception) {
                if (activeConnection === channel) {
                    disconnectInternal("Bağlantı kesildi")
                }
            }
        }
    }

    private fun disconnectInternal(reason: String, restartDiscovery: Boolean = true) {
        runCatching { stopHeartbeatLoop() }
        runCatching { readerJob?.cancel() }
        readerJob = null
        runCatching { activeConnection?.close() }
        activeConnection = null
        _status.update {
            it.copy(
                connected = false,
                statusMessage = reason
            )
        }
        if (restartDiscovery && isStarted && !isSleeping) {
            runCatching { startUdpDiscoveryLoop() }
        }
    }

    private fun stopUdpDiscoveryLoop() {
        runCatching { udpDiscoveryJob?.cancel() }
        udpDiscoveryJob = null
    }

    private fun startUdpDiscoveryLoop() {
        if (activeConnection != null || isSleeping || udpDiscoveryJob?.isActive == true) return
        udpDiscoveryJob = scope.launch(Dispatchers.IO) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 5000
                    bind(InetSocketAddress(RoasdPorts.DISCOVERY_UDP))
                }
                val buf = ByteArray(4096)
                var lastBroadcastMs = 0L
                while (isActive && !isSleeping && activeConnection == null) {
                    val now = System.currentTimeMillis()
                    if (now - lastBroadcastMs >= UDP_BROADCAST_INTERVAL_MS) {
                        lastBroadcastMs = now
                        triggerUdpDiscoveryBroadcast()
                    }
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        val senderIp = packet.address?.hostAddress ?: continue
                        val localId = localDeviceProvider().deviceId
                        runCatching {
                            val json = org.json.JSONObject(raw)
                            val peer = if (json.optString("magic") == "ROASD_DISCOVERY_V1" && json.has("device")) {
                                val dev = json.getJSONObject("device")
                                val devId = dev.optString("device_id")
                                if (devId.isNotBlank() && devId != localId) {
                                    DiscoveredPeer(
                                        deviceId = devId,
                                        name = dev.optString("name", "Fedora Bilgisayar"),
                                        host = senderIp,
                                        port = json.optInt("control_port", RoasdPorts.CONTROL_TLS_TCP),
                                        fingerprint = dev.optString("fingerprint", ""),
                                        source = "udp"
                                    )
                                } else null
                            } else {
                                val beacon = RoasdJson.codec.decodeFromString(DiscoveryBeacon.serializer(), raw)
                                if (beacon.deviceId != localId) {
                                    DiscoveredPeer(
                                        deviceId = beacon.deviceId,
                                        name = beacon.name,
                                        host = senderIp,
                                        port = beacon.port,
                                        fingerprint = beacon.fingerprint,
                                        source = "udp"
                                    )
                                } else null
                            }
                            if (peer != null) {
                                registerDiscoveredPeer(peer)
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // passive timeout while awaiting LAN peer
                    } catch (_: Exception) {
                        // ignore transient receive errors
                    }
                }
            } catch (_: CancellationException) {
                // normal shutdown
            } catch (_: Exception) {
                // UDP port unavailable
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun stopHeartbeatLoop() {
        runCatching { heartbeatJob?.cancel() }
        heartbeatJob = null
    }

    private fun startHeartbeatLoop() {
        stopHeartbeatLoop()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && !isSleeping && activeConnection != null) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (!isActive || isSleeping || activeConnection == null) break
                runCatching {
                    val now = System.currentTimeMillis()
                    if (lastPongAtMs > 0L && now - lastPongAtMs > HEARTBEAT_TIMEOUT_MS) {
                        disconnectInternal("Bağlantı zaman aşımı")
                    } else {
                        sendPingNow()
                    }
                }
            }
        }
    }

    private fun registerDiscoveredPeer(peer: DiscoveredPeer) {
        peersMap[peer.deviceId] = peer
        publishPeers()
    }

    private fun publishPeers() {
        _status.update {
            it.copy(discoveredPeers = peersMap.values.sortedByDescending { p -> p.lastSeenMs })
        }
    }
}
