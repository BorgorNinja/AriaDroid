package com.borgorninja.ariadroid.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val downloadUrl: String,
    val assetName: String,
    val assetSize: Long,
    val releaseNotes: String,
    val htmlUrl: String,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateState
    data class Downloading(
        val release: ReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateState
    data class ReadyToInstall(val release: ReleaseInfo, val apkFile: File) : UpdateState
    data class Error(val message: String) : UpdateState
}

fun compareSemver(current: String, candidate: String): Int {
    fun parseParts(raw: String): List<Int> {
        val clean = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (clean.isEmpty()) return listOf(0)
        return clean.split('.').map { it.trim().toIntOrNull() ?: 0 }
    }

    val curParts = parseParts(current)
    val candParts = parseParts(candidate)
    val maxLen = maxOf(curParts.size, candParts.size)
    for (i in 0 until maxLen) {
        val a = curParts.getOrElse(i) { 0 }
        val b = candParts.getOrElse(i) { 0 }
        if (a != b) return a.compareTo(b)
    }
    return 0
}

fun parseLatestRelease(json: String): ReleaseInfo? {
    val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
    if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) {
        return null
    }
    val tagName = obj.optString("tag_name", "").trim()
    if (tagName.isEmpty()) return null
    val versionName = tagName.removePrefix("v").removePrefix("V")
    val assets = obj.optJSONArray("assets") ?: return null

    var preferredAsset: JSONObject? = null
    var fallbackApkAsset: JSONObject? = null
    for (i in 0 until assets.length()) {
        val asset = assets.optJSONObject(i) ?: continue
        val name = asset.optString("name", "")
        val url = asset.optString("browser_download_url", "")
        if (url.isBlank() || !name.endsWith(".apk", ignoreCase = true)) continue
        if (name.equals("AriaDroid-release.apk", ignoreCase = true)) {
            preferredAsset = asset
            break
        }
        if (fallbackApkAsset == null) {
            fallbackApkAsset = asset
        }
    }

    val chosen = preferredAsset ?: fallbackApkAsset ?: return null
    val downloadUrl = chosen.optString("browser_download_url", "")
    if (downloadUrl.isBlank()) return null

    return ReleaseInfo(
        tagName = tagName,
        versionName = versionName,
        downloadUrl = downloadUrl,
        assetName = chosen.optString("name", "AriaDroid-release.apk"),
        assetSize = chosen.optLong("size", 0L),
        releaseNotes = obj.optString("body", ""),
        htmlUrl = obj.optString("html_url", ""),
    )
}

class AppUpdater(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
    private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    suspend fun checkForUpdate(currentVersion: String, silent: Boolean = false) {
        if (!silent) {
            _state.value = UpdateState.Checking
        }
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(latestReleaseUrl)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "AriaDroid/$currentVersion")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        if (silent) {
                            _state.value = UpdateState.Idle
                        } else {
                            _state.value = UpdateState.Error("Update check failed (HTTP ${response.code})")
                        }
                        return@withContext
                    }
                    val body = response.body?.string().orEmpty()
                    val release = parseLatestRelease(body)
                    if (release == null) {
                        _state.value = if (silent) UpdateState.Idle else UpdateState.UpToDate
                        return@withContext
                    }
                    if (compareSemver(currentVersion, release.versionName) < 0) {
                        _state.value = UpdateState.UpdateAvailable(release)
                    } else {
                        _state.value = if (silent) UpdateState.Idle else UpdateState.UpToDate
                    }
                }
            }.onFailure { exc ->
                _state.value = if (silent) {
                    UpdateState.Idle
                } else {
                    UpdateState.Error(exc.message ?: "Update check failed")
                }
            }
        }
    }

    suspend fun downloadUpdate(context: Context, release: ReleaseInfo) {
        _state.value = UpdateState.Downloading(release, 0L, release.assetSize)
        withContext(Dispatchers.IO) {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { old ->
                if (old.isFile && (old.name.endsWith(".apk") || old.name.endsWith(".part"))) {
                    old.delete()
                }
            }
            val safeName = File(release.assetName).name.ifBlank { "AriaDroid-release.apk" }
            val partFile = File(updatesDir, "$safeName.part")
            val finalFile = File(updatesDir, safeName)

            runCatching {
                val request = Request.Builder()
                    .url(release.downloadUrl)
                    .header("User-Agent", "AriaDroid")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("Download failed (HTTP ${response.code})")
                    }
                    val body = response.body ?: throw IllegalStateException("Empty download body")
                    val total = body.contentLength().takeIf { it > 0L } ?: release.assetSize
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastReportMs = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 150L) {
                                    lastReportMs = now
                                    _state.value = UpdateState.Downloading(release, downloaded, total)
                                }
                            }
                            output.fd.sync()
                        }
                    }

                    if (finalFile.exists()) {
                        finalFile.delete()
                    }
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }
                    _state.value = UpdateState.ReadyToInstall(release, finalFile)
                }
            }.onFailure { exc ->
                partFile.delete()
                _state.value = UpdateState.Error(exc.message ?: "Download failed")
            }
        }
    }

    companion object {
        const val DEFAULT_LATEST_RELEASE_URL =
            "https://api.github.com/repos/BorgorNinja/AriaDroid/releases/latest"

        fun canRequestPackageInstalls(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                context.packageManager.canRequestPackageInstalls()
        }

        fun createUnknownSourcesIntent(context: Context): Intent {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }

        fun createInstallApkIntent(context: Context, apkFile: File): Intent {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
