package com.roasd.mobile.modules

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.FilesystemMountInfoData
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import com.roasd.mobile.core.RoasdPorts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class WebDavServerState(
    val running: Boolean = false,
    val port: Int = RoasdPorts.WEBDAV_FS_HTTP,
    val url: String = "",
    val authToken: String = "",
    val rootLabel: String = "Paylaşılan Klasör",
    val readOnly: Boolean = false,
    val requestCount: Long = 0L,
    val lastError: String? = null
)

/**
 * Embedded Local HTTP/WebDAV Server over Android SAF DocumentFile.
 */
class M04SafWebDavServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: () -> String,
    private val sendEnvelope: suspend (Envelope) -> Boolean,
    private val port: Int = RoasdPorts.WEBDAV_FS_HTTP
) {
    companion object {
        private const val MAX_PUT_BODY_BYTES = 64 * 1024 * 1024 // 64 MiB safety cap
    }

    private val _state = MutableStateFlow(WebDavServerState(port = port))
    val state: StateFlow<WebDavServerState> = _state.asStateFlow()

    @Volatile
    private var rootTreeUri: Uri? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    private var serverJob: Job? = null

    private val fallbackRoot: File by lazy {
        File(context.filesDir, "RoasdDrop").apply { runCatching { mkdirs() } }
    }

    fun setSafTreeUri(uri: Uri, label: String? = null) {
        runCatching {
            rootTreeUri = uri
            val resolvedLabel = label
                ?: runCatching { DocumentFile.fromTreeUri(context, uri)?.name }.getOrNull()
                ?: "Seçili Klasör"
            _state.update { it.copy(rootLabel = resolvedLabel) }
            if (_state.value.running) {
                scope.launch { runCatching { announceMountInfo() } }
            }
        }
    }

    fun start(readOnly: Boolean = false) {
        if (_state.value.running) return
        val token = generateSessionToken()
        val ip = detectLocalIpv4() ?: "127.0.0.1"
        val url = "http://$ip:$port/"

        serverJob = scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                _state.update {
                    it.copy(
                        running = true,
                        url = url,
                        authToken = token,
                        readOnly = readOnly,
                        lastError = null
                    )
                }
                runCatching { announceMountInfo() }

                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) {
                        runCatching {
                            client.use { handleClient(it, token, readOnly) }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // normal shutdown
            } catch (_: Exception) {
                _state.update { it.copy(running = false, lastError = "Dosya erişimi başlatılamadı") }
            } finally {
                runCatching { serverSocket?.close() }
                serverSocket = null
                _state.update { it.copy(running = false) }
            }
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        runCatching { serverJob?.cancel() }
        serverJob = null
        _state.update { it.copy(running = false) }
    }

    suspend fun announceMountInfo() {
        runCatching {
            val current = _state.value
            if (!current.running) return
            sendEnvelope(
                Envelope.create(
                    module = ModuleId.M04LiveFilesystem,
                    sourceDevice = localDeviceId(),
                    payload = Payload.of(
                        PayloadTypes.FILESYSTEM_MOUNT_INFO,
                        FilesystemMountInfoData(
                            webdavUrl = current.url,
                            authToken = current.authToken,
                            rootLabel = current.rootLabel,
                            readOnly = current.readOnly
                        )
                    )
                )
            )
        }
    }

    private fun handleClient(socket: Socket, expectedToken: String, readOnly: Boolean) {
        runCatching {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeSimpleResponse(output, 400, "Bad Request", "Invalid HTTP request")
                return
            }
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore("?")
            val decodedPath = runCatching { URLDecoder.decode(rawPath, "UTF-8") }
                .getOrDefault(rawPath)
                .trim('/')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            _state.update { it.copy(requestCount = it.requestCount + 1) }

            if (method == "OPTIONS") {
                val resp = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("DAV: 1, 2\r\n")
                    append("Allow: OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, DELETE\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }

            val authHeader = headers["authorization"].orEmpty()
            if (!isAuthorized(authHeader, expectedToken)) {
                val resp = buildString {
                    append("HTTP/1.1 401 Unauthorized\r\n")
                    append("WWW-Authenticate: Basic realm=\"Roasd\", charset=\"UTF-8\"\r\n")
                    append("WWW-Authenticate: Bearer realm=\"Roasd\"\r\n")
                    append("Content-Length: 12\r\n")
                    append("Connection: close\r\n\r\n")
                    append("Unauthorized")
                }
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }

            val rootDoc = resolveRootDocument()
            val depth = headers["depth"] ?: "1"
            val contentLength = (headers["content-length"]?.toIntOrNull() ?: 0).coerceAtLeast(0)

            when (method) {
                "PROPFIND" -> {
                    if (contentLength > 0) skipExact(input, contentLength)
                    handlePropfind(rootDoc, decodedPath, depth, output)
                }
                "GET", "HEAD" -> {
                    handleGet(rootDoc, decodedPath, headOnly = (method == "HEAD"), output = output)
                }
                "PUT" -> {
                    if (readOnly) {
                        writeSimpleResponse(output, 403, "Forbidden", "Read-only mount")
                        return
                    }
                    if (contentLength > MAX_PUT_BODY_BYTES) {
                        writeSimpleResponse(output, 413, "Payload Too Large", "Body exceeds limit")
                        return
                    }
                    val body = readExact(input, contentLength)
                    handlePut(rootDoc, decodedPath, body, output)
                }
                "MKCOL" -> {
                    if (readOnly) {
                        writeSimpleResponse(output, 403, "Forbidden", "Read-only mount")
                        return
                    }
                    handleMkcol(rootDoc, decodedPath, output)
                }
                "DELETE" -> {
                    if (readOnly) {
                        writeSimpleResponse(output, 403, "Forbidden", "Read-only mount")
                        return
                    }
                    handleDelete(rootDoc, decodedPath, output)
                }
                else -> writeSimpleResponse(output, 405, "Method Not Allowed", "Unsupported method")
            }
        }
    }

    private fun resolveRootDocument(): DocumentFile {
        val uri = rootTreeUri
        if (uri != null) {
            val doc = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull()
            if (doc != null && runCatching { doc.exists() }.getOrDefault(false)) return doc
        }
        return DocumentFile.fromFile(fallbackRoot)
    }

    private fun findDocument(root: DocumentFile, relativePath: String): DocumentFile? {
        return runCatching {
            if (relativePath.isBlank()) return root
            var cursor: DocumentFile = root
            for (segment in relativePath.split("/").filter { it.isNotBlank() && it != "." && it != ".." }) {
                cursor = cursor.findFile(segment) ?: return null
            }
            cursor
        }.getOrNull()
    }

    private fun handlePropfind(root: DocumentFile, relativePath: String, depth: String, output: OutputStream) {
        val target = findDocument(root, relativePath)
        if (target == null) {
            writeSimpleResponse(output, 404, "Not Found", "Resource not found")
            return
        }

        val entries = mutableListOf<Pair<String, DocumentFile>>()
        val baseHref = if (relativePath.isBlank()) "/" else "/$relativePath${if (target.isDirectory) "/" else ""}"
        entries.add(baseHref to target)

        if (target.isDirectory && depth != "0") {
            runCatching { target.listFiles() }.getOrDefault(emptyArray()).forEach { child ->
                val name = child.name ?: return@forEach
                val childHref = if (baseHref.endsWith("/")) "$baseHref$name" else "$baseHref/$name"
                entries.add((if (child.isDirectory) "$childHref/" else childHref) to child)
            }
        }

        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<D:multistatus xmlns:D=\"DAV:\">\n")
            for ((href, doc) in entries) {
                val lastMod = DateTimeFormatter.RFC_1123_DATE_TIME
                    .format(Instant.ofEpochMilli(doc.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis()).atOffset(ZoneOffset.UTC))
                append("  <D:response>\n")
                append("    <D:href>${escapeXml(encodeHrefPath(href))}</D:href>\n")
                append("    <D:propstat>\n")
                append("      <D:prop>\n")
                append("        <D:displayname>${escapeXml(doc.name ?: "root")}</D:displayname>\n")
                append("        <D:getlastmodified>$lastMod</D:getlastmodified>\n")
                if (doc.isDirectory) {
                    append("        <D:resourcetype><D:collection/></D:resourcetype>\n")
                } else {
                    append("        <D:resourcetype/>\n")
                    append("        <D:getcontentlength>${doc.length()}</D:getcontentlength>\n")
                    append("        <D:getcontenttype>${escapeXml(doc.type ?: "application/octet-stream")}</D:getcontenttype>\n")
                }
                append("      </D:prop>\n")
                append("      <D:status>HTTP/1.1 200 OK</D:status>\n")
                append("    </D:propstat>\n")
                append("  </D:response>\n")
            }
            append("</D:multistatus>")
        }

        val bytes = xml.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 207 Multi-Status\r\n")
            append("Content-Type: application/xml; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun handleGet(root: DocumentFile, relativePath: String, headOnly: Boolean, output: OutputStream) {
        val target = findDocument(root, relativePath)
        if (target == null || target.isDirectory) {
            writeSimpleResponse(output, 404, "Not Found", "File not found")
            return
        }
        val mime = target.type ?: "application/octet-stream"
        val length = target.length()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: $length\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly) {
            runCatching {
                context.contentResolver.openInputStream(target.uri)?.use { stream ->
                    stream.copyTo(output)
                }
            }
        }
        output.flush()
    }

    private fun handlePut(root: DocumentFile, relativePath: String, body: ByteArray, output: OutputStream) {
        val segments = relativePath.split("/").filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) {
            writeSimpleResponse(output, 400, "Bad Request", "Missing file name")
            return
        }
        var parent = root
        for (i in 0 until segments.size - 1) {
            parent = parent.findFile(segments[i]) ?: parent.createDirectory(segments[i]) ?: run {
                writeSimpleResponse(output, 500, "Internal Server Error", "Cannot create directory")
                return
            }
        }
        val name = segments.last()
        val existing = parent.findFile(name)
        val target = existing ?: parent.createFile("application/octet-stream", name)
        if (target == null) {
            writeSimpleResponse(output, 500, "Internal Server Error", "Cannot create file")
            return
        }
        val ok = runCatching {
            context.contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                out.write(body)
            } != null
        }.getOrDefault(false)
        if (ok) {
            writeSimpleResponse(output, if (existing != null) 204 else 201, if (existing != null) "No Content" else "Created", "")
        } else {
            writeSimpleResponse(output, 500, "Internal Server Error", "Write failed")
        }
    }

    private fun handleMkcol(root: DocumentFile, relativePath: String, output: OutputStream) {
        val segments = relativePath.split("/").filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) {
            writeSimpleResponse(output, 400, "Bad Request", "Missing folder name")
            return
        }
        var cursor = root
        for (seg in segments) {
            cursor = cursor.findFile(seg) ?: cursor.createDirectory(seg) ?: run {
                writeSimpleResponse(output, 500, "Internal Server Error", "Cannot create directory")
                return
            }
        }
        writeSimpleResponse(output, 201, "Created", "")
    }

    private fun handleDelete(root: DocumentFile, relativePath: String, output: OutputStream) {
        val target = findDocument(root, relativePath)
        if (target == null) {
            writeSimpleResponse(output, 404, "Not Found", "Not found")
            return
        }
        val deleted = runCatching { target.delete() }.getOrDefault(false)
        if (deleted) writeSimpleResponse(output, 204, "No Content", "")
        else writeSimpleResponse(output, 500, "Internal Server Error", "Delete failed")
    }

    private fun writeSimpleResponse(output: OutputStream, statusCode: Int, reason: String, body: String) {
        runCatching {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val resp = buildString {
                append("HTTP/1.1 $statusCode $reason\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(resp.toByteArray(Charsets.US_ASCII))
            if (bytes.isNotEmpty()) output.write(bytes)
            output.flush()
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            out.write(b)
            prev = b
        }
    }

    private fun readExact(input: BufferedInputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(out, offset, length - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == length) out else out.copyOf(offset)
    }

    private fun skipExact(input: BufferedInputStream, length: Int) {
        var remaining = length.toLong()
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped <= 0) break
            remaining -= skipped
        }
    }

    private fun generateSessionToken(): String {
        val bytes = ByteArray(18)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun detectLocalIpv4(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun isAuthorized(authHeader: String, expectedToken: String): Boolean {
        if (authHeader == "Bearer $expectedToken") return true
        if (authHeader.startsWith("Basic ", ignoreCase = true)) {
            val encoded = authHeader.substring(6).trim()
            val decoded = runCatching {
                String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
            }.getOrNull() ?: return false
            val colonIdx = decoded.indexOf(':')
            if (colonIdx >= 0) {
                val password = decoded.substring(colonIdx + 1)
                if (password == expectedToken) return true
            }
        }
        return false
    }

    private fun encodeHrefPath(rawHref: String): String {
        if (rawHref.isEmpty() || rawHref == "/") return "/"
        val trailingSlash = rawHref.endsWith("/")
        val encodedSegments = rawHref
            .split("/")
            .filter { it.isNotEmpty() }
            .map { seg ->
                runCatching {
                    URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
                }.getOrDefault(seg)
            }
        return buildString {
            append("/")
            append(encodedSegments.joinToString("/"))
            if (trailingSlash && encodedSegments.isNotEmpty()) append("/")
        }
    }

    private fun escapeXml(input: String): String = input
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
