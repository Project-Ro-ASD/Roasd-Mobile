package com.roasd.mobile.features.m12

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.util.Base64
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.optLongOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.m13.OtpExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

data class CapturedNotification(
    val notifId: String,
    val appName: String,
    val packageName: String,
    val title: String,
    val body: String,
    val thumbnailB64: String? = null,
    val canReply: Boolean = false,
    val dismissed: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)

private data class ReplyActionHandle(
    val actionIntent: PendingIntent,
    val remoteInput: RemoteInput,
)

/**
 * Native Android Notification + Thumbnail + Inline Reply + Bidirectional DND bridge.
 *
 * Delegated to by `:app`'s `NotificationListenerService`.
 */
object RoasdNotificationBridge {
    private const val MAX_ARCHIVE_SIZE = 100

    private val _notifications = MutableStateFlow<List<CapturedNotification>>(emptyList())
    val notifications: StateFlow<List<CapturedNotification>> = _notifications.asStateFlow()

    private val _dndEnabled = MutableStateFlow(false)
    val dndEnabled: StateFlow<Boolean> = _dndEnabled.asStateFlow()

    private val _mutedPackages = MutableStateFlow<Set<String>>(emptySet())
    val mutedPackages: StateFlow<Set<String>> = _mutedPackages.asStateFlow()

    private val _autoOtpCapture = MutableStateFlow(true)
    val autoOtpCapture: StateFlow<Boolean> = _autoOtpCapture.asStateFlow()

    private val replyHandles = ConcurrentHashMap<String, ReplyActionHandle>()

    @Volatile
    private var cancelNotificationCallback: ((String) -> Unit)? = null

    fun registerCancelHandler(handler: ((String) -> Unit)?) {
        cancelNotificationCallback = handler
    }

    fun setAutoOtpCapture(enabled: Boolean) {
        _autoOtpCapture.value = enabled
    }

    fun toggleMutedPackage(packageName: String) {
        val current = _mutedPackages.value
        _mutedPackages.value = if (packageName in current) current - packageName else current + packageName
    }

    /**
     * Called from `:app`'s `NotificationListenerService.onNotificationPosted`.
     */
    fun onNotificationPosted(
        context: Context,
        sbn: StatusBarNotification,
        bridge: FeatureBridge,
    ) {
        runCatching {
            if (sbn.isOngoing) return
            val pkg = sbn.packageName ?: return
            if (pkg in _mutedPackages.value) return

            val notification = sbn.notification ?: return
            val extras = notification.extras ?: Bundle.EMPTY
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()

            if (title.isBlank() && body.isBlank()) return

            val appName = runCatching {
                val appInfo = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(appInfo).toString()
            }.getOrDefault(pkg.substringAfterLast('.'))

            val replyHandle = extractReplyAction(notification)
            if (replyHandle != null) {
                replyHandles[sbn.key] = replyHandle
            }

            val thumbB64 = extractThumbnailBase64(context, notification, extras)

            val item = CapturedNotification(
                notifId = sbn.key,
                appName = appName,
                packageName = pkg,
                title = title,
                body = body,
                thumbnailB64 = thumbB64,
                canReply = replyHandle != null,
                dismissed = false,
                timestampMs = sbn.postTime,
            )

            _notifications.value = (listOf(item) + _notifications.value.filterNot { it.notifId == item.notifId })
                .take(MAX_ARCHIVE_SIZE)

            runCatching {
                bridge.sendJson(FeatureModuleIds.M12_SMART_NOTIFICATIONS, "notification_event") {
                    put("notif_id", item.notifId)
                    put("app_name", item.appName)
                    put("package_name", item.packageName)
                    put("title", item.title)
                    put("body", item.body)
                    put("thumbnail_b64", item.thumbnailB64 ?: JSONObject.NULL)
                    put("dismissed", false)
                }
            }

            // Automatic local 2FA/OTP detection
            if (_autoOtpCapture.value) {
                OtpExtractor.extractAndDispatch(
                    bridge = bridge,
                    title = title,
                    body = body,
                    sourcePackage = pkg,
                    appName = appName,
                )
            }
        }
    }

    /**
     * Called from `:app`'s `NotificationListenerService.onNotificationRemoved`.
     */
    fun onNotificationRemoved(sbn: StatusBarNotification, bridge: FeatureBridge) {
        runCatching {
            val key = sbn.key ?: return
            replyHandles.remove(key)
            val existing = _notifications.value.firstOrNull { it.notifId == key }
            _notifications.value = _notifications.value.map {
                if (it.notifId == key) it.copy(dismissed = true) else it
            }

            bridge.sendJson(FeatureModuleIds.M12_SMART_NOTIFICATIONS, "notification_event") {
                put("notif_id", key)
                put("app_name", existing?.appName ?: sbn.packageName.orEmpty())
                put("package_name", sbn.packageName.orEmpty())
                put("title", existing?.title.orEmpty())
                put("body", existing?.body.orEmpty())
                put("thumbnail_b64", JSONObject.NULL)
                put("dismissed", true)
            }
        }
    }

