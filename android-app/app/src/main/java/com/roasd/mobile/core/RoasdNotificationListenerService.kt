package com.roasd.mobile.core

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureEnvelope
import com.roasd.mobile.features.m12.RoasdNotificationBridge
import com.roasd.mobile.features.m13.OtpExtractor
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * System NotificationListenerService bridging Android notifications to RoasdCoreService
 * and RoasdNotificationBridge (preserving inline reply handles, thumbnails, dismiss sync,
 * and automatic 2FA/OTP extraction).
 */
class RoasdNotificationListenerService : NotificationListenerService() {

    private val emptyIncoming = MutableSharedFlow<FeatureEnvelope>().asSharedFlow()

    private val serviceBridge = object : FeatureBridge {
        override fun sendPayload(moduleId: String, type: String, jsonData: String) {
            RoasdServiceRegistry.service.value?.dispatchExternalPayload(moduleId, type, jsonData)
        }

        override val incomingEvents: SharedFlow<FeatureEnvelope> = emptyIncoming
    }

    override fun onCreate() {
        super.onCreate()
        RoasdNotificationBridge.registerCancelHandler { key -> cancelNotificationByKey(key) }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        RoasdNotificationBridge.registerCancelHandler { key -> cancelNotificationByKey(key) }
    }

    override fun onDestroy() {
        RoasdNotificationBridge.registerCancelHandler(null)
        super.onDestroy()
    }

    fun cancelNotificationByKey(key: String) {
        runCatching { cancelNotification(key) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Zero CPU/memory overhead while Roasd is asleep or closed
        if (RoasdServiceRegistry.service.value == null) return
        runCatching {
            if (sbn == null || sbn.packageName == packageName) return

            // Delegate to RoasdNotificationBridge (prefers EXTRA_BIG_TEXT, preserves reply handles,
            // extracts thumbnails, dispatches notification_event, and calls OtpExtractor.extractAndDispatch).
            RoasdNotificationBridge.onNotificationPosted(
                context = applicationContext,
                sbn = sbn,
                bridge = serviceBridge
            )

            // Ensure OTP is recorded locally even if auto-capture toggle was off
            val extras = sbn.notification?.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
            if (title.isBlank() && body.isBlank()) return
            if (!RoasdNotificationBridge.autoOtpCapture.value) {
                val appName = runCatching {
                    val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
                    packageManager.getApplicationLabel(ai).toString()
                }.getOrDefault(sbn.packageName)
                val otp = OtpExtractor.extract(title, body, sbn.packageName, appName)
                if (otp != null) {
                    OtpExtractor.recordOtp(otp)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (RoasdServiceRegistry.service.value == null) return
        runCatching {
            if (sbn == null || sbn.packageName == packageName) return
            RoasdNotificationBridge.onNotificationRemoved(sbn, serviceBridge)
        }
    }
}
