package com.roasd.mobile.features.m06

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated `mediaProjection` foreground service required on Android 14–17 (API 34–37)
 * BEFORE calling `MediaProjectionManager.getMediaProjection(resultCode, data)`.
 */
class ScreenMirrorForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            onStopRequestedCallback.get()?.invoke()
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        val started = promoteToForeground()
        if (!started) {
            isForegroundActive.set(false)
            readyDeferredRef.getAndSet(null)?.complete(false)
            runCatching { stopSelf() }
            return START_NOT_STICKY
        }

        isForegroundActive.set(true)
        lastStartError.set(null)
        readyDeferredRef.getAndSet(null)?.complete(true)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isForegroundActive.set(false)
        readyDeferredRef.getAndSet(null)?.complete(false)
        super.onDestroy()
    }

    private fun promoteToForeground(): Boolean {
        return try {
            ensureNotificationChannel()
            val notification = buildNotification()
            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                serviceType,
            )
            true
        } catch (t: Throwable) {
            lastStartError.set(t.localizedMessage ?: t.javaClass.simpleName)
            false
        }
    }

    private fun ensureNotificationChannel() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Ekran Yansıtma",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Telefon ekranı bilgisayara yansıtılırken gösterilir."
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, ScreenMirrorForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Ekran Yansıtma Aktif")
            .setContentText("Telefon ekranınız bilgisayara aktarılıyor.")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Durdur", stopPendingIntent)
            .build()
    }

    private fun stopForegroundSafely() {
        isForegroundActive.set(false)
        readyDeferredRef.getAndSet(null)?.complete(false)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    companion object {
        const val NOTIFICATION_ID: Int = 47894
        const val CHANNEL_ID: String = "roasd_screen_mirror"
        const val ACTION_START: String = "com.roasd.mobile.features.m06.ACTION_START"
        const val ACTION_STOP: String = "com.roasd.mobile.features.m06.ACTION_STOP"

        private val isForegroundActive = AtomicBoolean(false)
        private val readyDeferredRef = AtomicReference<CompletableDeferred<Boolean>?>(null)
        private val lastStartError = AtomicReference<String?>(null)
        private val onStopRequestedCallback = AtomicReference<(() -> Unit)?>(null)

        fun isRunningInForeground(): Boolean = isForegroundActive.get()

        fun lastErrorMessage(): String? = lastStartError.get()

        fun setOnStopRequestedListener(listener: (() -> Unit)?) {
            onStopRequestedCallback.set(listener)
        }

        /**
         * Starts [ScreenMirrorForegroundService] and suspends until `ServiceCompat.startForeground`
         * with `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` has completed.
         */
        suspend fun startAndAwaitForeground(
            context: Context,
            timeoutMs: Long = 5_000L,
        ): Boolean {
            val appCtx = context.applicationContext
            val deferred = CompletableDeferred<Boolean>()
            readyDeferredRef.getAndSet(deferred)?.complete(false)
            lastStartError.set(null)

            val startResult = runCatching {
                val intent = Intent(appCtx, ScreenMirrorForegroundService::class.java).apply {
                    action = ACTION_START
                }
                ContextCompat.startForegroundService(appCtx, intent)
            }

            if (startResult.isFailure) {
                val err = startResult.exceptionOrNull()
                lastStartError.set(err?.localizedMessage ?: err?.javaClass?.simpleName)
                readyDeferredRef.compareAndSet(deferred, null)
                deferred.complete(false)
                return false
            }

            val ok = withTimeoutOrNull(timeoutMs) { deferred.await() } == true
            if (!ok) {
                readyDeferredRef.compareAndSet(deferred, null)
                stop(appCtx)
            }
            return ok
        }

        fun stop(context: Context) {
            isForegroundActive.set(false)
            readyDeferredRef.getAndSet(null)?.complete(false)
            runCatching {
                val appCtx = context.applicationContext
                appCtx.stopService(Intent(appCtx, ScreenMirrorForegroundService::class.java))
            }
        }
    }
}
