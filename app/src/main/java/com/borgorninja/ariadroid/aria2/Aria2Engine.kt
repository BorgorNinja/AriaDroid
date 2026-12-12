package com.borgorninja.ariadroid.aria2

import android.content.Context
import com.borgorninja.ariadroid.model.ProtocolConstants
import com.borgorninja.ariadroid.model.TransferItem
import com.borgorninja.ariadroid.model.TransferKind
import com.borgorninja.ariadroid.model.TransferState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

object Aria2RpcCodec {
    fun buildPayload(
        method: String,
        params: List<Any> = emptyList(),
        rpcSecret: String = "",
        reqId: String = UUID.randomUUID().toString().replace("-", "").take(12),
    ): JSONObject {
        val arr = JSONArray()
        if (rpcSecret.isNotEmpty()) {
            arr.put("token:$rpcSecret")
        }
        for (p in params) {
            arr.put(p)
        }
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("method", method)
            put("params", arr)
        }
    }

    fun parseTask(obj: JSONObject): TransferItem {
        val gid = obj.optString("gid", "")
        val statusStr = obj.optString("status", "unknown")
        val state = when (statusStr) {
            "active" -> TransferState.ACTIVE
            "waiting" -> TransferState.WAITING
            "paused" -> TransferState.PAUSED
            "complete" -> TransferState.COMPLETE
            else -> TransferState.ERROR
        }
        val files = obj.optJSONArray("files")
        var name = ""
        if (files != null && files.length() > 0) {
            val first = files.optJSONObject(0)
            val path = first?.optString("path", "").orEmpty()
            name = if (path.isNotEmpty()) {
                File(path).name
            } else {
                val uris = first?.optJSONArray("uris")
                val uri = uris?.optJSONObject(0)?.optString("uri", "").orEmpty()
                uri.substringAfterLast('/').substringBefore('?')
            }
        }
        return TransferItem(
            id = gid,
            name = name.ifEmpty { gid },
            kind = TransferKind.ARIA2,
            state = state,
            totalBytes = obj.optString("totalLength", "0").toLongOrNull() ?: 0L,
            completedBytes = obj.optString("completedLength", "0").toLongOrNull() ?: 0L,
            speedBytesPerSec = obj.optString("downloadSpeed", "0").toLongOrNull() ?: 0L,
            connections = obj.optString("connections", "0").toIntOrNull() ?: 0,
            errorMessage = obj.optString("errorMessage", ""),
        )
    }
}

