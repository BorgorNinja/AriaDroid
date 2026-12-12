package com.borgorninja.ariadroid.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.borgorninja.ariadroid.AriaDroidApp
import com.borgorninja.ariadroid.BuildConfig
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
import com.borgorninja.ariadroid.update.AppUpdater
import com.borgorninja.ariadroid.update.UpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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

private class SpeedTracker {
    private data class Sample(
        val startNs: Long,
        val lastNs: Long,
        val lastBytes: Long,
        val bps: Long,
    )

    private val samples = ConcurrentHashMap<String, Sample>()

    fun update(id: String, doneBytes: Long): Long {
        val now = System.nanoTime()
        val prev = samples[id]
        if (prev == null) {
            samples[id] = Sample(now, now, doneBytes, 0L)
            return 0L
        }
        val dtSec = (now - prev.lastNs) / 1_000_000_000.0
        if (dtSec >= 0.25) {
            val delta = (doneBytes - prev.lastBytes).coerceAtLeast(0L)
            val instant = (delta / dtSec).toLong()
            val bps = if (prev.bps == 0L) instant else ((0.6 * instant) + (0.4 * prev.bps)).toLong()
            samples[id] = Sample(prev.startNs, now, doneBytes, bps)
            return bps
        }
        if (prev.bps == 0L && doneBytes > 0L) {
            val totalSec = (now - prev.startNs) / 1_000_000_000.0
            if (totalSec >= 0.05) {
                return (doneBytes / totalSec).toLong()
            }
        }
        return prev.bps
    }

    fun clear(id: String) {
        samples.remove(id)
    }
}

