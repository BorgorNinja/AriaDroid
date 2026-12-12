package com.borgorninja.ariadroid.transfer

import com.borgorninja.ariadroid.server.StagedSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

data class ChunkSlice(
    val index: Int,
    val offset: Long,
    val size: Int,
)

data class ChunkPlan(
    val chunkSize: Long,
    val slices: List<ChunkSlice>,
)

object ChunkPlanner {
    const val DEFAULT_MAX_CHUNK_BYTES = 8L * 1024L * 1024L

    fun buildPlan(
        fileSize: Long,
        parallelChunks: Int = 8,
        maxChunkBytes: Long = DEFAULT_MAX_CHUNK_BYTES,
    ): ChunkPlan {
        val n = parallelChunks.coerceIn(1, 16)
        if (fileSize <= 0L) {
            return ChunkPlan(1L, listOf(ChunkSlice(0, 0L, 0)))
        }
        val cap = maxChunkBytes.coerceIn(1L, Int.MAX_VALUE.toLong())
        val chunkSize = minOf(ceil(fileSize.toDouble() / n).toLong().coerceAtLeast(1L), cap)
        val slices = mutableListOf<ChunkSlice>()
        var offset = 0L
        var idx = 0
        while (offset < fileSize) {
            val size = minOf(chunkSize, fileSize - offset).toInt()
            slices.add(ChunkSlice(idx, offset, size))
            offset += size
            idx++
        }
        return ChunkPlan(chunkSize, slices)
    }
}

class ChunkUploader(
    private val parallelChunks: Int = 8,
    private val maxRetries: Int = 3,
    private val maxChunkBytes: Long = ChunkPlanner.DEFAULT_MAX_CHUNK_BYTES,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val octetMedia = "application/octet-stream".toMediaType()

    private fun streamingSliceBody(
        source: StagedSource,
        slice: ChunkSlice,
        onBytes: (Int) -> Unit,
    ): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType = octetMedia

            override fun contentLength(): Long = slice.size.toLong()

            override fun writeTo(sink: BufferedSink) {
                if (slice.size > 0) {
                    val rawOut = sink.outputStream()
                    val countingOut = object : OutputStream() {
                        override fun write(b: Int) {
                            rawOut.write(b)
                            onBytes(1)
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            rawOut.write(b, off, len)
                            if (len > 0) onBytes(len)
                        }

                        override fun flush() {
                            rawOut.flush()
                        }
                    }
                    source.streamSlice(slice.offset, slice.size.toLong(), countingOut)
                    sink.flush()
                }
            }
        }

    suspend fun uploadSource(
        source: StagedSource,
        baseUrl: String,
        token: String,
        chunks: Int = parallelChunks,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): JSONObject = coroutineScope {
        val n = chunks.coerceIn(1, 16)
        val totalSize = source.size
        val sha256 = source.sha256
        val plan = ChunkPlanner.buildPlan(totalSize, n, maxChunkBytes)
        val base = baseUrl.trimEnd('/')

        val initPayload = JSONObject().apply {
            put("filename", source.name)
            put("total_size", totalSize)
            put("chunk_size", plan.chunkSize)
            put("total_chunks", plan.slices.size)
            put("sha256", sha256)
        }
        val initReq = Request.Builder()
            .url("$base/api/v1/upload/init")
            .addHeader("X-Aria-Token", token)
            .post(initPayload.toString().toRequestBody(jsonMedia))
            .build()

        val uploadId = client.newCall(initReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("upload/init failed: HTTP ${resp.code}")
            val obj = JSONObject(resp.body?.string() ?: "{}")
            obj.getString("upload_id")
        }

        val sem = Semaphore(n)
        val sent = AtomicLong(0L)
        val lastNotifyMs = AtomicLong(0L)

        fun reportDelta(delta: Long, force: Boolean = false) {
            val cur = sent.addAndGet(delta).coerceIn(0L, totalSize)
            if (onProgress == null) return
            val now = System.currentTimeMillis()
            val prev = lastNotifyMs.get()
            if (force || (cur >= totalSize) || (now - prev >= 150L && lastNotifyMs.compareAndSet(prev, now))) {
                onProgress.invoke(cur, totalSize)
            }
        }

        plan.slices.map { slice ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    var lastErr: Exception? = null
                    for (attempt in 0 until maxRetries) {
                        val attemptSent = AtomicLong(0L)
                        try {
                            val putReq = Request.Builder()
                                .url("$base/api/v1/upload/$uploadId/chunk/${slice.index}")
                                .addHeader("X-Aria-Token", token)
                                .addHeader("X-Chunk-Offset", slice.offset.toString())
                                .put(
                                    streamingSliceBody(source, slice) { written ->
                                        attemptSent.addAndGet(written.toLong())
                                        reportDelta(written.toLong())
                                    }
                                )
                                .build()
                            client.newCall(putReq).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw IllegalStateException("chunk ${slice.index} failed: HTTP ${resp.code}")
                                }
                            }
                            lastErr = null
                            break
                        } catch (exc: Exception) {
                            lastErr = exc
                            val rollback = attemptSent.getAndSet(0L)
                            if (rollback > 0L) {
                                reportDelta(-rollback)
                            }
                            if (attempt + 1 < maxRetries) {
                                delay(200L * (1 shl attempt))
                            }
                        }
                    }
                    if (lastErr != null) throw lastErr
                }
            }
        }.awaitAll()
        reportDelta(0L, force = true)

        val completeReq = Request.Builder()
            .url("$base/api/v1/upload/$uploadId/complete")
            .addHeader("X-Aria-Token", token)
            .post("{}".toRequestBody(jsonMedia))
            .build()

        client.newCall(completeReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("upload/complete failed: HTTP ${resp.code}")
            }
            JSONObject(resp.body?.string() ?: "{}")
        }
    }
}
