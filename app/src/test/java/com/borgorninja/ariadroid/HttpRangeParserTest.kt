package com.borgorninja.ariadroid

import com.borgorninja.ariadroid.server.ByteRange
import com.borgorninja.ariadroid.server.FileStagedSource
import com.borgorninja.ariadroid.server.HttpRangeParser
import com.borgorninja.ariadroid.server.LocalTransferServer
import com.borgorninja.ariadroid.transfer.ChunkPlanner
import com.borgorninja.ariadroid.transfer.ChunkUploader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random

class HttpRangeParserTest {
    @Test
    fun parsesStandardSuffixAndOpenEndedRanges() {
        assertEquals(ByteRange(0L, 99L), HttpRangeParser.parseByteRange("bytes=0-99", 1000L))
        assertEquals(ByteRange(900L, 999L), HttpRangeParser.parseByteRange("bytes=900-", 1000L))
        assertEquals(ByteRange(900L, 999L), HttpRangeParser.parseByteRange("bytes=-100", 1000L))
        assertEquals(ByteRange(0L, 999L), HttpRangeParser.parseByteRange("bytes=0-5000", 1000L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOutOfBoundsRange() {
        HttpRangeParser.parseByteRange("bytes=1000-1200", 1000L)
    }

    @Test
    fun localServer206AndChunkUploaderRoundTrip() = runBlocking {
        val tempDir = Files.createTempDirectory("ariadroid_test").toFile()
        val downloadDir = File(tempDir, "downloads")
        val srcFile = File(tempDir, "payload.bin")
        val raw = Random(42).nextBytes(400 * 1024 + 321)
        srcFile.writeBytes(raw)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(raw)
            .joinToString("") { "%02x".format(it) }

        val token = "fedcba9876543210fedcba9876543210"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = LocalTransferServer(
            deviceId = "droid-test",
            deviceName = "TestDroid",
            downloadDir = downloadDir,
            token = token,
            requestedPort = 0,
        )
        val source = FileStagedSource(srcFile)
        val staged = server.stageSources(listOf(source), transferId = "txdroid")
        val port = server.start(scope, bindHost = "127.0.0.1")

        try {
            val client = OkHttpClient()
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/files/${staged.transferId}/0")
                .addHeader("X-Aria-Token", token)
                .addHeader("Range", "bytes=0-1023")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes", resp.header("Accept-Ranges"))
                assertEquals("bytes 0-1023/${raw.size}", resp.header("Content-Range"))
                val slice = resp.body!!.bytes()
                assertEquals(1024, slice.size)
            }

            val uploader = ChunkUploader(parallelChunks = 4, client = client)
            val completed = uploader.uploadSource(
                source = source,
                baseUrl = "http://127.0.0.1:$port",
                token = token,
                chunks = 4,
            )
            assertEquals("completed", completed.getString("status"))
            assertEquals(expectedSha, completed.getString("sha256"))
            assertEquals(raw.size.toLong(), completed.getLong("size"))
        } finally {
            server.stop()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun chunkPlannerCapsLargeFilesAndSplitsSmallFilesEvenly() {
        val largeSize = 1_610_612_736L // 1.5 GiB
        val largePlan = ChunkPlanner.buildPlan(largeSize, parallelChunks = 8)
        assertEquals(ChunkPlanner.DEFAULT_MAX_CHUNK_BYTES, largePlan.chunkSize)
        assertEquals(192, largePlan.slices.size)

        var expectedOffset = 0L
        largePlan.slices.forEachIndexed { idx, slice ->
            assertEquals(idx, slice.index)
            assertEquals(expectedOffset, slice.offset)
            expectedOffset += slice.size
        }
        assertEquals(largeSize, expectedOffset)

        val smallSize = 1_000_000L
        val smallPlan = ChunkPlanner.buildPlan(smallSize, parallelChunks = 8)
        assertEquals(125_000L, smallPlan.chunkSize)
        assertEquals(8, smallPlan.slices.size)
        assertEquals(smallSize, smallPlan.slices.sumOf { it.size.toLong() })
    }

    @Test
    fun chunkUploaderStreamsMultiWaveCappedChunks() = runBlocking {
        val tempDir = Files.createTempDirectory("ariadroid_stream_test").toFile()
        val downloadDir = File(tempDir, "downloads")
        val srcFile = File(tempDir, "large_payload.bin")
        val raw = Random(99).nextBytes(400 * 1024 + 321)
        srcFile.writeBytes(raw)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(raw)
            .joinToString("") { "%02x".format(it) }

        val token = "0123456789abcdef0123456789abcdef"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = LocalTransferServer(
            deviceId = "droid-stream",
            deviceName = "StreamDroid",
            downloadDir = downloadDir,
            token = token,
            requestedPort = 0,
        )
        val source = FileStagedSource(srcFile)
        val port = server.start(scope, bindHost = "127.0.0.1")

        try {
            val client = OkHttpClient()
            val uploader = ChunkUploader(
                parallelChunks = 4,
                maxChunkBytes = 64 * 1024L,
                client = client,
            )
            val completed = uploader.uploadSource(
                source = source,
                baseUrl = "http://127.0.0.1:$port",
                token = token,
                chunks = 4,
            )
            assertEquals("completed", completed.getString("status"))
            assertEquals(raw.size.toLong(), completed.getLong("size"))
            assertEquals(expectedSha, completed.getString("sha256"))
        } finally {
            server.stop()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
