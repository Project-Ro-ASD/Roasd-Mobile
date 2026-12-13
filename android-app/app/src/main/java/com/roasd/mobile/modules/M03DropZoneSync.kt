package com.roasd.mobile.modules

import android.content.Context
import android.os.Environment
import android.os.FileObserver
import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import com.roasd.mobile.core.SyncEntry
import com.roasd.mobile.core.SyncFileChangedData
import com.roasd.mobile.core.SyncManifestData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class DropZoneState(
    val zoneName: String,
    val directoryPath: String,
    val active: Boolean,
    val fileCount: Int,
    val lastSyncMs: Long? = null,
    val lastEvent: String = "İzleniyor"
)

data class ManifestDiffResult(
    val toPush: List<SyncEntry>,
    val toPull: List<SyncEntry>,
    val unchanged: List<SyncEntry>
)

/**
 * Module M03: Bidirectional Drop Zone Folder Sync.
 * Watches Samsung S24 FE Screenshots & RoasdDrop folders with FileObserver and manifest diffing.
 */
class M03DropZoneSync(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: () -> String,
    private val sendEnvelope: suspend (Envelope) -> Boolean,
    private val onPushFileRequested: (File, String) -> Unit
) {
    companion object {
        private const val ECHO_WINDOW_MS = 10_000L

        /**
         * Pure manifest diffing function comparing local entries against remote peer entries.
         */
        fun diffManifests(local: List<SyncEntry>, remote: List<SyncEntry>): ManifestDiffResult {
            val localByPath = local.associateBy { it.relativePath }
            val remoteByPath = remote.associateBy { it.relativePath }

            val toPush = mutableListOf<SyncEntry>()
            val toPull = mutableListOf<SyncEntry>()
            val unchanged = mutableListOf<SyncEntry>()

            for ((path, lEntry) in localByPath) {
                val rEntry = remoteByPath[path]
                when {
                    rEntry == null -> toPush.add(lEntry)
                    lEntry.sha256Hex.equals(rEntry.sha256Hex, ignoreCase = true) -> unchanged.add(lEntry)
                    lEntry.modifiedUnixMs >= rEntry.modifiedUnixMs -> toPush.add(lEntry)
                    else -> toPull.add(rEntry)
                }
            }

            for ((path, rEntry) in remoteByPath) {
                if (!localByPath.containsKey(path)) {
                    toPull.add(rEntry)
                }
            }

            return ManifestDiffResult(toPush = toPush, toPull = toPull, unchanged = unchanged)
        }
    }

    private val observers = mutableListOf<FileObserver>()
    private val watchedDirs = LinkedHashMap<String, File>()
    private val recentRemoteHashes = ConcurrentHashMap<String, Long>()

    private val _zones = MutableStateFlow<List<DropZoneState>>(emptyList())
    val zones: StateFlow<List<DropZoneState>> = _zones.asStateFlow()

    fun start() {
        stop()
        val appDropZone = File(context.filesDir, "RoasdDrop").apply { mkdirs() }
        watchedDirs["RoasdDrop"] = appDropZone

        val publicScreenshots = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "Screenshots"
        )
        if (publicScreenshots.exists() && publicScreenshots.canRead()) {
            watchedDirs["Screenshots"] = publicScreenshots
        }

        val publicDrop = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "RoasdDrop"
        )
        if (publicDrop.exists() && publicDrop.canRead()) {
            watchedDirs["DownloadsDrop"] = publicDrop
        }

        watchedDirs.forEach { (zoneName, dir) ->
            attachObserver(zoneName, dir)
        }
        rescanAllZones(broadcastManifest = false)
    }

    fun stop() {
        observers.forEach { runCatching { it.stopWatching() } }
        observers.clear()
        watchedDirs.clear()
    }

    fun rescanAllZones(broadcastManifest: Boolean = true) {
        scope.launch(Dispatchers.IO) {
            val states = mutableListOf<DropZoneState>()
            watchedDirs.forEach { (zoneName, dir) ->
                val entries = buildManifest(dir)
                states.add(
                    DropZoneState(
                        zoneName = zoneName,
                        directoryPath = dir.absolutePath,
                        active = true,
                        fileCount = entries.size,
                        lastSyncMs = System.currentTimeMillis(),
                        lastEvent = "${entries.size} dosya tarandı"
                    )
                )
                if (broadcastManifest) {
                    sendEnvelope(
                        Envelope.create(
                            module = ModuleId.M03DropZoneSync,
                            sourceDevice = localDeviceId(),
                            payload = Payload.of(
                                PayloadTypes.SYNC_MANIFEST,
                                SyncManifestData(zoneName = zoneName, entries = entries)
                            )
                        )
                    )
                }
            }
            _zones.value = states
        }
    }

    suspend fun handleEnvelope(envelope: Envelope) {
        when (envelope.payload.type) {
            PayloadTypes.SYNC_MANIFEST -> {
                val remote = runCatching { envelope.payload.decodeData<SyncManifestData>() }.getOrNull() ?: return
                val dir = watchedDirs[remote.zoneName] ?: return
                val localEntries = buildManifest(dir)
                val diff = diffManifests(localEntries, remote.entries)
                diff.toPush.forEach { entry ->
                    val file = File(dir, entry.relativePath)
                    if (file.exists() && file.isFile) {
                        onPushFileRequested(file, "${remote.zoneName}/${entry.relativePath}")
                    }
                }
                updateZoneEvent(
                    remote.zoneName,
                    "Manifest diff: ${diff.toPush.size} gönder, ${diff.toPull.size} al"
                )
            }
            PayloadTypes.SYNC_FILE_CHANGED -> {
                val changed = runCatching { envelope.payload.decodeData<SyncFileChangedData>() }.getOrNull() ?: return
                recentRemoteHashes["${changed.zoneName}:${changed.relativePath}:${changed.sha256Hex}"] =
                    System.currentTimeMillis()
                if (changed.deleted) {
                    val dir = watchedDirs[changed.zoneName]
                    if (dir != null) {
                        File(dir, changed.relativePath).takeIf { it.exists() }?.delete()
                    }
                }
                updateZoneEvent(
                    changed.zoneName,
                    if (changed.deleted) "Silindi: ${changed.relativePath}" else "Uzak değişim: ${changed.relativePath}"
                )
            }
        }
    }

    private fun attachObserver(zoneName: String, dir: File) {
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.DELETE
        val observer = object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path.isNullOrBlank() || path.endsWith(M02ResumableTransfer.PART_SUFFIX)) return
                val target = File(dir, path)
                val deleted = (event and DELETE) != 0 || !target.exists()

                scope.launch(Dispatchers.IO) {
                    val (hash, size) = if (deleted) {
                        "" to 0L
                    } else {
                        runCatching { M02ResumableTransfer.computeFileSha256(target) }.getOrNull() ?: return@launch
                    }

                    val echoKey = "$zoneName:$path:$hash"
                    val lastRemote = recentRemoteHashes[echoKey]
                    if (lastRemote != null && System.currentTimeMillis() - lastRemote < ECHO_WINDOW_MS) {
                        return@launch
                    }

                    sendEnvelope(
                        Envelope.create(
                            module = ModuleId.M03DropZoneSync,
                            sourceDevice = localDeviceId(),
                            payload = Payload.of(
                                PayloadTypes.SYNC_FILE_CHANGED,
                                SyncFileChangedData(
                                    zoneName = zoneName,
                                    relativePath = path,
                                    sha256Hex = hash,
                                    sizeBytes = size,
                                    deleted = deleted
                                )
                            )
                        )
                    )

                    if (!deleted && target.isFile) {
                        onPushFileRequested(target, "$zoneName/$path")
                    }
                    updateZoneEvent(zoneName, if (deleted) "Silindi: $path" else "Senkronize edildi: $path")
                }
            }
        }
        observer.startWatching()
        observers.add(observer)
    }

    private fun buildManifest(dir: File): List<SyncEntry> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(M02ResumableTransfer.PART_SUFFIX) }.orEmpty()
        return files.mapNotNull { file ->
            runCatching {
                val (sha, size) = M02ResumableTransfer.computeFileSha256(file)
                SyncEntry(
                    relativePath = file.name,
                    sha256Hex = sha,
                    sizeBytes = size,
                    modifiedUnixMs = file.lastModified()
                )
            }.getOrNull()
        }
    }

    private fun updateZoneEvent(zoneName: String, eventText: String) {
        _zones.update { list ->
            list.map {
                if (it.zoneName == zoneName) {
                    it.copy(lastSyncMs = System.currentTimeMillis(), lastEvent = eventText)
                } else {
                    it
                }
            }
        }
    }
}
