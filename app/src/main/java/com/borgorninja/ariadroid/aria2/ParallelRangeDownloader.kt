package com.borgorninja.ariadroid.aria2

import com.borgorninja.ariadroid.model.TransferItem
import com.borgorninja.ariadroid.model.TransferKind
import com.borgorninja.ariadroid.model.TransferState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

class ParallelRangeDownloader(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val tasks = ConcurrentHashMap<String, TransferItem>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items.asStateFlow()

    fun enqueue(
        scope: CoroutineScope,
        url: String,
        destDir: File,
        filename: String? = null,
        splits: Int = 8,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val id = "fb_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val resolvedName = filename?.ifBlank { null }
            ?: url.substringAfterLast('/').substringBefore('?').ifBlank { "download_$id" }

        val initial = TransferItem(
            id = id,
            name = resolvedName,
            kind = TransferKind.FALLBACK_PULL,
            state = TransferState.WAITING,
            totalBytes = 0L,
            completedBytes = 0L,
            speedBytesPerSec = 0L,
            connections = splits.coerceIn(1, 16),
        )
        tasks[id] = initial
        publish()

        val job = scope.launch(Dispatchers.IO) {
            try {
                destDir.mkdirs()
                val outFile = uniqueTarget(destDir, resolvedName)
                downloadFile(id, url, outFile, splits.coerceIn(1, 16), headers)
                tasks[id]?.let { cur ->
                    tasks[id] = cur.copy(
                        state = TransferState.COMPLETE,
                        completedBytes = cur.totalBytes.coerceAtLeast(cur.completedBytes),
                        speedBytesPerSec = 0L,
                    )
                }
            } catch (exc: Exception) {
                val cur = tasks[id]
                if (cur != null && cur.state != TransferState.PAUSED) {
                    tasks[id] = cur.copy(
                        state = TransferState.ERROR,
                        speedBytesPerSec = 0L,
                        errorMessage = exc.message ?: "download failed",
                    )
                }
            } finally {
                publish()
            }
        }
        jobs[id] = job
        return id
    }

    fun cancel(id: String) {
        jobs.remove(id)?.cancel()
        tasks.remove(id)
        publish()
    }

    fun clearCompleted() {
        val doneIds = tasks.entries
            .filter { it.value.state == TransferState.COMPLETE || it.value.state == TransferState.ERROR }
            .map { it.key }
        doneIds.forEach { tasks.remove(it) }
        if (doneIds.isNotEmpty()) {
            publish()
        }
    }

    private suspend fun downloadFile(
        id: String,
        url: String,
        outFile: File,
        splits: Int,
        headers: Map<String, String>,
    ) {
        val headReq = Request.Builder().url(url).head().apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
        }.build()

        var totalLength = -1L
        var supportsRanges = false
        client.newCall(headReq).execute().use { resp ->
            if (resp.isSuccessful || resp.code == 206) {
                totalLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                supportsRanges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
            }
        }

        if (totalLength <= 0L || !supportsRanges || splits <= 1) {
            singleStreamDownload(id, url, outFile, headers)
            return
        }

        tasks[id] = tasks[id]!!.copy(
            state = TransferState.ACTIVE,
            totalBytes = totalLength,
            connections = splits,
        )
        publish()

        RandomAccessFile(outFile, "rw").use { raf ->
            raf.setLength(totalLength)
        }

        val sliceSize = ceil(totalLength.toDouble() / splits).toLong().coerceAtLeast(1L)
        val completed = AtomicLong(0L)
        val lastPublishMs = AtomicLong(0L)
        val startNs = System.nanoTime()

        coroutineScope {
            val ranges = mutableListOf<Pair<Long, Long>>()
            var offset = 0L
            while (offset < totalLength) {
                val end = (offset + sliceSize - 1).coerceAtMost(totalLength - 1)
                ranges.add(offset to end)
                offset = end + 1
            }

            ranges.map { (start, end) ->
                async(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(url)
                        .get()
                        .addHeader("Range", "bytes=$start-$end")
                        .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                        .build()

                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful && resp.code != 206) {
                            throw IllegalStateException("HTTP ${resp.code} on range $start-$end")
                        }
                        val body = resp.body ?: throw IllegalStateException("empty body")
                        body.byteStream().use { input ->
                            RandomAccessFile(outFile, "rw").use { raf ->
                                raf.seek(start)
                                val buf = ByteArray(512 * 1024)
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    raf.write(buf, 0, read)
                                    val done = completed.addAndGet(read.toLong())
                                    val nowMs = System.currentTimeMillis()
                                    val prevMs = lastPublishMs.get()
                                    if (nowMs - prevMs >= 200L && lastPublishMs.compareAndSet(prevMs, nowMs)) {
                                        val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.1)
                                        val speed = (done / elapsedSec).toLong()
                                        tasks[id]?.let { cur ->
                                            tasks[id] = cur.copy(
                                                completedBytes = done,
                                                speedBytesPerSec = speed,
                                            )
                                            publish()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private fun singleStreamDownload(
        id: String,
        url: String,
        outFile: File,
        headers: Map<String, String>,
    ) {
        val req = Request.Builder().url(url).get().apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
        }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("empty body")
            val total = body.contentLength().coerceAtLeast(0L)
            tasks[id] = tasks[id]!!.copy(state = TransferState.ACTIVE, totalBytes = total, connections = 1)
            publish()

            var done = 0L
            var lastPublishMs = 0L
            val startNs = System.nanoTime()
            outFile.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(512 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastPublishMs >= 200L) {
                            lastPublishMs = nowMs
                            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.1)
                            val speed = (done / elapsedSec).toLong()
                            tasks[id]?.let { cur ->
                                tasks[id] = cur.copy(completedBytes = done, speedBytesPerSec = speed)
                                publish()
                            }
                        }
                    }
                }
            }
            tasks[id]?.let { cur ->
                tasks[id] = cur.copy(totalBytes = if (total > 0L) total else done, completedBytes = done)
            }
        }
    }

    private fun uniqueTarget(dir: File, filename: String): File {
        val clean = File(filename).name.ifBlank { "download.bin" }
        var candidate = File(dir, clean)
        if (!candidate.exists()) return candidate
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension.let { if (it.isEmpty()) "" else ".$it" }
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($idx)$ext")
            idx++
        }
        return candidate
    }

    private fun publish() {
        _items.value = tasks.values.toList()
    }
}
