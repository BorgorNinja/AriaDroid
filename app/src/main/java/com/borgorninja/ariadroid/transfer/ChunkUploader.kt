package com.borgorninja.ariadroid.transfer

import com.borgorninja.ariadroid.server.StagedSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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
    fun buildPlan(fileSize: Long, parallelChunks: Int = 8): ChunkPlan {
        val n = parallelChunks.coerceIn(1, 16)
        if (fileSize <= 0L) {
            return ChunkPlan(1L, listOf(ChunkSlice(0, 0L, 0)))
        }
        val chunkSize = ceil(fileSize.toDouble() / n).toLong().coerceAtLeast(1L)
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
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val octetMedia = "application/octet-stream".toMediaType()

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
        val plan = ChunkPlanner.buildPlan(totalSize, n)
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

        plan.slices.map { slice ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val buf = ByteArrayOutputStream(slice.size)
                    if (slice.size > 0) {
                        source.streamSlice(slice.offset, slice.size.toLong(), buf)
                    }
                    val bytes = buf.toByteArray()

                    var lastErr: Exception? = null
                    for (attempt in 0 until maxRetries) {
                        try {
                            val putReq = Request.Builder()
                                .url("$base/api/v1/upload/$uploadId/chunk/${slice.index}")
                                .addHeader("X-Aria-Token", token)
                                .addHeader("X-Chunk-Offset", slice.offset.toString())
                                .put(bytes.toRequestBody(octetMedia))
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
                            if (attempt + 1 < maxRetries) {
                                delay(200L * (1 shl attempt))
                            }
                        }
                    }
                    if (lastErr != null) throw lastErr

                    val cur = sent.addAndGet(bytes.size.toLong())
                    onProgress?.invoke(cur, totalSize)
                }
            }
        }.awaitAll()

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
