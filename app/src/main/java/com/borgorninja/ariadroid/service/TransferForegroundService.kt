package com.borgorninja.ariadroid.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.borgorninja.ariadroid.MainActivity
import com.borgorninja.ariadroid.aria2.Aria2Engine
import com.borgorninja.ariadroid.discovery.LanDiscoveryManager
import com.borgorninja.ariadroid.model.AppSettings
import com.borgorninja.ariadroid.model.DiscoveredPeer
import com.borgorninja.ariadroid.model.OfferManifest
import com.borgorninja.ariadroid.model.ProtocolConstants
import com.borgorninja.ariadroid.model.TransferItem
import com.borgorninja.ariadroid.model.TransferKind
import com.borgorninja.ariadroid.model.TransferState
import com.borgorninja.ariadroid.pairing.QrPairingManager
import com.borgorninja.ariadroid.server.ContentUriStagedSource
import com.borgorninja.ariadroid.server.LocalTransferServer
import com.borgorninja.ariadroid.server.StagedSource
import com.borgorninja.ariadroid.transfer.ChunkUploader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class AriaDroidCoordinator(private val context: Context) {
    private val prefs = context.getSharedPreferences("ariadroid_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    var settings: AppSettings = loadSettings()
        private set

    val aria2Engine = Aria2Engine(
        context = context,
        downloadDir = settings.downloadDir,
        rpcPort = ProtocolConstants.DEFAULT_RPC_PORT,
        defaultSplits = settings.normalizedChunks(),
    )
    val discoveryManager = LanDiscoveryManager(
        context = context,
        deviceId = settings.deviceId,
        deviceName = settings.deviceName,
        httpPort = settings.httpPort,
        discoveryPort = settings.discoveryPort,
    )
    val localServer = LocalTransferServer(
        deviceId = settings.deviceId,
        deviceName = settings.deviceName,
        downloadDir = settings.downloadDir,
        token = settings.pairingToken,
        requestedPort = settings.httpPort,
        requireOfferToken = !settings.allowLanOffers,
        onOffer = ::handleIncomingOffer,
        onUploadComplete = { file, _, size ->
            _statusText.value = "Received upload: ${file.name} ($size bytes)"
        },
    )
    private val chunkUploader = ChunkUploader(parallelChunks = settings.normalizedChunks())

    private val pushUploads = ConcurrentHashMap<String, TransferItem>()
    private val _pushFlow = MutableStateFlow<List<TransferItem>>(emptyList())
    private val _transfers = MutableStateFlow<List<TransferItem>>(emptyList())
    val transfers: StateFlow<List<TransferItem>> = _transfers.asStateFlow()

    val peers: StateFlow<List<DiscoveredPeer>> = discoveryManager.peers

    private val _statusText = MutableStateFlow("Starting...")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private var started = false
    private var pollJob: Job? = null

    fun startAll() {
        if (started) return
        started = true
        scope.launch {
            val port = localServer.start(scope)
            discoveryManager.httpPort = port
            discoveryManager.start(scope)
            val nativeOk = aria2Engine.start()
            val engineLabel = if (nativeOk) "aria2c native" else "Kotlin multi-range fallback"
            _statusText.value = "HTTP :$port | UDP :${settings.discoveryPort} | $engineLabel"
        }
        scope.launch {
            combine(aria2Engine.tasks, _pushFlow) { aria, push -> aria + push }
                .collect { _transfers.value = it }
        }
        pollJob = scope.launch {
            while (isActive) {
                aria2Engine.refreshTasks()
                delay(500)
            }
        }
    }

    fun stopAll() {
        started = false
        pollJob?.cancel()
        pollJob = null
        discoveryManager.stop()
        localServer.stop()
        scope.launch { aria2Engine.stop() }
        scope.cancel()
    }

    fun updateSettings(newSettings: AppSettings) {
        settings = newSettings
        prefs.edit()
            .putString("device_id", newSettings.deviceId)
            .putString("device_name", newSettings.deviceName)
            .putString("download_dir", newSettings.downloadDir.absolutePath)
            .putInt("http_port", newSettings.httpPort)
            .putInt("chunk_count", newSettings.normalizedChunks())
            .putString("pairing_token", newSettings.pairingToken)
            .putBoolean("allow_lan_offers", newSettings.allowLanOffers)
            .apply()

        aria2Engine.downloadDir = newSettings.downloadDir
        aria2Engine.defaultSplits = newSettings.normalizedChunks()
        localServer.deviceName = newSettings.deviceName
        localServer.downloadDir = newSettings.downloadDir
        localServer.requireOfferToken = !newSettings.allowLanOffers
        discoveryManager.deviceName = newSettings.deviceName
    }

    fun buildMyPairingUri(): String {
        val ip = LanDiscoveryManager.getLocalLanIp()
        return QrPairingManager.buildPairingUri(
            host = ip,
            port = localServer.boundPort,
            token = settings.pairingToken,
            name = settings.deviceName,
        )
    }

    fun pairWithUri(rawUri: String): Result<DiscoveredPeer> = runCatching {
        val info = QrPairingManager.parsePairingUri(rawUri)
        discoveryManager.registerPairedPeer(info.host, info.port, info.token, info.name)
        val peer = DiscoveredPeer(
            deviceId = "paired:${info.host}:${info.port}",
            name = info.name,
            platform = "paired",
            host = info.host,
            port = info.port,
            v = info.v,
            lastSeenMs = System.currentTimeMillis(),
            token = info.token,
            paired = true,
        )
        _statusText.value = "Paired with ${info.name} (${info.host}:${info.port})"
        peer
    }

    fun downloadUrl(url: String, splits: Int = settings.normalizedChunks()) {
        scope.launch {
            runCatching {
                aria2Engine.addUri(scope, url.trim(), splits = splits)
                _statusText.value = "Queued URL download ($splits chunks)"
            }.onFailure { exc ->
                _statusText.value = "URL failed: ${exc.message}"
            }
        }
    }

    fun pauseTransfer(id: String) {
        scope.launch { runCatching { aria2Engine.pause(id) } }
    }

    fun resumeTransfer(id: String) {
        scope.launch { runCatching { aria2Engine.resume(id) } }
    }

    fun removeTransfer(id: String) {
        scope.launch { runCatching { aria2Engine.remove(id) } }
    }

    fun sendOfferToPeer(peer: DiscoveredPeer, sources: List<StagedSource>) {
        scope.launch {
            runCatching {
                val staged = localServer.stageSources(sources)
                val lanIp = LanDiscoveryManager.getLocalLanIp()
                val filesArr = JSONArray()
                staged.sources.forEachIndexed { idx, src ->
                    filesArr.put(
                        JSONObject()
                            .put("index", idx)
                            .put("name", src.name)
                            .put("size", src.size)
                            .put("sha256", src.sha256)
                    )
                }
                val manifest = JSONObject()
                    .put("transfer_id", staged.transferId)
                    .put("sender_id", settings.deviceId)
                    .put("sender_name", settings.deviceName)
                    .put("sender_host", lanIp)
                    .put("sender_port", localServer.boundPort)
                    .put("download_token", settings.pairingToken)
                    .put("files", filesArr)

                val reqBuilder = Request.Builder()
                    .url("http://${peer.host}:${peer.port}/api/v1/offer")
                    .post(manifest.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (peer.token.isNotEmpty()) {
                    reqBuilder.addHeader("X-Aria-Token", peer.token)
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Peer returned HTTP ${resp.code}")
                    }
                }
                _statusText.value = "Sent offer for ${sources.size} file(s) to ${peer.name}"
            }.onFailure { exc ->
                _statusText.value = "Offer failed: ${exc.message}"
            }
        }
    }

    fun pushUploadToPeer(peer: DiscoveredPeer, sources: List<StagedSource>) {
        if (peer.token.isEmpty()) {
            _statusText.value = "Push upload needs a paired token (scan QR first)"
            return
        }
        scope.launch {
            val baseUrl = "http://${peer.host}:${peer.port}"
            val chunks = settings.normalizedChunks()
            for (src in sources) {
                val taskId = "up_${UUID.randomUUID().toString().replace("-", "").take(8)}"
                pushUploads[taskId] = TransferItem(
                    id = taskId,
                    name = src.name,
                    kind = TransferKind.PUSH_UPLOAD,
                    state = TransferState.ACTIVE,
                    totalBytes = src.size,
                    completedBytes = 0L,
                    speedBytesPerSec = 0L,
                    connections = chunks,
                )
                _pushFlow.value = pushUploads.values.toList()
                runCatching {
                    chunkUploader.uploadSource(src, baseUrl, peer.token, chunks) { sent, total ->
                        pushUploads[taskId] = pushUploads[taskId]!!.copy(
                            completedBytes = sent,
                            totalBytes = total,
                        )
                        _pushFlow.value = pushUploads.values.toList()
                    }
                    pushUploads[taskId] = pushUploads[taskId]!!.copy(
                        state = TransferState.COMPLETE,
                        completedBytes = src.size,
                    )
                    _statusText.value = "Uploaded ${src.name} to ${peer.name}"
                }.onFailure { exc ->
                    pushUploads[taskId] = pushUploads[taskId]!!.copy(
                        state = TransferState.ERROR,
                        errorMessage = exc.message ?: "upload error",
                    )
                    _statusText.value = "Push upload failed: ${exc.message}"
                }
                _pushFlow.value = pushUploads.values.toList()
            }
        }
    }

    fun resolveContentUri(uri: android.net.Uri): StagedSource? {
        val resolver = context.contentResolver
        var displayName = uri.lastPathSegment ?: "file.bin"
        var size = 0L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (nameIdx >= 0) displayName = cursor.getString(nameIdx) ?: displayName
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        return ContentUriStagedSource(resolver, uri, displayName, size)
    }

    private suspend fun handleIncomingOffer(manifest: OfferManifest): Boolean {
        if (manifest.files.isEmpty()) return false
        val headers = if (manifest.downloadToken.isNotEmpty()) {
            mapOf("X-Aria-Token" to manifest.downloadToken)
        } else {
            emptyMap()
        }
        for (file in manifest.files) {
            val url = "http://${manifest.senderHost}:${manifest.senderPort}/files/${manifest.transferId}/${file.index}"
            aria2Engine.addUri(
                scope = scope,
                url = url,
                filename = file.name,
                splits = settings.normalizedChunks(),
                headers = headers,
            )
        }
        _statusText.value = "Receiving ${manifest.files.size} file(s) from ${manifest.senderName}"
        return true
    }

    private fun loadSettings(): AppSettings {
        val defaultDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "AriaDroid",
        )
        val deviceId = prefs.getString("device_id", null)
            ?: UUID.randomUUID().toString().replace("-", "").take(16).also {
                prefs.edit().putString("device_id", it).apply()
            }
        val token = prefs.getString("pairing_token", null)
            ?: randomHex32().also {
                prefs.edit().putString("pairing_token", it).apply()
            }
        val deviceName = prefs.getString("device_name", null) ?: "${Build.MODEL} (AriaDroid)"
        val dirPath = prefs.getString("download_dir", null)
        return AppSettings(
            deviceId = deviceId,
            deviceName = deviceName,
            downloadDir = if (dirPath != null) File(dirPath) else defaultDir,
            httpPort = prefs.getInt("http_port", ProtocolConstants.DEFAULT_HTTP_PORT),
            discoveryPort = ProtocolConstants.DEFAULT_DISCOVERY_PORT,
            chunkCount = prefs.getInt("chunk_count", 8).coerceIn(1, 16),
            pairingToken = token,
            allowLanOffers = prefs.getBoolean("allow_lan_offers", true),
        )
    }

    private fun randomHex32(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

class TransferForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AriaDroid Transfer Service")
            .setContentText("LAN server & multi-chunk engine active")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return START_STICKY
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val existing = mgr.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "AriaDroid Transfers",
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "ariadroid_transfers"
        private const val NOTIFICATION_ID = 53318

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java)
            context.startForegroundService(intent)
        }
    }
}
