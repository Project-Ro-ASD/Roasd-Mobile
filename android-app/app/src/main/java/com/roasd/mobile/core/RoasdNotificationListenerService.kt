package com.roasd.mobile.core

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.m13.OtpExtractor
import org.json.JSONObject

/**
 * System NotificationListenerService bridging Android notifications to RoasdCoreService
 * for M12 Smart Notifications and M13 Operator-Free 2FA/OTP Capture.
 */
class RoasdNotificationListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        runCatching {
            if (sbn == null) return
            if (sbn.packageName == packageName) return

            val extras = sbn.notification?.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()

            if (title.isBlank() && body.isBlank()) return

            val appName = runCatching {
                val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
                packageManager.getApplicationLabel(ai).toString()
            }.getOrDefault(sbn.packageName)

            val event = NotificationEventData(
                notifId = sbn.key,
                appName = appName,
                packageName = sbn.packageName,
                title = title,
                body = body,
                thumbnailB64 = null,
                dismissed = false
            )
            val service = RoasdServiceRegistry.service.value
            service?.sendNotificationEvent(event)

            val detectedOtp = runCatching {
                OtpExtractor.extract(
                    title = title,
                    body = body,
                    sourcePackage = sbn.packageName,
                    appName = appName
                )
            }.getOrNull()
            if (detectedOtp != null) {
                val otpJson = JSONObject().apply {
                    put("code", detectedOtp.code)
                    put("issuer", detectedOtp.issuer)
                    put("source_package", detectedOtp.sourcePackage)
                    put("ttl_seconds", detectedOtp.ttlSeconds)
                }.toString()
                service?.dispatchExternalPayload(
                    moduleIdWire = FeatureModuleIds.M13_OTP_CAPTURE,
                    payloadType = "otp_detected",
                    jsonData = otpJson
                )
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        runCatching {
            if (sbn == null || sbn.packageName == packageName) return
            val event = NotificationEventData(
                notifId = sbn.key,
                appName = sbn.packageName,
                packageName = sbn.packageName,
                title = "",
                body = "",
                dismissed = true
            )
            RoasdServiceRegistry.service.value?.sendNotificationEvent(event)
        }
    }
}