    /**
     * Executes an inline reply initiated either from desktop (`notification_reply`) or the mobile UI.
     */
    fun sendInlineReply(
        context: Context,
        notifId: String,
        replyText: String,
        bridge: FeatureBridge? = null,
    ): Boolean {
        val trimmed = replyText.trim()
        if (trimmed.isEmpty()) return false

        val handle = replyHandles[notifId]
        val deliveredLocally = if (handle != null) {
            runCatching {
                val fillIn = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(handle.remoteInput.resultKey, trimmed)
                }
                RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), fillIn, bundle)
                handle.actionIntent.send(context, 0, fillIn)
                true
            }.getOrDefault(false)
        } else {
            false
        }

        runCatching {
            bridge?.sendJson(FeatureModuleIds.M12_SMART_NOTIFICATIONS, "notification_reply") {
                put("notif_id", notifId)
                put("reply_text", trimmed)
            }
        }
        return deliveredLocally
    }

    /**
     * Reads the current Android Do Not Disturb (Interruption Filter) state safely.
     */
    fun refreshDndState(context: Context): Boolean {
        val active = runCatching {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return@runCatching false
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        }.getOrDefault(false)
        _dndEnabled.value = active
        return active
    }

    fun hasDndPolicyAccess(context: Context): Boolean = runCatching {
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return@runCatching false
        nm.isNotificationPolicyAccessGranted
    }.getOrDefault(false)

    /**
     * Sets Android DND state via `NotificationManager.setInterruptionFilter` only when
     * `isNotificationPolicyAccessGranted` is true, and syncs to desktop.
     */
    fun setDndEnabled(
        context: Context,
        enabled: Boolean,
        bridge: FeatureBridge? = null,
        untilUnixMs: Long? = null,
        notifyFedora: Boolean = true,
    ): Boolean {
        val nm = runCatching {
            context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        }.getOrNull() ?: return false

        val hasAccess = runCatching { nm.isNotificationPolicyAccessGranted }.getOrDefault(false)
        if (!hasAccess) {
            return false
        }

        val filter = if (enabled) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY
        } else {
            NotificationManager.INTERRUPTION_FILTER_ALL
        }

        val applied = try {
            nm.setInterruptionFilter(filter)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }

        if (!applied) return false

        _dndEnabled.value = enabled

        if (notifyFedora && bridge != null) {
            runCatching {
                bridge.sendJson(FeatureModuleIds.M12_SMART_NOTIFICATIONS, "dnd_state") {
                    put("enabled", enabled)
                    put("until_unix_ms", untilUnixMs ?: JSONObject.NULL)
                }
            }
        }
        return true
    }

    /**
     * Handles incoming `dnd_state` and `notification_reply` envelopes from desktop.
     */
    fun handleIncomingEnvelope(context: Context, type: String, data: JSONObject) {
        runCatching {
            when (type) {
                "dnd_state" -> {
                    val enabled = data.optBoolean("enabled", false)
                    setDndEnabled(
                        context = context,
                        enabled = enabled,
                        untilUnixMs = data.optLongOrNull("until_unix_ms"),
                        notifyFedora = false,
                    )
                }
                "notification_reply" -> {
                    val notifId = data.optString("notif_id")
                    val replyText = data.optString("reply_text")
                    if (notifId.isNotBlank() && replyText.isNotBlank()) {
                        sendInlineReply(context, notifId, replyText, bridge = null)
                    }
                    Unit
                }
                "notification_event" -> {
                    val dismissed = data.optBoolean("dismissed", false)
                    val notifId = data.optString("notif_id")
                    if (dismissed && notifId.isNotBlank()) {
                        replyHandles.remove(notifId)
                        _notifications.value = _notifications.value.map {
                            if (it.notifId == notifId) it.copy(dismissed = true) else it
                        }
                        runCatching { cancelNotificationCallback?.invoke(notifId) }
                    }
                    Unit
                }
                else -> Unit
            }
            Unit
        }
    }

    private fun extractReplyAction(notification: Notification): ReplyActionHandle? = runCatching {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            val firstInput = inputs.firstOrNull { it.allowFreeFormInput } ?: continue
            val intent = action.actionIntent ?: continue
            return ReplyActionHandle(intent, firstInput)
        }
        null
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractThumbnailBase64(
        context: Context,
        notification: Notification,
        extras: Bundle,
    ): String? = runCatching {
        val rawBitmap: Bitmap? = runCatching {
            val picture: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
            } else {
                extras.getParcelable(Notification.EXTRA_PICTURE)
            }
            picture ?: iconToBitmap(context, notification.getLargeIcon())
        }.getOrNull()

        if (rawBitmap == null || rawBitmap.isRecycled || rawBitmap.width <= 0 || rawBitmap.height <= 0) {
            return null
        }

        val maxSide = 160
        val scale = minOf(maxSide.toFloat() / rawBitmap.width, maxSide.toFloat() / rawBitmap.height, 1f)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                rawBitmap,
                (rawBitmap.width * scale).toInt().coerceAtLeast(1),
                (rawBitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            rawBitmap
        }

        val out = ByteArrayOutputStream()
        if (!scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)) return null
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    private fun iconToBitmap(context: Context, icon: Icon?): Bitmap? = runCatching {
        val drawable = icon?.loadDrawable(context) ?: return null
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return drawable.bitmap
        }
        val w = drawable.intrinsicWidth.coerceIn(1, 160)
        val h = drawable.intrinsicHeight.coerceIn(1, 160)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        bmp
    }.getOrNull()
}
