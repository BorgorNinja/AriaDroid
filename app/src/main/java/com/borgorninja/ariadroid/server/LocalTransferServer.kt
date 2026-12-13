package com.borgorninja.ariadroid.server

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CancellationException
import android.content.ContentResolver
import android.net.Uri
import com.borgorninja.ariadroid.model.OfferFileItem
import com.borgorninja.ariadroid.model.OfferManifest
import com.borgorninja.ariadroid.model.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ByteRange(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
}

object HttpRangeParser {
    private val rangeRegex = Regex("^bytes=(\\d*)-(\\d*)$")

    fun parseByteRange(rangeHeader: String, fileSize: Long): ByteRange {
        require(fileSize > 0L) { "empty file cannot satisfy byte range" }
        val match = rangeRegex.matchEntire(rangeHeader.trim())
            ?: throw IllegalArgumentException("invalid Range header: $rangeHeader")
        val startRaw = match.groupValues[1]
        val endRaw = match.groupValues[2]
        require(startRaw.isNotEmpty() || endRaw.isNotEmpty()) { "empty range bounds" }

        if (startRaw.isEmpty()) {
            val suffixLen = endRaw.toLong()
            require(suffixLen > 0L) { "suffix length must be positive" }
            val start = (fileSize - suffixLen).coerceAtLeast(0L)
            return ByteRange(start, fileSize - 1L)
        }

        val start = startRaw.toLong()
        require(start < fileSize) { "range start exceeds file size" }
        val end = if (endRaw.isEmpty()) {
            fileSize - 1L
        } else {
            endRaw.toLong().coerceAtMost(fileSize - 1L)
        }
        require(end >= start) { "range end before start" }
        return ByteRange(start, end)
    }

    fun sanitizeFilename(raw: String): String {
        val base = raw.trim().replace('\\', '/').substringAfterLast('/')
        val cleaned = base.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trim('.', ' ')
        return cleaned.ifEmpty { "file_${UUID.randomUUID().toString().take(8)}" }
    }
}

interface StagedSource {
    val name: String
    val size: Long
    val sha256: String
    fun streamSlice(start: Long, length: Long, out: OutputStream)
}

class FileStagedSource(private val file: File) : StagedSource {
    override val name: String = file.name
    override val size: Long = file.length()
    override val sha256: String by lazy { computeSha256(file) }

    override fun streamSlice(start: Long, length: Long, out: OutputStream) {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(ProtocolConstants.STREAM_BLOCK_SIZE)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        }
    }

    companion object {
        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(ProtocolConstants.STREAM_BLOCK_SIZE)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

class ContentUriStagedSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val name: String,
    override val size: Long,
) : StagedSource {
    override val sha256: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        resolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(ProtocolConstants.STREAM_BLOCK_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun streamSlice(start: Long, length: Long, out: OutputStream) {
        val pfd = resolver.openFileDescriptor(uri, "r")
        if (pfd != null) {
            pfd.use {
                FileInputStream(it.fileDescriptor).use { fis ->
                    fis.channel.position(start)
                    val buf = ByteArray(ProtocolConstants.STREAM_BLOCK_SIZE)
                    var remaining = length
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = fis.read(buf, 0, toRead)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        remaining -= read
                    }
                }
            }
            return
        }

        resolver.openInputStream(uri)?.use { input ->
            var skipped = 0L
            while (skipped < start) {
                val n = input.skip(start - skipped)
                if (n <= 0L) {
                    if (input.read() < 0) break
                    skipped++
                } else {
                    skipped += n
                }
            }
            val buf = ByteArray(ProtocolConstants.STREAM_BLOCK_SIZE)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = input.read(buf, 0, toRead)
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        } ?: throw IllegalStateException("cannot open content uri: $uri")
    }
}

data class StagedTransfer(
    val transferId: String,
    val sources: List<StagedSource>,
)

private class StagedFileState(
    val servedBytes: AtomicLong = AtomicLong(0L),
    val activeConns: AtomicInteger = AtomicInteger(0),
    val lastNotifyMs: AtomicLong = AtomicLong(0L),
)

private data class UploadSession(
    val uploadId: String,
    val filename: String,
    val totalSize: Long,
    val chunkSize: Long,
    val totalChunks: Int,
    val expectedSha256: String,
    val tempFile: File,
    val receivedChunks: MutableSet<Int> = ConcurrentHashMap.newKeySet(),
    val chunkBytes: ConcurrentHashMap<Int, Long> = ConcurrentHashMap(),
    val receivedBytes: AtomicLong = AtomicLong(0L),
    val lastNotifyMs: AtomicLong = AtomicLong(0L),
)