class Aria2Engine(
    private val context: Context,
    @Volatile var downloadDir: File,
    private val rpcPort: Int = ProtocolConstants.DEFAULT_RPC_PORT,
    private val rpcSecret: String = UUID.randomUUID().toString().replace("-", "").take(20),
    @Volatile var defaultSplits: Int = 8,
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val rpcUrl = "http://127.0.0.1:$rpcPort/jsonrpc"
    private val fallbackClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .build()
    private val fallback = ParallelRangeDownloader(fallbackClient)

    private var process: Process? = null
    private var drainThread: Thread? = null
    private var useNativeAria2 = false

    private val _tasks = MutableStateFlow<List<TransferItem>>(emptyList())
    val tasks: StateFlow<List<TransferItem>> = _tasks.asStateFlow()

    val isNativeAria2Active: Boolean
        get() = useNativeAria2 && process?.isAlive == true

    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        downloadDir.mkdirs()
        val nativeBin = File(context.applicationInfo.nativeLibraryDir, "libaria2c.so")
        if (!nativeBin.exists() || !nativeBin.canExecute()) {
            useNativeAria2 = false
            return@withContext false
        }

        val splits = defaultSplits.coerceIn(1, 16).toString()
        val cmd = listOf(
            nativeBin.absolutePath,
            "--enable-rpc=true",
            "--rpc-listen-all=false",
            "--rpc-listen-port=$rpcPort",
            "--rpc-secret=$rpcSecret",
            "--dir=${downloadDir.absolutePath}",
            "--continue=true",
            "--min-split-size=1M",
            "--max-connection-per-server=$splits",
            "--split=$splits",
            "--file-allocation=none",
            "--auto-file-renaming=true",
            "--disk-cache=64M",
            "--socket-recv-buffer-size=2M",
            "--stream-piece-selector=inorder",
            "--enable-http-keep-alive=true",
            "--http-accept-gzip=false",
            "--summary-interval=0",
            "--max-concurrent-downloads=5",
            "--quiet=true",
        )
        return@withContext try {
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            process = proc
            drainThread = Thread({
                runCatching {
                    proc.inputStream.use { input ->
                        val buf = ByteArray(4096)
                        while (input.read(buf) != -1) {
                            // Drain output pipe so aria2c never blocks on stdout/stderr
                        }
                    }
                }
            }, "aria2-stdout-drain").apply {
                isDaemon = true
                start()
            }
            repeat(20) {
                if (process?.isAlive != true) {
                    useNativeAria2 = false
                    return@withContext false
                }
                try {
                    callRpc("aria2.getVersion")
                    useNativeAria2 = true
                    return@withContext true
                } catch (_: Exception) {
                    delay(150)
                }
            }
            useNativeAria2 = false
            false
        } catch (_: Exception) {
            useNativeAria2 = false
            false
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        val proc = process
        if (isNativeAria2Active) {
            try {
                callRpc("aria2.shutdown")
            } catch (_: Exception) {
            }
        }
        process = null
        if (proc != null) {
            runCatching {
                proc.destroy()
                if (!proc.waitFor(500, TimeUnit.MILLISECONDS) && proc.isAlive) {
                    proc.destroyForcibly()
                }
            }
        }
        drainThread?.interrupt()
        drainThread = null
        useNativeAria2 = false
        _tasks.value = emptyList()
    }

    suspend fun clearCompleted() {
        fallback.clearCompleted()
        withContext(Dispatchers.IO) {
            if (isNativeAria2Active) {
                runCatching { callRpc("aria2.purgeDownloadResult") }
            }
        }
        refreshTasks()
    }

    suspend fun addUri(
        scope: CoroutineScope,
        url: String,
        filename: String? = null,
        splits: Int = defaultSplits,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val n = splits.coerceIn(1, 16)
        if (!isNativeAria2Active) {
            return fallback.enqueue(scope, url, downloadDir, filename, n, headers)
        }

        return withContext(Dispatchers.IO) {
            val uris = JSONArray().put(url)
            val opts = JSONObject().apply {
                put("split", n.toString())
                put("max-connection-per-server", n.toString())
                put("min-split-size", "1M")
                put("continue", "true")
                put("dir", downloadDir.absolutePath)
                if (!filename.isNullOrBlank()) {
                    put("out", File(filename).name)
                }
                if (headers.isNotEmpty()) {
                    val hdrArr = JSONArray()
                    headers.forEach { (k, v) -> hdrArr.put("$k: $v") }
                    put("header", hdrArr)
                }
            }
            callRpc("aria2.addUri", listOf(uris, opts)).optString("result", "")
        }
    }

    suspend fun pause(id: String) {
        if (id.startsWith("fb_")) return
        withContext(Dispatchers.IO) {
            if (isNativeAria2Active) callRpc("aria2.pause", listOf(id))
        }
    }

    suspend fun resume(id: String) {
        if (id.startsWith("fb_")) return
        withContext(Dispatchers.IO) {
            if (isNativeAria2Active) callRpc("aria2.unpause", listOf(id))
        }
    }

    suspend fun remove(id: String) {
        if (id.startsWith("fb_")) {
            fallback.cancel(id)
            refreshTasks()
            return
        }
        withContext(Dispatchers.IO) {
            if (isNativeAria2Active) {
                try {
                    callRpc("aria2.forceRemove", listOf(id))
                } catch (_: Exception) {
                    runCatching { callRpc("aria2.removeDownloadResult", listOf(id)) }
                }
            }
        }
        refreshTasks()
    }

    suspend fun refreshTasks() {
        val combined = mutableListOf<TransferItem>()
        if (isNativeAria2Active) {
            withContext(Dispatchers.IO) {
                runCatching {
                    listOf(
                        callRpc("aria2.tellActive"),
                        callRpc("aria2.tellWaiting", listOf(0, 100)),
                        callRpc("aria2.tellStopped", listOf(0, 100)),
                    ).forEach { resp ->
                        val arr = resp.optJSONArray("result") ?: return@forEach
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { combined.add(Aria2RpcCodec.parseTask(it)) }
                        }
                    }
                }
            }
        }
        combined.addAll(fallback.items.value)
        _tasks.value = combined
    }

    private fun callRpc(method: String, params: List<Any> = emptyList()): JSONObject {
        val payload = Aria2RpcCodec.buildPayload(method, params, rpcSecret)
        val req = Request.Builder()
            .url(rpcUrl)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string() ?: throw IllegalStateException("empty rpc response")
            val json = JSONObject(bodyStr)
            if (json.has("error") && !json.isNull("error")) {
                val err = json.getJSONObject("error")
                throw IllegalStateException("aria2 RPC ${err.optInt("code")}: ${err.optString("message")}")
            }
            return json
        }
    }
}