class AriaDroidCoordinator(private val context: Context) {
    private val prefs = context.getSharedPreferences("ariadroid_prefs", Context.MODE_PRIVATE)
    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scope: CoroutineScope = newScope()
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
        onServeProgress = ::handleServeProgress,
        onIncomingUploadProgress = ::handleIncomingUploadProgress,
    )
    private val chunkUploader = ChunkUploader(parallelChunks = settings.normalizedChunks())
    private val speedTracker = SpeedTracker()

    private val pushUploads = ConcurrentHashMap<String, TransferItem>()
    private val offerSends = ConcurrentHashMap<String, TransferItem>()
    private val incomingUploads = ConcurrentHashMap<String, TransferItem>()
    private val _pushFlow = MutableStateFlow<List<TransferItem>>(emptyList())
    private val _offerFlow = MutableStateFlow<List<TransferItem>>(emptyList())
    private val _incomingFlow = MutableStateFlow<List<TransferItem>>(emptyList())
    private val _transfers = MutableStateFlow<List<TransferItem>>(emptyList())
    val transfers: StateFlow<List<TransferItem>> = _transfers.asStateFlow()

    private val _activeTransferCount = MutableStateFlow(0)
    val activeTransferCount: StateFlow<Int> = _activeTransferCount.asStateFlow()

    val peers: StateFlow<List<DiscoveredPeer>> = discoveryManager.peers

    private val _statusText = MutableStateFlow("Starting...")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _shutdownEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val shutdownEvents: SharedFlow<Unit> = _shutdownEvents.asSharedFlow()

    private val appUpdater = AppUpdater(httpClient)
    val updateState: StateFlow<UpdateState> = appUpdater.state
    val currentVersionName: String = BuildConfig.VERSION_NAME

    private var started = false
    private var pollJob: Job? = null

    fun startAll() {
        if (started) return
        started = true
        if (!scope.isActive) {
            scope = newScope()
        }
        scope.launch {
            val port = localServer.start(scope)
            discoveryManager.httpPort = port
            discoveryManager.start(scope)
            val nativeOk = aria2Engine.start()
            val engineLabel = if (nativeOk) "aria2c native" else "Kotlin multi-range fallback"
            _statusText.value = "HTTP :$port | UDP :${settings.discoveryPort} | $engineLabel"
        }
        scope.launch {
            combine(aria2Engine.tasks, _offerFlow, _pushFlow, _incomingFlow) { aria, offers, push, incoming ->
                aria + offers + push + incoming
            }.collect { list ->
                _transfers.value = list
                _activeTransferCount.value = list.count {
                    it.state == TransferState.ACTIVE || it.state == TransferState.WAITING
                }
            }
        }
        pollJob = scope.launch {
            while (isActive) {
                aria2Engine.refreshTasks()
                delay(500)
            }
        }
        checkForUpdates(silent = true)
    }

    fun checkForUpdates(silent: Boolean = false) {
        scope.launch {
            appUpdater.checkForUpdate(currentVersionName, silent = silent)
        }
    }

    fun downloadLatestUpdate() {
        val release = (updateState.value as? UpdateState.UpdateAvailable)?.release ?: return
        scope.launch {
            appUpdater.downloadUpdate(context, release)
        }
    }

    fun stopAll() {
        started = false
        pollJob?.cancel()
        pollJob = null
        discoveryManager.stop()
        localServer.stop()
        scope.cancel()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { aria2Engine.stop() }
        }
        _activeTransferCount.value = 0
        _statusText.value = "Stopped"
        _shutdownEvents.tryEmit(Unit)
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
        if (pushUploads.remove(id) != null) {
            speedTracker.clear(id)
            _pushFlow.value = pushUploads.values.toList()
            return
        }
        if (offerSends.remove(id) != null) {
            speedTracker.clear(id)
            _offerFlow.value = offerSends.values.toList()
            return
        }
        if (incomingUploads.remove(id) != null) {
            speedTracker.clear(id)
            _incomingFlow.value = incomingUploads.values.toList()
            return
        }
        scope.launch { runCatching { aria2Engine.remove(id) } }
    }

    fun clearCompleted() {
        fun prune(map: ConcurrentHashMap<String, TransferItem>, flow: MutableStateFlow<List<TransferItem>>) {
            val doneIds = map.entries
                .filter { it.value.state == TransferState.COMPLETE || it.value.state == TransferState.ERROR }
                .map { it.key }
            doneIds.forEach {
                map.remove(it)
                speedTracker.clear(it)
            }
            if (doneIds.isNotEmpty()) {
                flow.value = map.values.toList()
            }
        }
        prune(pushUploads, _pushFlow)
        prune(offerSends, _offerFlow)
        prune(incomingUploads, _incomingFlow)
        scope.launch { runCatching { aria2Engine.clearCompleted() } }
    }

    private fun handleServeProgress(
        transferId: String,
        fileIndex: Int,
        name: String,
        sentBytes: Long,
        totalBytes: Long,
        activeConns: Int,
        done: Boolean,
    ) {
        val rowId = "send_${transferId}_$fileIndex"
        val speed = if (done) {
            speedTracker.clear(rowId)
            0L
        } else {
            speedTracker.update(rowId, sentBytes)
        }
        val state = if (done) TransferState.COMPLETE else if (sentBytes > 0L || activeConns > 0) TransferState.ACTIVE else TransferState.WAITING
        val label = when {
            done -> "COMPLETE"
            sentBytes > 0L || activeConns > 0 -> "SENDING"
            else -> "WAITING"
        }
        offerSends[rowId] = TransferItem(
            id = rowId,
            name = name,
            kind = TransferKind.OFFER_SEND,
            state = state,
            totalBytes = totalBytes,
            completedBytes = sentBytes,
            speedBytesPerSec = speed,
            connections = activeConns,
            statusLabel = label,
        )
        _offerFlow.value = offerSends.values.toList()
    }

    private fun handleIncomingUploadProgress(
        uploadId: String,
        filename: String,
        receivedBytes: Long,
        totalBytes: Long,
        done: Boolean,
    ) {
        val rowId = "in_$uploadId"
        val speed = if (done) {
            speedTracker.clear(rowId)
            0L
        } else {
            speedTracker.update(rowId, receivedBytes)
        }
        incomingUploads[rowId] = TransferItem(
            id = rowId,
            name = filename,
            kind = TransferKind.INCOMING_PUSH,
            state = if (done) TransferState.COMPLETE else TransferState.ACTIVE,
            totalBytes = totalBytes,
            completedBytes = receivedBytes,
            speedBytesPerSec = speed,
            connections = if (done) 0 else 1,
            statusLabel = if (done) "COMPLETE" else "RECEIVING",
        )
        _incomingFlow.value = incomingUploads.values.toList()
    }

    fun sendOfferToPeer(peer: DiscoveredPeer, sources: List<StagedSource>) {
        scope.launch {
            val transferId = UUID.randomUUID().toString().replace("-", "").take(16)
            val rowIds = sources.mapIndexed { idx, src ->
                val rowId = "send_${transferId}_$idx"
                offerSends[rowId] = TransferItem(
                    id = rowId,
                    name = src.name,
                    kind = TransferKind.OFFER_SEND,
                    state = TransferState.WAITING,
                    totalBytes = src.size,
                    completedBytes = 0L,
                    speedBytesPerSec = 0L,
                    connections = 0,
                    statusLabel = "HASHING",
                )
                rowId
            }
            _offerFlow.value = offerSends.values.toList()

            runCatching {
                val staged = localServer.stageSources(sources, transferId = transferId)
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
                    val rowId = "send_${transferId}_$idx"
                    offerSends[rowId]?.let { cur ->
                        offerSends[rowId] = cur.copy(state = TransferState.WAITING, statusLabel = "WAITING")
                    }
                }
                _offerFlow.value = offerSends.values.toList()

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
                rowIds.forEach { rowId ->
                    offerSends[rowId]?.let { cur ->
                        offerSends[rowId] = cur.copy(
                            state = TransferState.ERROR,
                            speedBytesPerSec = 0L,
                            connections = 0,
                            errorMessage = exc.message ?: "offer error",
                            statusLabel = "ERROR",
                        )
                    }
                }
                _offerFlow.value = offerSends.values.toList()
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
                    state = TransferState.WAITING,
                    totalBytes = src.size,
                    completedBytes = 0L,
                    speedBytesPerSec = 0L,
                    connections = chunks,
                    statusLabel = "HASHING",
                )
                _pushFlow.value = pushUploads.values.toList()
                runCatching {
                    chunkUploader.uploadSource(src, baseUrl, peer.token, chunks) { sent, total ->
                        val speed = speedTracker.update(taskId, sent)
                        pushUploads[taskId]?.let { cur ->
                            pushUploads[taskId] = cur.copy(
                                state = TransferState.ACTIVE,
                                completedBytes = sent,
                                totalBytes = total,
                                speedBytesPerSec = speed,
                                statusLabel = "UPLOADING",
                            )
                        }
                        _pushFlow.value = pushUploads.values.toList()
                    }
                    speedTracker.clear(taskId)
                    pushUploads[taskId]?.let { cur ->
                        pushUploads[taskId] = cur.copy(
                            state = TransferState.COMPLETE,
                            completedBytes = src.size,
                            speedBytesPerSec = 0L,
                            statusLabel = "COMPLETE",
                        )
                    }
                    _statusText.value = "Uploaded ${src.name} to ${peer.name}"
                }.onFailure { exc ->
                    speedTracker.clear(taskId)
                    pushUploads[taskId]?.let { cur ->
                        pushUploads[taskId] = cur.copy(
                            state = TransferState.ERROR,
                            speedBytesPerSec = 0L,
                            connections = 0,
                            errorMessage = exc.message ?: "upload error",
                            statusLabel = "ERROR",
                        )
                    }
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
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT) {
            handleExit()
            return START_NOT_STICKY
        }
        acquireLocks()
        ensureNotificationChannel()
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val exitIntent = Intent(this, TransferForegroundService::class.java).setAction(ACTION_EXIT)
        val exitPendingIntent = PendingIntent.getService(
            this,
            EXIT_REQUEST_CODE,
            exitIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AriaDroid Transfer Service")
            .setContentText("LAN server & multi-chunk engine active")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Exit", exitPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    private fun handleExit() {
        releaseLocks()
        (application as? AriaDroidApp)?.coordinator?.stopAll()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    private fun releaseLocks() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wifiLock = null
        wakeLock = null
    }

    private fun acquireLocks() {
        if (wifiLock == null) {
            val wifiMgr = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiMgr?.createWifiLock(mode, "AriaDroid:TransferWifiLock")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld == false) {
            runCatching { wifiLock?.acquire() }
        }
        if (wakeLock == null) {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AriaDroid:TransferWakeLock")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) {
            runCatching { wakeLock?.acquire() }
        }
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
        const val ACTION_EXIT = "com.borgorninja.ariadroid.action.EXIT"
        private const val EXIT_REQUEST_CODE = 53319

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).setAction(ACTION_EXIT)
            runCatching { context.startService(intent) }
        }
    }
}
