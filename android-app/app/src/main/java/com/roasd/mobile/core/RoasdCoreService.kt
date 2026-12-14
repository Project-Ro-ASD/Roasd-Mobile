package com.roasd.mobile.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.roasd.mobile.MainActivity
import com.roasd.mobile.R
import com.roasd.mobile.features.m12.RoasdNotificationBridge
import com.roasd.mobile.features.m15.BatteryGuardPrefs
import com.roasd.mobile.modules.M01TransportManager
import com.roasd.mobile.modules.M02ResumableTransfer
import com.roasd.mobile.modules.M03DropZoneSync
import com.roasd.mobile.modules.M04SafWebDavServer
import com.roasd.mobile.modules.M05SmartClipboard
import com.roasd.mobile.modules.M20QrPairingDiagnostics
import com.roasd.mobile.modules.TransferStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Neutral event contract forwarded to `:feature-modules` without circular dependencies.
 */
data class IncomingFeatureEvent(
    val id: String,
    val moduleId: String,
    val type: String,
    val jsonData: String,
    val sourceDevice: String,
    val receivedAtMs: Long = System.currentTimeMillis()
)

data class LocalBatterySnapshot(
    val percent: Int = -1,
    val charging: Boolean = false,
    val temperatureC: Double = 0.0
)

object RoasdServiceRegistry {
    private val _service = MutableStateFlow<RoasdCoreService?>(null)
    val service: StateFlow<RoasdCoreService?> = _service.asStateFlow()

    private val _shutdownEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val shutdownEvents: SharedFlow<Unit> = _shutdownEvents.asSharedFlow()

    @Volatile
    var isAppForeground: Boolean = true
        private set

    fun updateAppForeground(inForeground: Boolean) {
        isAppForeground = inForeground
        _service.value?.setAppForeground(inForeground)
    }

    internal fun attach(instance: RoasdCoreService) {
        _service.value = instance
        instance.setAppForeground(isAppForeground)
    }

    internal fun detach(instance: RoasdCoreService) {
        if (_service.value === instance) {
            _service.value = null
        }
    }

    internal fun emitShutdown() {
        _shutdownEvents.tryEmit(Unit)
    }
}

/**
 * Ultra-low-power Core Android Service.
 * - Uses START_NOT_STICKY (never zombie-restarts when user closes the app).
 * - Shuts down cleanly in onTaskRemoved() when swiped from Recents.
 * - Automatically enters 0%-CPU Deep Sleep 15s after going to background
 *   whenever no file transfer is actively in progress.
 */
