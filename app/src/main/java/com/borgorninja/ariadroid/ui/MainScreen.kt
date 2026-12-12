package com.borgorninja.ariadroid.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.borgorninja.ariadroid.service.AriaDroidCoordinator
import com.borgorninja.ariadroid.update.AppUpdater
import com.borgorninja.ariadroid.update.UpdateState
import java.io.File

@Composable
internal fun rememberApkInstaller(): (File) -> Unit {
    val context = LocalContext.current
    var pendingApk by remember { mutableStateOf<File?>(null) }
    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        val apk = pendingApk
        if (apk != null && apk.exists() && AppUpdater.canRequestPackageInstalls(context)) {
            pendingApk = null
            context.startActivity(AppUpdater.createInstallApkIntent(context, apk))
        }
    }
    return { apkFile ->
        if (AppUpdater.canRequestPackageInstalls(context)) {
            context.startActivity(AppUpdater.createInstallApkIntent(context, apkFile))
        } else {
            pendingApk = apkFile
            unknownSourcesLauncher.launch(AppUpdater.createUnknownSourcesIntent(context))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(coordinator: AriaDroidCoordinator) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val status by coordinator.statusText.collectAsState()
    val activeCount by coordinator.activeTransferCount.collectAsState()
    val updateState by coordinator.updateState.collectAsState()
    var dismissedTag by remember { mutableStateOf<String?>(null) }
    val installApk = rememberApkInstaller()

    val tabs = listOf(
        "Share" to Icons.Default.Share,
        "Transfers" to Icons.Default.Download,
        "QR Pair" to Icons.Default.QrCodeScanner,
        "Settings" to Icons.Default.Settings,
    )
    val hasUpdateBadge = updateState is UpdateState.UpdateAvailable || updateState is UpdateState.ReadyToInstall

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("AriaDroid") },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                UpdateBanner(
                    updateState = updateState,
                    dismissedTag = dismissedTag,
                    onDownload = { coordinator.downloadLatestUpdate() },
                    onInstall = installApk,
                    onDismiss = { tag -> dismissedTag = tag },
                )
            }
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                tabs.forEachIndexed { idx, (label, icon) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = {
                            if (idx == 1 && activeCount > 0) {
                                BadgedBox(badge = { Badge { Text(activeCount.toString()) } }) {
                                    Icon(icon, contentDescription = label)
                                }
                            } else if (idx == 3 && hasUpdateBadge) {
                                BadgedBox(badge = { Badge() }) {
                                    Icon(icon, contentDescription = label)
                                }
                            } else {
                                Icon(icon, contentDescription = label)
                            }
                        },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { padding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            color = MaterialTheme.colorScheme.background,
        ) {
            when (selectedTab) {
                0 -> SendReceiveScreen(coordinator, onOpenTransfers = { selectedTab = 1 })
                1 -> TransfersScreen(coordinator)
                2 -> QrScanPairScreen(
                    coordinator = coordinator,
                    onPaired = { selectedTab = 0 },
                )
                3 -> SettingsScreen(coordinator)
            }
        }
    }
}

@Composable
private fun UpdateBanner(
    updateState: UpdateState,
    dismissedTag: String?,
    onDownload: () -> Unit,
    onInstall: (File) -> Unit,
    onDismiss: (String) -> Unit,
) {
    when (updateState) {
        is UpdateState.UpdateAvailable -> {
            if (updateState.release.tagName == dismissedTag) return
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = "Update v${updateState.release.versionName} available",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDownload) {
                        Text("Download")
                    }
                    IconButton(
                        onClick = { onDismiss(updateState.release.tagName) },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        is UpdateState.Downloading -> {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val pct = if (updateState.totalBytes > 0L) {
                        ((updateState.downloadedBytes * 100L) / updateState.totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        null
                    }
                    Text(
                        text = if (pct != null) {
                            "Downloading v${updateState.release.versionName} ($pct%)"
                        } else {
                            "Downloading v${updateState.release.versionName}..."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    if (updateState.totalBytes > 0L) {
                        val progress = (updateState.downloadedBytes.toFloat() / updateState.totalBytes.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        is UpdateState.ReadyToInstall -> {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    Text(
                        text = "v${updateState.release.versionName} ready to install",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onInstall(updateState.apkFile) }) {
                        Text("Install")
                    }
                }
            }
        }

        else -> Unit
    }
}
