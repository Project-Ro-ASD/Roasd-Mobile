package com.roasd.mobile.modules

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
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
    val statusMessage: String = "Hazır — Fedora bekleniyor"
)

/**
 * Module M01: Multi-Transport Failover Manager.
 * Priority order: Wi-Fi LAN (NsdManager mDNS + UDP 47890 -> TCP 47891)
 * -> USB-ADB (127.0.0.1:47891 via `adb reverse`)
 * -> Bluetooth RFCOMM fallback.
 */
class M01TransportManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceProvider: () -> DeviceInfo,
    private val onEnvelopeReceived: suspend (Envelope) -> Unit
) {
    companion object {
        val ROASD_RFCOMM_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val HEARTBEAT_INTERVAL_MS = 5000L
        private const val HEARTBEAT_TIMEOUT_MS = 12000L
        private const val MAX_RTT_SAMPLES = 20
    }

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

    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var udpDiscoveryJob: Job? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var autoFailoverJob: Job? = null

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
        startNsdDiscovery()
        startUdpDiscoveryLoop()
        startHeartbeatLoop()
        startAutoFailoverLoop()
    }

    fun stop() {
        autoFailoverJob?.cancel()
        heartbeatJob?.cancel()
        udpDiscoveryJob?.cancel()
        stopNsdDiscovery()
        disconnectInternal("Durduruldu")
    }

    /**
     * Connects explicitly to a host/port (e.g. from M20 QR pairing or manual selection).
     */
    suspend fun connectTcp(
        host: String,
        port: Int = RoasdPorts.CONTROL_TLS_TCP,
        transport: TransportKind = if (host == "127.0.0.1" || host == "localhost") {
            TransportKind.UsbAdb
        } else {
            TransportKind.WifiLan
        }
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

            val channel = ActiveChannel(
                transport = transport,
                host = host,
                port = port,
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                closable = socket
            )
            attachChannel(channel)
            true
        } catch (e: Exception) {
            _status.update {
                it.copy(statusMessage = "${transport.label} ($host:$port) bağlanamadı: ${e.message}")
            }
            false
        }
    }

    /**
     * Attempts USB-ADB reverse tunnel (`adb reverse tcp:47891 tcp:47891`).
     */
    suspend fun connectUsbAdb(): Boolean =
        connectTcp("127.0.0.1", RoasdPorts.CONTROL_TLS_TCP, TransportKind.UsbAdb)

    /**
     * Attempts Bluetooth RFCOMM socket fallback to a paired Fedora host.
     */
    suspend fun connectBluetoothRfcomm(preferredMac: String? = null): Boolean = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _status.update { it.copy(statusMessage = "Bluetooth RFCOMM için BLUETOOTH_CONNECT izni gerekli") }
            return@withContext false
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btManager?.adapter ?: run {
            _status.update { it.copy(statusMessage = "Bluetooth adaptörü bulunamadı") }
            return@withContext false
        }

        if (!adapter.isEnabled) {
            _status.update { it.copy(statusMessage = "Bluetooth kapalı") }
            return@withContext false
        }

        val bonded = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            emptySet()
        }

        val target = bonded.firstOrNull { dev ->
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
        } ?: run {
            _status.update { it.copy(statusMessage = "Roasd uyumlu eşleştirilmiş Bluetooth host bulunamadı (Wi-Fi/USB bekleniyor)") }
            return@withContext false
        }

        try {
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
        } catch (e: Exception) {
            _status.update {
                it.copy(statusMessage = "Bluetooth RFCOMM bağlanamadı: ${e.message}")
            }
            false
        }
    }

    /**
     * Executes automatic multi-transport failover in priority order:
     * 1. Wi-Fi LAN discovered peers
     * 2. USB-ADB loopback (`127.0.0.1:47891`)
     * 3. Bluetooth RFCOMM fallback
     */
    suspend fun attemptFailover(preferred: TransportKind? = null): Boolean {
        val order = when (preferred) {
            TransportKind.UsbAdb -> listOf(TransportKind.UsbAdb, TransportKind.WifiLan, TransportKind.BluetoothRfcomm)
            TransportKind.BluetoothRfcomm -> listOf(TransportKind.BluetoothRfcomm, TransportKind.WifiLan, TransportKind.UsbAdb)
            else -> listOf(TransportKind.WifiLan, TransportKind.UsbAdb, TransportKind.BluetoothRfcomm)
        }

        for (candidate in order) {
            when (candidate) {
                TransportKind.WifiLan -> {
                    val peer = peersMap.values.maxByOrNull { it.lastSeenMs }
                    if (peer != null && connectTcp(peer.host, peer.port, TransportKind.WifiLan)) {
                        return true
                    }
                }
                TransportKind.UsbAdb -> {
                    if (connectUsbAdb()) return true
                }
                TransportKind.BluetoothRfcomm -> {
                    if (connectBluetoothRfcomm()) return true
                }
                TransportKind.BluetoothBle -> Unit
            }
        }
        return false
    }

    suspend fun requestTransportSwitch(preferred: TransportKind, reason: String) {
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
        disconnectInternal("${preferred.label} taşıyıcısına geçiliyor...")
        attemptFailover(preferred)
    }

    suspend fun sendEnvelope(envelope: Envelope): Boolean {
        val frame = FrameCodec.fromEnvelope(envelope)
        return sendFrame(frame)
    }

    suspend fun sendFrame(frame: WireFrame): Boolean = withContext(Dispatchers.IO) {
        val channel = activeConnection ?: return@withContext false
        writeMutex.withLock {
            try {
                FrameCodec.writeTo(frame, channel.output)
                true
            } catch (e: Exception) {
                disconnectInternal("Gönderim hatası: ${e.message}")
                false
            }
        }
    }

    suspend fun sendPingNow(): Boolean {
        val seq = pingSequence.incrementAndGet()
        val now = System.currentTimeMillis()
        pendingPings[seq] = now
        val env = Envelope.create(
            module = ModuleId.M01MultiTransport,
            sourceDevice = localDeviceProvider().deviceId,
            payload = Payload.of(PayloadTypes.PING, PingData(seq = seq, sentUnixMs = now))
        )
        return sendEnvelope(env)
    }

    suspend fun handleIncomingControl(envelope: Envelope) {
        when (envelope.payload.type) {
            PayloadTypes.HELLO -> {
                runCatching { envelope.payload.decodeData<DeviceInfo>() }.onSuccess { peer ->
                    _status.update {
                        it.copy(
                            peerDevice = peer,
                            statusMessage = "${peer.name} bağlı (${it.activeTransport.label})"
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
            }
        }
    }

    fun recordPong(pong: PongData, nowMs: Long = System.currentTimeMillis()) {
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

    fun triggerUdpDiscoveryBroadcast() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val info = localDeviceProvider()
                val beacon = DiscoveryBeacon(
                    deviceId = info.deviceId,
                    name = info.name,
                    os = info.os,
                    port = RoasdPorts.CONTROL_TLS_TCP,
                    fingerprint = info.fingerprint
                )
                val bytes = RoasdJson.codec.encodeToString(beacon).toByteArray(Charsets.UTF_8)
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
        disconnectInternal("Yeni bağlantıya geçiliyor")
        activeConnection = channel
        lastPongAtMs = System.currentTimeMillis()
        _status.update {
            it.copy(
                connected = true,
                activeTransport = channel.transport,
                peerHost = channel.host,
                peerPort = channel.port,
                statusMessage = "${channel.transport.label} üzerinden bağlı (${channel.host})"
            )
        }

        // Send Hello immediately
        scope.launch {
            sendEnvelope(
                Envelope.create(
                    module = ModuleId.M01MultiTransport,
                    sourceDevice = localDeviceProvider().deviceId,
                    payload = Payload.of(PayloadTypes.HELLO, localDeviceProvider())
                )
            )
            sendPingNow()
        }

        // Start reader loop
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && activeConnection === channel) {
                    val frame = FrameCodec.readFrom(channel.input)
                    if (frame.kind == com.roasd.mobile.core.FrameKind.JsonEnvelope) {
                        val envelope = FrameCodec.toEnvelope(frame)
                        onEnvelopeReceived(envelope)
                    }
                }
            } catch (_: CancellationException) {
                // normal shutdown
            } catch (e: Exception) {
                if (activeConnection === channel) {
                    disconnectInternal("Bağlantı koptu: ${e.message ?: "EOF"}")
                }
            }
        }
    }

    private fun disconnectInternal(reason: String) {
        readerJob?.cancel()
        readerJob = null
        activeConnection?.close()
        activeConnection = null
        _status.update {
            it.copy(
                connected = false,
                statusMessage = reason
            )
        }
    }

    private fun startNsdDiscovery() {
        runCatching {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("roasd_mdns_lock")?.apply {
                setReferenceCounted(true)
                acquire()
            }

            val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = manager

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = resolved.host?.hostAddress ?: return
                            val port = resolved.port.takeIf { it > 0 } ?: RoasdPorts.CONTROL_TLS_TCP
                            registerDiscoveredPeer(
                                DiscoveredPeer(
                                    deviceId = resolved.serviceName,
                                    name = resolved.serviceName,
                                    host = host,
                                    port = port,
                                    source = "mdns"
                                )
                            )
                        }
                    })
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    peersMap.remove(serviceInfo.serviceName)
                    publishPeers()
                }
            }
            nsdListener = listener
            manager.discoverServices(RoasdPorts.MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun stopNsdDiscovery() {
        runCatching {
            val listener = nsdListener
            if (listener != null) {
                nsdManager?.stopServiceDiscovery(listener)
            }
        }
        nsdListener = null
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }

    private fun startUdpDiscoveryLoop() {
        udpDiscoveryJob = scope.launch(Dispatchers.IO) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 3000
                    bind(InetSocketAddress(RoasdPorts.DISCOVERY_UDP))
                }
                val buf = ByteArray(4096)
                while (isActive) {
                    triggerUdpDiscoveryBroadcast()
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        val senderIp = packet.address.hostAddress ?: continue
                        val localId = localDeviceProvider().deviceId
                        runCatching {
                            val beacon = RoasdJson.codec.decodeFromString(DiscoveryBeacon.serializer(), raw)
                            if (beacon.deviceId != localId) {
                                registerDiscoveredPeer(
                                    DiscoveredPeer(
                                        deviceId = beacon.deviceId,
                                        name = beacon.name,
                                        host = senderIp,
                                        port = beacon.port,
                                        fingerprint = beacon.fingerprint,
                                        source = "udp"
                                    )
                                )
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // periodic timeout is expected
                    }
                }
            } catch (_: CancellationException) {
                // normal shutdown
            } catch (_: Exception) {
                // UDP port may be busy or network unavailable; fallback continues via ADB/BT
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (activeConnection != null) {
                    val now = System.currentTimeMillis()
                    if (lastPongAtMs > 0L && now - lastPongAtMs > HEARTBEAT_TIMEOUT_MS) {
                        disconnectInternal("Heartbeat zaman aşımı — yedek taşıyıcı deneniyor")
                        attemptFailover(_status.value.preferredTransport)
                    } else {
                        sendPingNow()
                    }
                }
            }
        }
    }

    private fun startAutoFailoverLoop() {
        autoFailoverJob = scope.launch(Dispatchers.IO) {
            delay(1500)
            while (isActive) {
                if (activeConnection == null) {
                    attemptFailover(_status.value.preferredTransport)
                }
                delay(8000)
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