class RoasdCoreService : LifecycleService() {
    companion object {
        const val CHANNEL_ID = "roasd_core_service"
        const val NOTIFICATION_ID = 47891
        const val ACTION_STOP = "com.roasd.mobile.action.STOP"
        const val DEEP_SLEEP_IDLE_DELAY_MS = 15_000L

        fun start(context: Context) {
            val intent = Intent(context, RoasdCoreService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }

        fun stopCompletely(context: Context) {
            RoasdServiceRegistry.service.value?.shutdownAndStop(closeUi = true)
            runCatching { context.stopService(Intent(context, RoasdCoreService::class.java)) }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): RoasdCoreService = this@RoasdCoreService
    }

    private val binder = LocalBinder()

    lateinit var identity: RoasdCrypto.DeviceIdentityKey
        private set

    lateinit var transportManager: M01TransportManager
        private set

    lateinit var transferModule: M02ResumableTransfer
        private set

    lateinit var dropZoneModule: M03DropZoneSync
        private set

    lateinit var webDavModule: M04SafWebDavServer
        private set

    lateinit var clipboardModule: M05SmartClipboard
        private set

    lateinit var pairingDiagnostics: M20QrPairingDiagnostics
        private set

    private val _incomingFeatureEvents = MutableSharedFlow<IncomingFeatureEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingFeatureEvents: SharedFlow<IncomingFeatureEvent> = _incomingFeatureEvents.asSharedFlow()

    private val _moduleStatuses = MutableStateFlow(defaultModuleStatuses())
    val moduleStatuses: StateFlow<List<ModuleStatusSnapshot>> = _moduleStatuses.asStateFlow()

    private val _localBattery = MutableStateFlow(LocalBatterySnapshot())
    val localBattery: StateFlow<LocalBatterySnapshot> = _localBattery.asStateFlow()

    @Volatile
    private var appInForeground: Boolean = true
    private var deepSleepJob: Job? = null
    private var dropZoneStarted: Boolean = false

    override fun onCreate() {
        super.onCreate()
        identity = RoasdCrypto.loadOrCreateIdentity(applicationContext)

        transportManager = M01TransportManager(
            context = applicationContext,
            scope = lifecycleScope,
            localDeviceProvider = { identity.toDeviceInfo() },
            onEnvelopeReceived = { envelope -> routeIncomingEnvelope(envelope) }
        )

        transferModule = M02ResumableTransfer(
            context = applicationContext,
            scope = lifecycleScope,
            localDeviceId = { identity.deviceId },
            sendEnvelope = { env -> transportManager.sendEnvelope(env) }
        )

        dropZoneModule = M03DropZoneSync(
            context = applicationContext,
            scope = lifecycleScope,
            localDeviceId = { identity.deviceId },
            sendEnvelope = { env -> transportManager.sendEnvelope(env) },
            onPushFileRequested = { file, relPath -> transferModule.sendFile(file, relPath) }
        )

        webDavModule = M04SafWebDavServer(
            context = applicationContext,
            scope = lifecycleScope,
            localDeviceId = { identity.deviceId },
            sendEnvelope = { env -> transportManager.sendEnvelope(env) }
        )

        clipboardModule = M05SmartClipboard(
            context = applicationContext,
            scope = lifecycleScope,
            localDeviceId = { identity.deviceId },
            sendEnvelope = { env -> transportManager.sendEnvelope(env) }
        )

        pairingDiagnostics = M20QrPairingDiagnostics(
            context = applicationContext,
            identity = identity,
            sendEnvelope = { env -> transportManager.sendEnvelope(env) },
            connectPeer = { host, port -> transportManager.connectTcp(host, port) }
        )

        createNotificationChannel()
        promoteToForeground("Hazır · Güç tasarrufu açık")

        // Only start essential lightweight modules (zero FileObservers, zero 15s battery polling, zero WebDAV at boot)
        runCatching { transportManager.start() }
        runCatching { clipboardModule.start() }

        observeModuleHealth()
        RoasdServiceRegistry.attach(this)
    }

    /**
     * Called by MainActivity onStart/onStop.
     * When backgrounded with no active transfer, the service gracefully enters 0%-CPU
     * deep sleep and stops itself after [DEEP_SLEEP_IDLE_DELAY_MS] so Samsung never
     * reports background heat or battery drain.
     */
    fun setAppForeground(inForeground: Boolean) {
        appInForeground = inForeground
        if (inForeground) {
            deepSleepJob?.cancel()
            deepSleepJob = null
            runCatching { transportManager.resumeFromSleep() }
            runCatching { clipboardModule.start() }
        } else {
            scheduleDeepSleepIfIdle()
        }
    }

    private fun scheduleDeepSleepIfIdle() {
        deepSleepJob?.cancel()
        deepSleepJob = lifecycleScope.launch {
            delay(DEEP_SLEEP_IDLE_DELAY_MS)
            if (appInForeground) return@launch
            val transferBusy = transferModule.transfers.value.any {
                it.status == TransferStatus.TRANSFERRING || it.status == TransferStatus.VERIFYING
            }
            val webDavBusy = webDavModule.state.value.running
            if (!transferBusy && !webDavBusy) {
                enterDeepSleepAndStop()
            }
        }
    }

    private fun enterDeepSleepAndStop() {
        deepSleepJob?.cancel()
        deepSleepJob = null
        if (::transportManager.isInitialized) runCatching { transportManager.pauseForSleep() }
        if (::clipboardModule.isInitialized) runCatching { clipboardModule.stop() }
        if (::dropZoneModule.isInitialized) runCatching { dropZoneModule.stop() }
        if (::webDavModule.isInitialized) runCatching { webDavModule.stop() }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    fun shutdownAndStop(closeUi: Boolean) {
        deepSleepJob?.cancel()
        deepSleepJob = null
        if (closeUi) {
            RoasdServiceRegistry.emitShutdown()
        }
        if (::clipboardModule.isInitialized) runCatching { clipboardModule.stop() }
        if (::webDavModule.isInitialized) runCatching { webDavModule.stop() }
        if (::dropZoneModule.isInitialized) runCatching { dropZoneModule.stop() }
        if (::transportManager.isInitialized) runCatching { transportManager.stop() }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIFICATION_ID)
        }
        runCatching { stopSelf() }
    }

