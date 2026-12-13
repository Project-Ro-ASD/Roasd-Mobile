package com.roasd.mobile.modules

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.roasd.mobile.R
import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import com.roasd.mobile.core.TransferChunkMetaData
import com.roasd.mobile.core.TransferCompleteData
import com.roasd.mobile.core.TransferOfferData
import com.roasd.mobile.core.TransferResumeAckData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TransferDirection { OUTBOUND, INBOUND }

enum class TransferStatus { OFFERED, TRANSFERRING, VERIFYING, COMPLETED, FAILED, CANCELLED }

data class TransferItemState(
    val transferId: String,
    val relativePath: String,
    val direction: TransferDirection,
    val totalBytes: Long,
    val transferredBytes: Long,
    val sha256Hex: String,
    val status: TransferStatus,
    val verifiedSha256: Boolean? = null,
    val error: String? = null
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 1f else (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}

/**
 * Resumable Chunked File Transfer with SHA-256 verification and byte-offset resume.
 */
class M02ResumableTransfer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: () -> String,
    private val sendEnvelope: suspend (Envelope) -> Boolean
) {
    companion object {
        const val DEFAULT_CHUNK_SIZE: Int = 64 * 1024 // 64 KiB
        const val PART_SUFFIX: String = ".roasd.part"

        fun computeStreamSha256(input: InputStream): Pair<String, Long> {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
                total += read
            }
            val hex = md.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
            return hex to total
        }

        fun computeFileSha256(file: File): Pair<String, Long> =
            file.inputStream().use { computeStreamSha256(it) }
    }

    private data class OutboundJobContext(
        val transferId: String,
        val file: File?,
        val uri: Uri?,
        val relativePath: String,
        val totalBytes: Long,
        val chunkSize: Int,
        val sha256Hex: String,
        @Volatile var cancelled: Boolean = false
    )

    private data class InboundJobContext(
        val offer: TransferOfferData,
        val partFile: File,
        val finalFile: File
    )

    private val inboundDir: File by lazy {
        File(context.filesDir, "roasd_transfers").apply { runCatching { mkdirs() } }
    }

    private val outboundContexts = ConcurrentHashMap<String, OutboundJobContext>()
    private val inboundContexts = ConcurrentHashMap<String, InboundJobContext>()

    private val _transfers = MutableStateFlow<List<TransferItemState>>(emptyList())
    val transfers: StateFlow<List<TransferItemState>> = _transfers.asStateFlow()

    fun sendUri(uri: Uri, relativeFolder: String = ""): String {
        val transferId = UUID.randomUUID().toString()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val displayName = resolveDisplayName(uri) ?: "dosya_${transferId.take(6)}"
                val relPath = if (relativeFolder.isBlank()) displayName else "$relativeFolder/$displayName"

                val computed = runCatching {
                    context.contentResolver.openInputStream(uri)?.use {
                        computeStreamSha256(it)
                    }
                }.getOrNull()

                if (computed == null) {
                    upsertState(
                        TransferItemState(
                            transferId = transferId,
                            relativePath = relPath,
                            direction = TransferDirection.OUTBOUND,
                            totalBytes = 0,
                            transferredBytes = 0,
                            sha256Hex = "",
                            status = TransferStatus.FAILED,
                            error = "Dosya açılamadı"
                        )
                    )
                    return@launch
                }

                val (sha256, totalBytes) = computed
                val jobCtx = OutboundJobContext(
                    transferId = transferId,
                    file = null,
                    uri = uri,
                    relativePath = relPath,
                    totalBytes = totalBytes,
                    chunkSize = DEFAULT_CHUNK_SIZE,
                    sha256Hex = sha256
                )
                outboundContexts[transferId] = jobCtx
                upsertState(
                    TransferItemState(
                        transferId = transferId,
                        relativePath = relPath,
                        direction = TransferDirection.OUTBOUND,
                        totalBytes = totalBytes,
                        transferredBytes = 0,
                        sha256Hex = sha256,
                        status = TransferStatus.OFFERED
                    )
                )
                sendOffer(jobCtx)
            }.onFailure {
                upsertState(
                    TransferItemState(
                        transferId = transferId,
                        relativePath = "Dosya",
                        direction = TransferDirection.OUTBOUND,
                        totalBytes = 0,
                        transferredBytes = 0,
                        sha256Hex = "",
                        status = TransferStatus.FAILED,
                        error = "Aktarım başlatılamadı"
                    )
                )
            }
        }
        return transferId
    }

    fun sendFile(file: File, relativePath: String = file.name): String {
        val transferId = UUID.randomUUID().toString()
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (!file.exists() || !file.isFile) return@launch
                val (sha256, totalBytes) = computeFileSha256(file)
                val jobCtx = OutboundJobContext(
                    transferId = transferId,
                    file = file,
                    uri = null,
                    relativePath = relativePath,
                    totalBytes = totalBytes,
                    chunkSize = DEFAULT_CHUNK_SIZE,
                    sha256Hex = sha256
                )
                outboundContexts[transferId] = jobCtx
                upsertState(
                    TransferItemState(
                        transferId = transferId,
                        relativePath = relativePath,
                        direction = TransferDirection.OUTBOUND,
                        totalBytes = totalBytes,
                        transferredBytes = 0,
                        sha256Hex = sha256,
                        status = TransferStatus.OFFERED
                    )
                )
                sendOffer(jobCtx)
            }
        }
        return transferId
    }

    fun cancelTransfer(transferId: String) {
        runCatching {
            outboundContexts[transferId]?.cancelled = true
            updateState(transferId) { it.copy(status = TransferStatus.CANCELLED) }
        }
    }

    suspend fun handleEnvelope(envelope: Envelope) {
        runCatching {
            when (envelope.payload.type) {
                PayloadTypes.TRANSFER_OFFER -> {
                    val offer = runCatching { envelope.payload.decodeData<TransferOfferData>() }.getOrNull() ?: return
                    handleInboundOffer(offer, envelope.sourceDevice)
                }
                PayloadTypes.TRANSFER_RESUME_ACK -> {
                    val ack = runCatching { envelope.payload.decodeData<TransferResumeAckData>() }.getOrNull() ?: return
                    handleResumeAck(ack)
                }
                PayloadTypes.TRANSFER_CHUNK_META -> {
                    val chunk = runCatching { envelope.payload.decodeData<TransferChunkMetaData>() }.getOrNull() ?: return
                    handleInboundChunk(chunk, envelope.sourceDevice)
                }
                PayloadTypes.TRANSFER_COMPLETE -> {
                    val complete = runCatching { envelope.payload.decodeData<TransferCompleteData>() }.getOrNull() ?: return
                    updateState(complete.transferId) {
                        it.copy(
                            status = if (complete.verifiedSha256) TransferStatus.COMPLETED else TransferStatus.FAILED,
                            verifiedSha256 = complete.verifiedSha256,
                            error = if (complete.verifiedSha256) null else "Dosya doğrulaması başarısız"
                        )
                    }
                    outboundContexts.remove(complete.transferId)
                    Unit
                }
                else -> Unit
            }
            Unit
        }
    }

    private suspend fun sendOffer(ctx: OutboundJobContext) {
        runCatching {
            val env = Envelope.create(
                module = ModuleId.M02ResumableTransfer,
                sourceDevice = localDeviceId(),
                payload = Payload.of(
                    PayloadTypes.TRANSFER_OFFER,
                    TransferOfferData(
                        transferId = ctx.transferId,
                        relativePath = ctx.relativePath,
                        totalBytes = ctx.totalBytes,
                        chunkSize = ctx.chunkSize,
                        sha256Hex = ctx.sha256Hex
                    )
                )
            )
            val sent = sendEnvelope(env)
            if (!sent) {
                updateState(ctx.transferId) {
                    it.copy(status = TransferStatus.FAILED, error = "Bilgisayar bağlı değil")
                }
            }
        }
    }

    private fun handleResumeAck(ack: TransferResumeAckData) {
        val ctx = outboundContexts[ack.transferId] ?: return
        if (!ack.accepted) {
            updateState(ack.transferId) { it.copy(status = TransferStatus.FAILED, error = "Alıcı reddetti") }
            outboundContexts.remove(ack.transferId)
            return
        }

        scope.launch(Dispatchers.IO) {
            streamFromOffset(ctx, ack.resumeOffset.coerceIn(0L, ctx.totalBytes))
        }
    }

    private suspend fun streamFromOffset(ctx: OutboundJobContext, startOffset: Long) {
        runCatching {
            updateState(ctx.transferId) {
                it.copy(status = TransferStatus.TRANSFERRING, transferredBytes = startOffset)
            }

            val input: InputStream = runCatching {
                when {
                    ctx.file != null -> ctx.file.inputStream()
                    ctx.uri != null -> context.contentResolver.openInputStream(ctx.uri)
                    else -> null
                }
            }.getOrNull() ?: run {
                updateState(ctx.transferId) { it.copy(status = TransferStatus.FAILED, error = "Dosya okunamadı") }
                return
            }

            input.use { stream ->
                var skipped = 0L
                while (skipped < startOffset) {
                    val n = stream.skip(startOffset - skipped)
                    if (n <= 0) break
                    skipped += n
                }

                var offset = startOffset
                val buffer = ByteArray(ctx.chunkSize)
                while (!ctx.cancelled && offset < ctx.totalBytes) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    val slice = if (read == buffer.size) buffer else buffer.copyOf(read)
                    val b64 = Base64.getEncoder().encodeToString(slice)

                    val sent = sendEnvelope(
                        Envelope.create(
                            module = ModuleId.M02ResumableTransfer,
                            sourceDevice = localDeviceId(),
                            payload = Payload.of(
                                PayloadTypes.TRANSFER_CHUNK_META,
                                TransferChunkMetaData(
                                    transferId = ctx.transferId,
                                    offset = offset,
                                    length = read,
                                    dataB64 = b64
                                )
                            )
                        )
                    )
                    if (!sent) {
                        updateState(ctx.transferId) {
                            it.copy(status = TransferStatus.FAILED, error = "Bağlantı kesildi")
                        }
                        return
                    }
                    offset += read
                    updateState(ctx.transferId) { it.copy(transferredBytes = offset) }
                }

                if (!ctx.cancelled) {
                    // Only the receiver emits TRANSFER_COMPLETE after verifying SHA-256.
                    updateState(ctx.transferId) { it.copy(status = TransferStatus.VERIFYING) }
                }
            }
        }.onFailure {
            updateState(ctx.transferId) {
                it.copy(status = TransferStatus.FAILED, error = "Aktarım kesintiye uğradı")
            }
        }
    }

    private suspend fun handleInboundOffer(offer: TransferOfferData, sourceDevice: String) = withContext(Dispatchers.IO) {
        runCatching {
            val safeRelative = sanitizeRelativePath(offer.relativePath)
            val finalFile = File(inboundDir, safeRelative).apply { parentFile?.mkdirs() }
            val partFile = File(finalFile.parentFile, "${finalFile.name}$PART_SUFFIX")

            val resumeOffset = if (partFile.exists() && partFile.length() <= offer.totalBytes) {
                partFile.length()
            } else {
                0L
            }

            inboundContexts[offer.transferId] = InboundJobContext(
                offer = offer,
                partFile = partFile,
                finalFile = finalFile
            )

            upsertState(
                TransferItemState(
                    transferId = offer.transferId,
                    relativePath = safeRelative,
                    direction = TransferDirection.INBOUND,
                    totalBytes = offer.totalBytes,
                    transferredBytes = resumeOffset,
                    sha256Hex = offer.sha256Hex,
                    status = TransferStatus.TRANSFERRING
                )
            )

            sendEnvelope(
                Envelope.create(
                    module = ModuleId.M02ResumableTransfer,
                    sourceDevice = localDeviceId(),
                    targetDevice = sourceDevice,
                    payload = Payload.of(
                        PayloadTypes.TRANSFER_RESUME_ACK,
                        TransferResumeAckData(
                            transferId = offer.transferId,
                            resumeOffset = resumeOffset,
                            accepted = true
                        )
                    )
                )
            )
        }
    }

    private suspend fun handleInboundChunk(chunk: TransferChunkMetaData, sourceDevice: String) = withContext(Dispatchers.IO) {
        runCatching {
            val ctx = inboundContexts[chunk.transferId] ?: return@withContext
            val raw = runCatching { Base64.getDecoder().decode(chunk.dataB64) }.getOrNull() ?: return@withContext
            RandomAccessFile(ctx.partFile, "rw").use { raf ->
                raf.seek(chunk.offset.coerceAtLeast(0L))
                raf.write(raw, 0, raw.size)
            }

            val currentLen = ctx.partFile.length()
            updateState(chunk.transferId) { it.copy(transferredBytes = currentLen) }

            if (currentLen >= ctx.offer.totalBytes) {
                updateState(chunk.transferId) { it.copy(status = TransferStatus.VERIFYING) }
                val (actualHash, _) = computeFileSha256(ctx.partFile)
                val verified = actualHash.equals(ctx.offer.sha256Hex, ignoreCase = true)
                if (verified) {
                    if (ctx.finalFile.exists()) ctx.finalFile.delete()
                    ctx.partFile.renameTo(ctx.finalFile)
                    exportToPublicDownloads(ctx.finalFile, ctx.offer.relativePath)
                    postTransferReceivedNotification(ctx.finalFile.name)
                }
                updateState(chunk.transferId) {
                    it.copy(
                        status = if (verified) TransferStatus.COMPLETED else TransferStatus.FAILED,
                        verifiedSha256 = verified,
                        error = if (verified) null else "Dosya doğrulaması başarısız"
                    )
                }
                inboundContexts.remove(chunk.transferId)
                sendEnvelope(
                    Envelope.create(
                        module = ModuleId.M02ResumableTransfer,
                        sourceDevice = localDeviceId(),
                        targetDevice = sourceDevice,
                        payload = Payload.of(
                            PayloadTypes.TRANSFER_COMPLETE,
                            TransferCompleteData(transferId = chunk.transferId, verifiedSha256 = verified)
                        )
                    )
                )
            }
        }.onFailure {
            updateState(chunk.transferId) {
                it.copy(status = TransferStatus.FAILED, error = "Dosya yazılamadı")
            }
        }
    }

    private fun exportToPublicDownloads(sourceFile: File, relativePath: String) {
        runCatching {
            if (!sourceFile.exists() || !sourceFile.isFile) return
            val displayName = sourceFile.name.ifBlank { "alinan_dosya" }
            val ext = displayName.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val subDir = relativePath.replace('\\', '/').substringBeforeLast('/', "")
                    .split("/")
                    .filter { it.isNotBlank() && it != "." && it != ".." }
                    .joinToString("/")
                val relDir = if (subDir.isNotBlank()) {
                    "${Environment.DIRECTORY_DOWNLOADS}/RoasdTransfers/$subDir"
                } else {
                    "${Environment.DIRECTORY_DOWNLOADS}/RoasdTransfers"
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                }
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
            } else {
                @Suppress("DEPRECATION")
                val targetDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "RoasdTransfers"
                ).apply { mkdirs() }
                sourceFile.copyTo(File(targetDir, displayName), overwrite = true)
            }
        }
    }

    private fun postTransferReceivedNotification(fileName: String) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channelId = "roasd_file_transfers"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "Dosya Aktarımları",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Bilgisayardan alınan dosya bildirimleri"
                }
                nm.createNotificationChannel(channel)
            }
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Dosya Alındı: $fileName")
                .setContentText("İndirilenler / RoasdTransfers klasörüne kaydedildi.")
                .setAutoCancel(true)
                .build()
            nm.notify(47892 + (fileName.hashCode() and 0x0FFF), notification)
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun sanitizeRelativePath(raw: String): String {
        val parts = raw.replace('\\', '/').split("/").filter { it.isNotBlank() && it != "." && it != ".." }
        return if (parts.isEmpty()) "alinan_dosya.bin" else parts.joinToString("/")
    }

    private fun upsertState(item: TransferItemState) {
        _transfers.update { current ->
            val idx = current.indexOfFirst { it.transferId == item.transferId }
            if (idx >= 0) current.toMutableList().also { it[idx] = item }
            else listOf(item) + current.take(49)
        }
    }

    private fun updateState(transferId: String, transform: (TransferItemState) -> TransferItemState) {
        _transfers.update { current ->
            current.map { if (it.transferId == transferId) transform(it) else it }
        }
    }
}
