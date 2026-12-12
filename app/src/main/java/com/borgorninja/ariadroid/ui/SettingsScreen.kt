package com.borgorninja.ariadroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.borgorninja.ariadroid.service.AriaDroidCoordinator
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(coordinator: AriaDroidCoordinator) {
    val cur = coordinator.settings
    var deviceName by remember { mutableStateOf(cur.deviceName) }
    var chunks by remember { mutableFloatStateOf(cur.normalizedChunks().toFloat()) }
    var allowLanOffers by remember { mutableStateOf(cur.allowLanOffers) }
    var savedMsg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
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
    }
}