    fun ensureDropZoneStartedAndRescan() {
        if (!dropZoneStarted) {
            dropZoneStarted = true
            runCatching { dropZoneModule.start() }
        }
        runCatching { dropZoneModule.rescanAllZones(broadcastManifest = true) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            shutdownAndStop(closeUi = true)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User swiped Roasd-Mobile away from Recents: immediately terminate service & notification!
        shutdownAndStop(closeUi = false)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        deepSleepJob?.cancel()
        deepSleepJob = null
        RoasdServiceRegistry.detach(this)
        if (::clipboardModule.isInitialized) runCatching { clipboardModule.stop() }
        if (::webDavModule.isInitialized) runCatching { webDavModule.stop() }
        if (::dropZoneModule.isInitialized) runCatching { dropZoneModule.stop() }
        if (::transportManager.isInitialized) runCatching { transportManager.stop() }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    fun signWithDeviceKey(message: ByteArray): String = identity.signB64(message)

    /**
     * Bridge hook used by `:feature-modules` to send JSON payloads over the active transport.
     */
    fun dispatchExternalPayload(moduleIdWire: String, payloadType: String, jsonData: String) {
        runCatching {
            val moduleId = ModuleId.fromWireName(moduleIdWire) ?: return
            val envelope = Envelope.create(
                module = moduleId,
                sourceDevice = identity.deviceId,
                payload = Payload.fromRawJson(payloadType, jsonData)
            )
            lifecycleScope.launch {
                runCatching { transportManager.sendEnvelope(envelope) }
            }
        }
    }

    fun sendNotificationEvent(event: NotificationEventData) {
        runCatching {
            val envelope = Envelope.create(
                module = ModuleId.M12SmartNotifications,
                sourceDevice = identity.deviceId,
                payload = Payload.of(PayloadTypes.NOTIFICATION_EVENT, event)
            )
            lifecycleScope.launch {
                runCatching { transportManager.sendEnvelope(envelope) }
            }
        }
    }

    fun requestFailover(preferred: TransportKind? = null) {
        lifecycleScope.launch {
            runCatching {
                if (preferred != null) {
                    transportManager.requestTransportSwitch(preferred, "manual_user_switch")
                } else {
                    transportManager.attemptFailover()
                }
            }
        }
    }

    fun connectToHost(host: String, port: Int = RoasdPorts.CONTROL_TLS_TCP) {
        lifecycleScope.launch {
            runCatching { transportManager.connectTcp(host, port) }
        }
    }

    fun runPingProbe() {
        lifecycleScope.launch {
            runCatching { transportManager.sendPingNow() }
        }
    }

    fun sendFileUri(uri: Uri) {
        runCatching { transferModule.sendUri(uri) }
    }

    fun setWebDavSafTree(uri: Uri) {
        runCatching { webDavModule.setSafTreeUri(uri) }
    }

    fun toggleWebDavServer(enable: Boolean) {
        runCatching {
            if (enable) webDavModule.start() else webDavModule.stop()
        }
    }

    private suspend fun routeIncomingEnvelope(envelope: Envelope) {
        runCatching {
            when (envelope.module) {
                ModuleId.M01MultiTransport -> transportManager.handleIncomingControl(envelope)
                ModuleId.M02ResumableTransfer -> transferModule.handleEnvelope(envelope)
                ModuleId.M03DropZoneSync -> dropZoneModule.handleEnvelope(envelope)
                ModuleId.M04LiveFilesystem -> {
                    if (envelope.payload.type == PayloadTypes.FILESYSTEM_MOUNT_INFO) {
                        webDavModule.announceMountInfo()
                    }
                }
                ModuleId.M05SmartClipboard -> clipboardModule.handleEnvelope(envelope)
                ModuleId.M20SecurityDiagnostics -> pairingDiagnostics.handleEnvelope(envelope)
                else -> {
                    val jsonText = envelope.payload.data.toString()
                    if (envelope.module == ModuleId.M12SmartNotifications &&
                        envelope.payload.type in setOf("dnd_state", "notification_reply", "notification_event")
                    ) {
                        runCatching {
                            RoasdNotificationBridge.handleIncomingEnvelope(
                                context = applicationContext,
                                type = envelope.payload.type,
                                data = JSONObject(jsonText)
                            )
                        }
                    } else if (envelope.module == ModuleId.M15BatteryThermal &&
                        envelope.payload.type == "battery_telemetry"
                    ) {
                        runCatching {
                            val obj = JSONObject(jsonText)
                            val role = obj.optString("device_role", "")
                            if (role == "phone" && obj.has("charge_limit_percent") && !obj.isNull("charge_limit_percent")) {
                                val remoteLimit = obj.optInt("charge_limit_percent", 80)
                                BatteryGuardPrefs.save(
                                    applicationContext,
                                    enabled = remoteLimit < 100,
                                    limitPercent = remoteLimit.coerceIn(70, 95)
                                )
                            }
                        }
                    }
                    _incomingFeatureEvents.tryEmit(
                        IncomingFeatureEvent(
                            id = envelope.id,
                            moduleId = envelope.module.wireName,
                            type = envelope.payload.type,
                            jsonData = jsonText,
                            sourceDevice = envelope.sourceDevice
                        )
                    )
                    Unit
                }
            }
        }
    }

    private fun observeModuleHealth() {
        lifecycleScope.launch {
            transportManager.status.collectLatest { st ->
                val state = if (st.connected) ModuleState.Active else ModuleState.Ready
                updateModuleStatus(
                    ModuleId.M01MultiTransport,
                    state,
                    if (st.connected) "${st.activeTransport.label} ile bağlı" else st.statusMessage
                )
                pairingDiagnostics.updateLocalDiagnostics(
                    activeTransport = st.activeTransport,
                    rttMs = st.rttMs,
                    jitterMs = st.jitterMs,
                    connected = st.connected
                )
                updateNotification(
                    if (st.connected) {
                        val name = st.peerDevice?.name ?: "Bilgisayar"
                        "$name bağlı · ${st.activeTransport.label}"
                    } else {
                        "Bağlantı bekleniyor"
                    }
                )
            }
        }

        lifecycleScope.launch {
            transferModule.transfers.collectLatest { list ->
                val activeCount = list.count { it.status == com.roasd.mobile.modules.TransferStatus.TRANSFERRING }
                updateModuleStatus(
                    ModuleId.M02ResumableTransfer,
                    if (activeCount > 0) ModuleState.Active else ModuleState.Ready,
                    if (activeCount > 0) "$activeCount aktif aktarım" else "Hazır"
                )
            }
        }

        lifecycleScope.launch {
            dropZoneModule.zones.collectLatest { zones ->
                val totalFiles = zones.sumOf { it.fileCount }
                updateModuleStatus(
                    ModuleId.M03DropZoneSync,
                    if (zones.isNotEmpty()) ModuleState.Active else ModuleState.Ready,
                    "${zones.size} klasör · $totalFiles dosya"
                )
            }
        }

        lifecycleScope.launch {
            webDavModule.state.collectLatest { wd ->
                updateModuleStatus(
                    ModuleId.M04LiveFilesystem,
                    if (wd.running) ModuleState.Active else ModuleState.Ready,
                    if (wd.running) "Açık (${wd.rootLabel})" else "Kapalı"
                )
            }
        }

        lifecycleScope.launch {
            clipboardModule.history.collectLatest { items ->
                updateModuleStatus(
                    ModuleId.M05SmartClipboard,
                    ModuleState.Active,
                    "${items.size} öğe · Gizlilik koruması açık"
                )
            }
        }

        lifecycleScope.launch {
            pairingDiagnostics.state.collectLatest { pd ->
                updateModuleStatus(
                    ModuleId.M20SecurityDiagnostics,
                    if (pd.trustedPeers.isNotEmpty()) ModuleState.Active else ModuleState.Ready,
                    "${pd.trustedPeers.size} güvenilir cihaz"
                )
            }
        }
    }

    private fun updateModuleStatus(id: ModuleId, state: ModuleState, summary: String) {
        _moduleStatuses.update { list ->
            list.map {
                if (it.id == id) it.copy(state = state, summary = summary) else it
            }
        }
    }

    private fun defaultModuleStatuses(): List<ModuleStatusSnapshot> =
        ModuleId.entries.map { module ->
            ModuleStatusSnapshot(
                id = module,
                state = ModuleState.Ready,
                enabled = true,
                summary = "Hazır"
            )
        }

    private fun createNotificationChannel() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.core_service_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.core_service_channel_desc)
                    setShowBadge(false)
                }
                val nm = getSystemService(NotificationManager::class.java)
                nm?.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, RoasdCoreService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStop = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(pendingOpen)
            .addAction(0, "Kapat", pendingStop)
            .build()
    }

    private fun promoteToForeground(statusText: String) {
        val notification = runCatching { buildNotification(statusText) }.getOrNull() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasBtPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            val primaryType = if (hasBtPermission) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, primaryType)
            }.onFailure {
                // Safe fallback to DATA_SYNC only (requires no runtime permission)
                runCatching {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                }
            }
        } else {
            runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
            }
        }
    }

    private fun updateNotification(statusText: String) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification(statusText))
        }
    }
}