class LocalTransferServer(
    private val deviceId: String,
    @Volatile var deviceName: String,
    @Volatile var downloadDir: File,
    @Volatile var token: String,
    private val requestedPort: Int = ProtocolConstants.DEFAULT_HTTP_PORT,
    @Volatile var requireOfferToken: Boolean = false,
    private val onOffer: (suspend (OfferManifest) -> Boolean)? = null,
    private val onUploadComplete: (suspend (File, String, Long) -> Unit)? = null,
    private val onServeProgress: ((transferId: String, fileIndex: Int, name: String, sentBytes: Long, totalBytes: Long, activeConns: Int, done: Boolean) -> Unit)? = null,
    private val onIncomingUploadProgress: ((uploadId: String, filename: String, receivedBytes: Long, totalBytes: Long, done: Boolean) -> Unit)? = null,
) {
    private val stagedTransfers = ConcurrentHashMap<String, StagedTransfer>()
    private val serveStates = ConcurrentHashMap<String, StagedFileState>()
    private val uploads = ConcurrentHashMap<String, UploadSession>()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    var boundPort: Int = requestedPort
        private set

    fun stageSources(sources: List<StagedSource>, transferId: String = UUID.randomUUID().toString().replace("-", "").take(16)): StagedTransfer {
        val staged = StagedTransfer(transferId, sources)
        stagedTransfers[transferId] = staged
        return staged
    }

    fun start(scope: CoroutineScope, bindHost: String = "0.0.0.0"): Int {
        if (serverSocket != null) return boundPort
        downloadDir.mkdirs()
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindHost, requestedPort), 64)
        }
        serverSocket = ss
        boundPort = ss.localPort

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    launch(Dispatchers.IO) {
                        try {
                            handleClient(client)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: IOException) {
                            // Peer closed or reset the connection mid-transfer. Expected; keep the service running.
                            Log.w("LocalTransferServer", "client connection ended: ${e.message}")
                        } catch (e: Exception) {
                            Log.e("LocalTransferServer", "client handler failed", e)
                        }
                    }
                } catch (_: Exception) {
                    if (ss.isClosed) break
                }
            }
        }
        return boundPort
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 60_000
            runCatching { sock.tcpNoDelay = true }
            runCatching { sock.sendBufferSize = 2 * 1024 * 1024 }
            runCatching { sock.receiveBufferSize = 2 * 1024 * 1024 }
            val input = BufferedInputStream(sock.getInputStream(), 256 * 1024)
            val output = sock.getOutputStream()

            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    headers[k] = v
                }
            }

            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
            val remoteIp = sock.inetAddress.hostAddress ?: ""

            if (method == "PUT" && rawPath.startsWith("/api/v1/upload/")) {
                if (!isAuthorized(headers)) {
                    sendJson(output, 401, "Unauthorized", JSONObject().put("error", "invalid or missing X-Aria-Token"))
                    return
                }
                handleUploadChunk(rawPath, headers, input, contentLength, output)
                return
            }

            val bodyBytes = if (contentLength > 0L) readExactly(input, contentLength.coerceAtMost(4 * 1024 * 1024L).toInt()) else ByteArray(0)

            when {
                method == "GET" && rawPath == "/api/v1/info" -> {
                    val json = JSONObject().apply {
                        put("device_id", deviceId)
                        put("name", deviceName)
                        put("platform", "android")
                        put("port", boundPort)
                        put("v", ProtocolConstants.PROTOCOL_VERSION)
                    }
                    sendJson(output, 200, "OK", json)
                }

                method == "POST" && rawPath == "/api/v1/offer" -> {
                    if (requireOfferToken && !isAuthorized(headers)) {
                        sendJson(output, 401, "Unauthorized", JSONObject().put("error", "invalid or missing X-Aria-Token"))
                        return
                    }
                    handleOffer(bodyBytes, remoteIp, output)
                }

                (method == "GET" || method == "HEAD") && rawPath.startsWith("/files/") -> {
                    if (!isAuthorized(headers)) {
                        sendJson(output, 401, "Unauthorized", JSONObject().put("error", "invalid or missing X-Aria-Token"))
                        return
                    }
                    handleFileRequest(method, rawPath, headers, output)
                }

                method == "POST" && rawPath == "/api/v1/upload/init" -> {
                    if (!isAuthorized(headers)) {
                        sendJson(output, 401, "Unauthorized", JSONObject().put("error", "invalid or missing X-Aria-Token"))
                        return
                    }
                    handleUploadInit(bodyBytes, output)
                }

                method == "POST" && rawPath.startsWith("/api/v1/upload/") && rawPath.endsWith("/complete") -> {
                    if (!isAuthorized(headers)) {
                        sendJson(output, 401, "Unauthorized", JSONObject().put("error", "invalid or missing X-Aria-Token"))
                        return
                    }
                    handleUploadComplete(rawPath, output)
                }

                else -> {
                    sendJson(output, 404, "Not Found", JSONObject().put("error", "not found"))
                }
            }
        }
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val provided = headers["x-aria-token"]?.trim()?.lowercase().orEmpty()
        return provided.isNotEmpty() && provided == token.lowercase()
    }

    private suspend fun handleOffer(bodyBytes: ByteArray, remoteIp: String, output: OutputStream) {
        val obj = try {
            JSONObject(String(bodyBytes, Charsets.UTF_8))
        } catch (_: Exception) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "invalid json"))
            return
        }
        val filesArr = obj.optJSONArray("files")
        if (filesArr == null) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "missing files manifest"))
            return
        }

        val items = mutableListOf<OfferFileItem>()
        for (i in 0 until filesArr.length()) {
            val f = filesArr.optJSONObject(i) ?: continue
            items.add(
                OfferFileItem(
                    index = f.optInt("index", i),
                    name = f.optString("name", "file_$i"),
                    size = f.optLong("size", 0L),
                    sha256 = f.optString("sha256", ""),
                )
            )
        }
        val manifest = OfferManifest(
            transferId = obj.optString("transfer_id", UUID.randomUUID().toString()),
            senderId = obj.optString("sender_id", ""),
            senderName = obj.optString("sender_name", remoteIp),
            senderHost = obj.optString("sender_host", remoteIp).ifBlank { remoteIp },
            senderPort = obj.optInt("sender_port", ProtocolConstants.DEFAULT_HTTP_PORT),
            downloadToken = obj.optString("download_token", ""),
            files = items,
        )

        val accepted = onOffer?.invoke(manifest) ?: true
        val status = if (accepted) 202 else 403
        val reason = if (accepted) "Accepted" else "Forbidden"
        sendJson(
            output,
            status,
            reason,
            JSONObject().put("accepted", accepted).put("transfer_id", manifest.transferId),
        )
    }

    private fun handleFileRequest(
        method: String,
        rawPath: String,
        headers: Map<String, String>,
        output: OutputStream,
    ) {
        val segments = rawPath.removePrefix("/files/").split("/")
        if (segments.size != 2) {
            sendText(output, 400, "Bad Request", "invalid path")
            return
        }
        val tid = segments[0]
        val idx = segments[1].toIntOrNull()
        val staged = stagedTransfers[tid]
        if (staged == null || idx == null || idx !in staged.sources.indices) {
            sendText(output, 404, "Not Found", "transfer file not found")
            return
        }

        val source = staged.sources[idx]
        val fileSize = source.size
        val rangeHeader = headers["range"]
        val state = serveStates.computeIfAbsent("$tid:$idx") { StagedFileState() }

        if (rangeHeader != null) {
            val range = try {
                HttpRangeParser.parseByteRange(rangeHeader, fileSize)
            } catch (_: Exception) {
                val hdr = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Range: bytes */$fileSize\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(hdr.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }

            val hdr = buildString {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Disposition: attachment; filename=\"${source.name}\"\r\n")
                append("Content-Range: bytes ${range.start}-${range.end}/$fileSize\r\n")
                append("Content-Length: ${range.length}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(hdr.toByteArray(Charsets.US_ASCII))
            if (method == "GET") {
                streamTrackedSlice(tid, idx, source, range.start, range.length, fileSize, state, output)
            }
            output.flush()
            return
        }

        val hdr = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Disposition: attachment; filename=\"${source.name}\"\r\n")
            append("Content-Length: $fileSize\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(Charsets.US_ASCII))
        if (method == "GET" && fileSize > 0L) {
            streamTrackedSlice(tid, idx, source, 0L, fileSize, fileSize, state, output)
        }
        output.flush()
    }

    private fun streamTrackedSlice(
        transferId: String,
        fileIndex: Int,
        source: StagedSource,
        start: Long,
        length: Long,
        fileSize: Long,
        state: StagedFileState,
        output: OutputStream,
    ) {
        state.activeConns.incrementAndGet()
        notifyServeProgress(transferId, fileIndex, source.name, fileSize, state, done = false, force = true)
        val trackedOut = object : OutputStream() {
            override fun write(b: Int) {
                output.write(b)
                state.servedBytes.incrementAndGet()
                notifyServeProgress(transferId, fileIndex, source.name, fileSize, state, done = false, force = false)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                output.write(b, off, len)
                if (len > 0) {
                    state.servedBytes.addAndGet(len.toLong())
                    notifyServeProgress(transferId, fileIndex, source.name, fileSize, state, done = false, force = false)
                }
            }

            override fun flush() {
                output.flush()
            }
        }
        try {
            source.streamSlice(start, length, trackedOut)
        } finally {
            val conns = state.activeConns.decrementAndGet().coerceAtLeast(0)
            val isDone = conns == 0 && state.servedBytes.get() >= fileSize
            notifyServeProgress(transferId, fileIndex, source.name, fileSize, state, done = isDone, force = true)
        }
    }

    private fun notifyServeProgress(
        transferId: String,
        fileIndex: Int,
        name: String,
        fileSize: Long,
        state: StagedFileState,
        done: Boolean,
        force: Boolean,
    ) {
        val cb = onServeProgress ?: return
        val sent = if (fileSize > 0L) state.servedBytes.get().coerceAtMost(fileSize) else state.servedBytes.get()
        val nowMs = System.currentTimeMillis()
        val prevMs = state.lastNotifyMs.get()
        if (force || sent >= fileSize || (nowMs - prevMs >= 150L && state.lastNotifyMs.compareAndSet(prevMs, nowMs))) {
            cb.invoke(transferId, fileIndex, name, sent, fileSize, state.activeConns.get(), done)
        }
    }

    private fun handleUploadInit(bodyBytes: ByteArray, output: OutputStream) {
        val obj = try {
            JSONObject(String(bodyBytes, Charsets.UTF_8))
        } catch (_: Exception) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "invalid json"))
            return
        }
        val filename = HttpRangeParser.sanitizeFilename(obj.optString("filename", "upload.bin"))
        val totalSize = obj.optLong("total_size", -1L)
        val chunkSize = obj.optLong("chunk_size", 0L)
        val totalChunks = obj.optInt("total_chunks", 0)
        val expectedSha = obj.optString("sha256", "").trim().lowercase()

        if (totalSize < 0L || chunkSize <= 0L || totalChunks <= 0) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "invalid size or chunk parameters"))
            return
        }

        val uploadId = UUID.randomUUID().toString().replace("-", "").take(24)
        val tmpDir = File(downloadDir, ".ariadroid_tmp").apply { mkdirs() }
        val tempFile = File(tmpDir, "$uploadId.part")
        RandomAccessFile(tempFile, "rw").use { raf ->
            raf.setLength(totalSize)
        }

        val session = UploadSession(
            uploadId = uploadId,
            filename = filename,
            totalSize = totalSize,
            chunkSize = chunkSize,
            totalChunks = totalChunks,
            expectedSha256 = expectedSha,
            tempFile = tempFile,
        )
        uploads[uploadId] = session
        notifyUploadProgress(session, 0L, done = false, force = true)
        sendJson(
            output,
            200,
            "OK",
            JSONObject().put("upload_id", uploadId).put("chunk_size", chunkSize),
        )
    }

    private fun notifyUploadProgress(
        session: UploadSession,
        receivedBytes: Long,
        done: Boolean,
        force: Boolean,
        filenameOverride: String? = null,
    ) {
        val cb = onIncomingUploadProgress ?: return
        val clamped = if (session.totalSize > 0L) receivedBytes.coerceAtMost(session.totalSize) else receivedBytes
        val nowMs = System.currentTimeMillis()
        val prevMs = session.lastNotifyMs.get()
        if (force || clamped >= session.totalSize || (nowMs - prevMs >= 150L && session.lastNotifyMs.compareAndSet(prevMs, nowMs))) {
            cb.invoke(session.uploadId, filenameOverride ?: session.filename, clamped, session.totalSize, done)
        }
    }

    private fun handleUploadChunk(
        rawPath: String,
        headers: Map<String, String>,
        input: InputStream,
        contentLength: Long,
        output: OutputStream,
    ) {
        // /api/v1/upload/<id>/chunk/<index>
        val segs = rawPath.removePrefix("/api/v1/upload/").split("/")
        if (segs.size != 3 || segs[1] != "chunk") {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "invalid chunk path"))
            return
        }
        val uploadId = segs[0]
        val index = segs[2].toIntOrNull()
        val session = uploads[uploadId]
        if (session == null) {
            sendJson(output, 404, "Not Found", JSONObject().put("error", "unknown upload_id"))
            return
        }
        if (index == null || index !in 0 until session.totalChunks) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "chunk index out of range"))
            return
        }

        val offset = headers["x-chunk-offset"]?.toLongOrNull() ?: (index.toLong() * session.chunkSize)
        if (contentLength < 0L || offset < 0L || offset + contentLength > session.totalSize) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "chunk bounds exceed total_size"))
            return
        }

        val buf = ByteArray(256 * 1024)
        var remaining = contentLength
        var writePos = offset
        var writtenInAttempt = 0L
        RandomAccessFile(session.tempFile, "rw").use { raf ->
            val channel = raf.channel
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) {
                    sendJson(output, 400, "Bad Request", JSONObject().put("error", "unexpected EOF in chunk body"))
                    return
                }
                val bb = ByteBuffer.wrap(buf, 0, n)
                while (bb.hasRemaining()) {
                    writePos += channel.write(bb, writePos)
                }
                remaining -= n
                writtenInAttempt += n
                val totalNow = session.receivedBytes.addAndGet(n.toLong())
                notifyUploadProgress(session, totalNow, done = false, force = false)
            }
        }
        val prevForChunk = session.chunkBytes.put(index, writtenInAttempt)
        if (prevForChunk != null) {
            session.receivedBytes.addAndGet(-prevForChunk)
        }
        session.receivedChunks.add(index)
        val totalNow = session.receivedBytes.get()
        notifyUploadProgress(
            session,
            totalNow,
            done = false,
            force = (session.receivedChunks.size == session.totalChunks),
        )

        sendJson(
            output,
            200,
            "OK",
            JSONObject()
                .put("upload_id", uploadId)
                .put("index", index)
                .put("received", session.receivedChunks.size)
                .put("total_chunks", session.totalChunks),
        )
    }

    private suspend fun handleUploadComplete(rawPath: String, output: OutputStream) {
        val segs = rawPath.removePrefix("/api/v1/upload/").split("/")
        if (segs.size != 2 || segs[1] != "complete") {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "invalid complete path"))
            return
        }
        val uploadId = segs[0]
        val session = uploads[uploadId]
        if (session == null) {
            sendJson(output, 404, "Not Found", JSONObject().put("error", "unknown upload_id"))
            return
        }

        if (session.receivedChunks.size != session.totalChunks) {
            val missing = JSONArray()
            for (i in 0 until session.totalChunks) {
                if (!session.receivedChunks.contains(i)) missing.put(i)
            }
            sendJson(output, 409, "Conflict", JSONObject().put("error", "missing chunks").put("missing", missing))
            return
        }

        val actualSize = session.tempFile.length()
        if (actualSize != session.totalSize) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "size mismatch"))
            return
        }

        val actualSha = FileStagedSource.computeSha256(session.tempFile)
        if (session.expectedSha256.isNotEmpty() && actualSha != session.expectedSha256) {
            sendJson(output, 400, "Bad Request", JSONObject().put("error", "sha256 mismatch"))
            return
        }

        downloadDir.mkdirs()
        val dest = uniqueDest(downloadDir, session.filename)
        if (!session.tempFile.renameTo(dest)) {
            session.tempFile.copyTo(dest, overwrite = true)
            session.tempFile.delete()
        }
        uploads.remove(uploadId)
        notifyUploadProgress(session, actualSize, done = true, force = true, filenameOverride = dest.name)
        onUploadComplete?.invoke(dest, actualSha, actualSize)

        sendJson(
            output,
            200,
            "OK",
            JSONObject()
                .put("status", "completed")
                .put("filename", dest.name)
                .put("path", dest.absolutePath)
                .put("size", actualSize)
                .put("sha256", actualSha),
        )
    }

    private fun uniqueDest(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val stem = candidate.nameWithoutExtension
        val ext = candidate.extension.let { if (it.isEmpty()) "" else ".$it" }
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    private fun sendJson(output: OutputStream, status: Int, reason: String, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun sendText(output: OutputStream, status: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: text/plain\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun readLineAscii(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val end = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, end, Charsets.US_ASCII)
            }
            buf.write(b)
            prev = b
        }
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == count) out else out.copyOf(offset)
    }
}
