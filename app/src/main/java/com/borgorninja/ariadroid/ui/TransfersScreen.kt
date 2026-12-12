package com.borgorninja.ariadroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.borgorninja.ariadroid.model.TransferItem
import com.borgorninja.ariadroid.model.TransferKind
import com.borgorninja.ariadroid.model.TransferState
import com.borgorninja.ariadroid.service.AriaDroidCoordinator
import kotlin.math.roundToInt

@Composable
fun TransfersScreen(coordinator: AriaDroidCoordinator) {
    val transfers by coordinator.transfers.collectAsState()
    var urlText by remember { mutableStateOf("") }
    var chunksSlider by remember { mutableFloatStateOf(coordinator.settings.normalizedChunks().toFloat()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Standalone Multi-Chunk URL Download",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    placeholder = { Text("https://example.com/file.zip") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Parallel Chunks: ${chunksSlider.roundToInt()}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = chunksSlider,
                    onValueChange = { chunksSlider = it },
                    valueRange = 1f..16f,
                    steps = 14,
                )
                Button(
                    onClick = {
                        val u = urlText.trim()
                        if (u.startsWith("http://") || u.startsWith("https://")) {
                            coordinator.downloadUrl(u, chunksSlider.roundToInt())
                            urlText = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Download with ${chunksSlider.roundToInt()} Chunks")
                }
            }
        }

        Text(
            text = "Queue (${transfers.size})",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )

        if (transfers.isEmpty()) {
            Text(
                text = "No active or recent transfers.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(transfers, key = { it.id }) { item ->
                    TransferCard(
                        item = item,
                        onPause = { coordinator.pauseTransfer(item.id) },
                        onResume = { coordinator.resumeTransfer(item.id) },
                        onCancel = { coordinator.removeTransfer(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TransferCard(
    item: TransferItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = item.state.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            LinearProgressIndicator(
                progress = { item.progressFraction },
                modifier = Modifier.fillMaxWidth(),
            )
            val pct = (item.progressFraction * 100f).roundToInt()
            val speed = if (item.speedBytesPerSec > 0) " • ${formatBytes(item.speedBytesPerSec)}/s" else ""
            Text(
                text = "$pct% (${formatBytes(item.completedBytes)} / ${formatBytes(item.totalBytes)})$speed • ${item.connections} chunks",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.errorMessage.isNotEmpty()) {
                Text(
                    text = item.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (item.kind != TransferKind.PUSH_UPLOAD) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.kind == TransferKind.ARIA2 && item.state == TransferState.ACTIVE) {
                        OutlinedButton(onClick = onPause) { Text("Pause") }
                    }
                    if (item.kind == TransferKind.ARIA2 && item.state == TransferState.PAUSED) {
                        OutlinedButton(onClick = onResume) { Text("Resume") }
                    }
                    OutlinedButton(onClick = onCancel) { Text("Remove") }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var valNum = bytes.toDouble()
    for (unit in units) {
        if (valNum < 1024.0 || unit == units.last()) {
            return if (unit == "B") "${valNum.toLong()} B" else String.format("%.1f %s", valNum, unit)
        }
        valNum /= 1024.0
    }
    return "$bytes B"
}
