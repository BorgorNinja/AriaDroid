package com.borgorninja.ariadroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.content.Intent
import com.borgorninja.ariadroid.service.AriaDroidCoordinator
import com.borgorninja.ariadroid.update.UpdateState
import com.borgorninja.ariadroid.util.LogExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(coordinator: AriaDroidCoordinator) {
    val cur = coordinator.settings
    var deviceName by remember { mutableStateOf(cur.deviceName) }
    var chunks by remember { mutableFloatStateOf(cur.normalizedChunks().toFloat()) }
    var allowLanOffers by remember { mutableStateOf(cur.allowLanOffers) }
    var savedMsg by remember { mutableStateOf("") }
    val updateState by coordinator.updateState.collectAsState()
    val installApk = rememberApkInstaller()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var logMsg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = deviceName,
            onValueChange = { deviceName = it },
            label = { Text("Device Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = "Save Folder: ${cur.downloadDir.absolutePath}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(
            text = "Default Parallel Chunks: ${chunks.roundToInt()} (1-16)",
            style = MaterialTheme.typography.bodyMedium,
        )
        Slider(
            value = chunks,
            onValueChange = { chunks = it },
            valueRange = 1f..16f,
            steps = 14,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Allow offers from discovered LAN peers",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = allowLanOffers,
                onCheckedChange = { allowLanOffers = it },
            )
        }

        Button(
            onClick = {
                val updated = cur.copy(
                    deviceName = deviceName.trim().ifEmpty { cur.deviceName },
                    chunkCount = chunks.roundToInt(),
                    allowLanOffers = allowLanOffers,
                )
                coordinator.updateSettings(updated)
                savedMsg = "Settings saved"
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Save Settings")
        }

        if (savedMsg.isNotEmpty()) {
            Text(
                text = savedMsg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        Text(
            text = "App Updates",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = "Current version: v${coordinator.currentVersionName}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        when (val st = updateState) {
            UpdateState.Idle -> Unit
            UpdateState.Checking -> {
                Text(
                    text = "Checking GitHub Releases...",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            UpdateState.UpToDate -> {
                Text(
                    text = "You are on the latest version.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            is UpdateState.UpdateAvailable -> {
                Text(
                    text = "Update available: v${st.release.versionName}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (st.release.releaseNotes.isNotBlank()) {
                    Text(
                        text = st.release.releaseNotes.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = { coordinator.downloadLatestUpdate() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Download v${st.release.versionName}")
                }
            }
            is UpdateState.Downloading -> {
                val mbDone = st.downloadedBytes / (1024f * 1024f)
                val mbTotal = st.totalBytes / (1024f * 1024f)
                Text(
                    text = if (st.totalBytes > 0L) {
                        "Downloading v${st.release.versionName}: %.1f / %.1f MB".format(mbDone, mbTotal)
                    } else {
                        "Downloading v${st.release.versionName}: %.1f MB".format(mbDone)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (st.totalBytes > 0L) {
                    val progress = (st.downloadedBytes.toFloat() / st.totalBytes.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            is UpdateState.ReadyToInstall -> {
                Text(
                    text = "v${st.release.versionName} downloaded and ready to install.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Button(
                    onClick = { installApk(st.apkFile) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Install v${st.release.versionName}")
                }
            }
            is UpdateState.Error -> {
                Text(
                    text = st.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        OutlinedButton(
            onClick = { coordinator.checkForUpdates(silent = false) },
            enabled = updateState !is UpdateState.Checking && updateState !is UpdateState.Downloading,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Check for Updates")
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        Text(
            text = "Diagnostics",
            style = MaterialTheme.typography.titleMedium,
        )
        OutlinedButton(
            onClick = {
                scope.launch {
                    logMsg = "Exporting logs..."
                    runCatching {
                        val file = withContext(Dispatchers.IO) { LogExporter.exportToFile(context) }
                        context.startActivity(
                            Intent.createChooser(
                                LogExporter.shareIntent(context, file),
                                "Export AriaDroid logs",
                            )
                        )
                        logMsg = "Logs exported: ${file.name}"
                    }.onFailure { err ->
                        logMsg = "Log export failed: ${err.message}"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Export Logs")
        }
        if (logMsg.isNotEmpty()) {
            Text(
                text = logMsg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
