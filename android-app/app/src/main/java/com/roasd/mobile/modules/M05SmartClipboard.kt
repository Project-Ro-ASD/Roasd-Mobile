package com.roasd.mobile.modules

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.core.content.FileProvider
import com.roasd.mobile.core.ClipboardUpdateData
import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID

data class ClipboardHistoryItem(
    val entryId: String = UUID.randomUUID().toString(),
    val mimeType: String,
    val text: String? = null,
    val imageB64: String? = null,
    val sensitiveBlocked: Boolean = false,
    val fromRemote: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Pure privacy filter blocking Android 13+ sensitive items, password manager secrets,
 * private keys, API keys, and bearer tokens from leaving the phone over LAN.
 */
object ClipboardPrivacyFilter {
    private val secretPatterns: List<Regex> = listOf(
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Regex("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b"),
        Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        Regex("\\bAIza[0-9A-Za-z\\-_]{35}\\b"),
        Regex("\\bsk-(live|test|proj)?-?[A-Za-z0-9]{20,}\\b"),
        Regex("(?i)\\b(password|parola|sifre|secret|api[_-]?key|token)\\s*[:=]\\s*\\S{6,}"),
        Regex("^Bearer\\s+[A-Za-z0-9\\-._~+/]+=*$")
    )

    private val sensitivePackages = setOf(
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.samsung.android.samsungpass"
    )

    fun isSensitive(
        text: String?,
        androidMarkedSensitive: Boolean,
        sourcePackage: String? = null
    ): Boolean {
        if (androidMarkedSensitive) return true
        if (!sourcePackage.isNullOrBlank() && sensitivePackages.any { sourcePackage.contains(it, ignoreCase = true) }) {
            return true
        }
        val candidate = text?.trim() ?: return false
        if (candidate.isEmpty()) return false
        if (secretPatterns.any { it.containsMatchIn(candidate) }) return true

        if (candidate.length in 16..64 && !candidate.any { it.isWhitespace() } && !candidate.startsWith("http")) {
            val hasUpper = candidate.any { it.isUpperCase() }
            val hasLower = candidate.any { it.isLowerCase() }
            val hasDigit = candidate.any { it.isDigit() }
            val hasSymbol = candidate.any { !it.isLetterOrDigit() }
            val classes = listOf(hasUpper, hasLower, hasDigit, hasSymbol).count { it }
            if (classes >= 4) return true
        }
        return false
    }
}

/**
 * Pure 20-item deduplicated ring buffer backing Smart Clipboard history.
 */
class ClipboardHistoryBuffer(private val maxItems: Int = 20) {
    private val items = ArrayDeque<ClipboardHistoryItem>()

    @Synchronized
    fun add(item: ClipboardHistoryItem): List<ClipboardHistoryItem> {
        items.removeAll { existing ->
            existing.mimeType == item.mimeType &&
                existing.text == item.text &&
                existing.imageB64 == item.imageB64
        }
        items.addFirst(item)
        while (items.size > maxItems) {
            items.removeLast()
        }
        return items.toList()
    }

    @Synchronized
    fun snapshot(): List<ClipboardHistoryItem> = items.toList()

    @Synchronized
    fun clear(): List<ClipboardHistoryItem> {
        items.clear()
        return emptyList()
    }
}

/**
 * Smart Rich Clipboard (Text + Image, 20-item history, automatic password hiding).
 */
class M05SmartClipboard(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: () -> String,
    private val sendEnvelope: suspend (Envelope) -> Boolean
) {
    companion object {
        const val MAX_HISTORY_ITEMS = 20
        private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024 // 2 MiB
    }

    private val clipboardManager: ClipboardManager? by lazy {
        runCatching { context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }.getOrNull()
    }

    private val historyBuffer = ClipboardHistoryBuffer(MAX_HISTORY_ITEMS)

    private val _history = MutableStateFlow<List<ClipboardHistoryItem>>(emptyList())
    val history: StateFlow<List<ClipboardHistoryItem>> = _history.asStateFlow()

    private val _privacyFilterEnabled = MutableStateFlow(true)
    val privacyFilterEnabled: StateFlow<Boolean> = _privacyFilterEnabled.asStateFlow()

    private val _blockedCount = MutableStateFlow(0)
    val blockedCount: StateFlow<Int> = _blockedCount.asStateFlow()

    @Volatile
    private var lastAppliedRemoteText: String? = null

    @Volatile
    private var lastAppliedRemoteAtMs: Long = 0L

    @Volatile
    private var lastSyncedLocalSignature: String? = null

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        runCatching { onLocalClipboardChanged() }
    }

    fun start() {
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipListener) }
    }

    fun stop() {
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
    }

    fun setPrivacyFilterEnabled(enabled: Boolean) {
        _privacyFilterEnabled.value = enabled
    }

    fun clearHistory() {
        _history.value = historyBuffer.clear()
    }

    /**
     * Triggered when MainActivity gains window focus so Android 10+ clipboard reads
     * succeed even if the user copied something while the app was backgrounded.
     */
    fun syncClipboardOnFocus() {
        runCatching { onLocalClipboardChanged(force = false) }
    }

    /**
     * Reads the current foreground system clipboard and pushes it immediately to Fedora.
     * Falls back to [fallbackText] when provided and non-blank.
     */
    fun pushCurrentClipboardNow(fallbackText: String? = null): Boolean {
        val pushedFromSystem = runCatching { onLocalClipboardChanged(force = true) }.getOrDefault(false)
        if (pushedFromSystem) return true
        val text = fallbackText?.trim().orEmpty()
        if (text.isNotEmpty()) {
            pushLocalClipManually(text)
            return true
        }
        return false
    }

    fun copyAndSyncText(text: String) {
        runCatching {
            val manager = clipboardManager ?: return
            val clip = ClipData.newPlainText("Roasd Pano", text)
            manager.setPrimaryClip(clip)
        }
    }

    fun pushLocalClipManually(text: String) {
        runCatching {
            val sensitive = _privacyFilterEnabled.value && ClipboardPrivacyFilter.isSensitive(text, false)
            if (sensitive) {
                _blockedCount.update { it + 1 }
                _history.value = historyBuffer.add(
                    ClipboardHistoryItem(
                        mimeType = "text/plain",
                        text = "•••••• (Gizli içerik korundu)",
                        sensitiveBlocked = true
                    )
                )
                return
            }
            val entry = ClipboardHistoryItem(mimeType = "text/plain", text = text)
            _history.value = historyBuffer.add(entry)
            scope.launch(Dispatchers.IO) {
                runCatching {
                    sendEnvelope(
                        Envelope.create(
                            module = ModuleId.M05SmartClipboard,
                            sourceDevice = localDeviceId(),
                            payload = Payload.of(
                                PayloadTypes.CLIPBOARD_UPDATE,
                                ClipboardUpdateData(
                                    entryId = entry.entryId,
                                    mimeType = "text/plain",
                                    text = text,
                                    sensitive = false
                                )
                            )
                        )
                    )
                }
            }
        }
    }

    suspend fun handleEnvelope(envelope: Envelope) {
        runCatching {
            if (envelope.payload.type != PayloadTypes.CLIPBOARD_UPDATE) return
            val data = runCatching { envelope.payload.decodeData<ClipboardUpdateData>() }.getOrNull() ?: return
            if (data.sensitive && _privacyFilterEnabled.value) {
                _blockedCount.update { it + 1 }
                return
            }

            val item = ClipboardHistoryItem(
                entryId = data.entryId,
                mimeType = data.mimeType,
                text = data.text,
                imageB64 = data.imageB64,
                fromRemote = true
            )
            _history.value = historyBuffer.add(item)

            val imageB64 = data.imageB64
            var appliedImage = false
            if (!imageB64.isNullOrBlank()) {
                appliedImage = runCatching {
                    val bytes = Base64.getDecoder().decode(imageB64)
                    val dir = File(context.cacheDir, "clipboard").apply { mkdirs() }
                    val pngFile = File(dir, "clip_${System.currentTimeMillis()}.png")
                    pngFile.writeBytes(bytes)
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        pngFile
                    )
                    lastAppliedRemoteAtMs = System.currentTimeMillis()
                    val clip = ClipData.newUri(context.contentResolver, "Bilgisayar Görseli", uri)
                    withContext(Dispatchers.Main.immediate) {
                        clipboardManager?.setPrimaryClip(clip)
                        Toast.makeText(context, "Bilgisayar panosundan görsel alındı", Toast.LENGTH_SHORT).show()
                    }
                    true
                }.getOrDefault(false)
            }

            val text = data.text
            if (!appliedImage && !text.isNullOrEmpty()) {
                lastAppliedRemoteText = text
                lastAppliedRemoteAtMs = System.currentTimeMillis()
                val clip = ClipData.newPlainText("Bilgisayar Panosu", text).apply {
                    if (data.sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    runCatching { clipboardManager?.setPrimaryClip(clip) }
                }
            }
        }
    }

    private fun onLocalClipboardChanged(force: Boolean = false): Boolean {
        return runCatching {
            val manager = clipboardManager ?: return false
            val clip = runCatching { manager.primaryClip }.getOrNull() ?: return false
            if (clip.itemCount == 0) return false

            val description = clip.description ?: return false
            val androidSensitive = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
                } else {
                    description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
                }
            }.getOrDefault(false)

            val item = runCatching { clip.getItemAt(0) }.getOrNull() ?: return false
            val text = runCatching { item.coerceToText(context)?.toString() }.getOrNull()
            val uri = runCatching { item.uri }.getOrNull()

            if (!force && text != null &&
                text == lastAppliedRemoteText &&
                System.currentTimeMillis() - lastAppliedRemoteAtMs < 3000L
            ) {
                return false
            }

            val signature = "${text.orEmpty()}|${uri?.toString().orEmpty()}"
            if (signature == "|") return false
            if (!force && signature == lastSyncedLocalSignature) {
                return false
            }

            if (_privacyFilterEnabled.value && ClipboardPrivacyFilter.isSensitive(text, androidSensitive)) {
                _blockedCount.update { it + 1 }
                _history.value = historyBuffer.add(
                    ClipboardHistoryItem(
                        mimeType = "text/plain",
                        text = "•••••• (Gizli içerik paylaşılmadı)",
                        sensitiveBlocked = true
                    )
                )
                return false
            }

            lastSyncedLocalSignature = signature
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val imageB64 = if (uri != null && runCatching { description.hasMimeType("image/*") }.getOrDefault(false)) {
                        encodeImageUriToPngB64(uri)
                    } else {
                        null
                    }

                    if (text.isNullOrEmpty() && imageB64 == null) return@launch
                    val mime = if (imageB64 != null) "image/png" else "text/plain"
                    val entry = ClipboardHistoryItem(
                        mimeType = mime,
                        text = text,
                        imageB64 = imageB64
                    )
                    _history.value = historyBuffer.add(entry)

                    sendEnvelope(
                        Envelope.create(
                            module = ModuleId.M05SmartClipboard,
                            sourceDevice = localDeviceId(),
                            payload = Payload.of(
                                PayloadTypes.CLIPBOARD_UPDATE,
                                ClipboardUpdateData(
                                    entryId = entry.entryId,
                                    mimeType = mime,
                                    text = text,
                                    imageB64 = imageB64,
                                    sensitive = false
                                )
                            )
                        )
                    )
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun encodeImageUriToPngB64(uri: android.net.Uri): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            val sampleSize = if (maxDim > 1600) (maxDim / 1600).coerceAtLeast(1) else 1
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }

            val bitmap = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            try {
                val baos = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 90, baos)
                val bytes = baos.toByteArray()
                if (bytes.size > MAX_IMAGE_BYTES) null
                else Base64.getEncoder().encodeToString(bytes)
            } finally {
                runCatching { bitmap.recycle() }
            }
        } catch (_: Throwable) {
            null
        }
    }
}
