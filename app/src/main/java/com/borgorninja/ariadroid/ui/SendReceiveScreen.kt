package com.borgorninja.ariadroid.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.borgorninja.ariadroid.discovery.LanDiscoveryManager
import com.borgorninja.ariadroid.model.DiscoveredPeer
import com.borgorninja.ariadroid.model.TransferState
import com.borgorninja.ariadroid.pairing.QrPairingManager
import com.borgorninja.ariadroid.service.AriaDroidCoordinator
import kotlin.math.roundToInt

@Composable
fun SendReceiveScreen(
    coordinator: AriaDroidCoordinator,
    onOpenTransfers: () -> Unit = {},
) {
    val peers by coordinator.peers.collectAsState()
    val transfers by coordinator.transfers.collectAsState()
    val activeTransfers = remember(transfers) {
        transfers.filter { it.state == TransferState.ACTIVE || it.state == TransferState.WAITING }
    }
    var pendingPeer by remember { mutableStateOf<DiscoveredPeer?>(null) }
    var pendingPush by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val peer = pendingPeer ?: return@rememberLauncherForActivityResult
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val sources = uris.mapNotNull { coordinator.resolveContentUri(it) }
        if (sources.isEmpty()) return@rememberLauncherForActivityResult
        if (pendingPush) {
            coordinator.pushUploadToPeer(peer, sources)
        } else {
            coordinator.sendOfferToPeer(peer, sources)
        }
    }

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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = coordinator.settings.deviceName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "LAN IP: ${LanDiscoveryManager.getLocalLanIp()}:${coordinator.localServer.boundPort}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = { showQr = true }) {
                    Text("My QR")
                }
            }
        }

        if (activeTransfers.isNotEmpty()) {
            Card(
                onClick = onOpenTransfers,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Active Uploads & Transfers (${activeTransfers.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "View All",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    activeTransfers.take(3).forEach { item ->
                        val isUp = isUploadKind(item.kind)
                        val accent = if (isUp) AriaUploadGreen else AriaDownloadCyan
                        val pillBg = if (isUp) AriaUploadTint else AriaDownloadTint
                        val pct = (item.progressFraction * 100f).roundToInt()
                        val speed = if (item.speedBytesPerSec > 0) " • ${formatBytes(item.speedBytesPerSec)}/s" else ""
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = pillBg,
                                    shape = RoundedCornerShape(4.dp),
                                ) {
                                    Text(
                                        text = transferKindLabel(item.kind),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = accent,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "$pct%$speed",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            LinearProgressIndicator(
                                progress = { item.progressFraction },
                                color = accent,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (activeTransfers.size > 3) {
                        Text(
                            text = "+${activeTransfers.size - 3} more in Transfers tab",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Text(
            text = "Discovered LAN Peers (${peers.size})",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )

        if (peers.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Listening for AriaWin / AriaDroid beacons on UDP 53319, or pair via QR.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(peers, key = { "${it.deviceId}_${it.host}_${it.port}" }) { peer ->
                    PeerCard(
                        peer = peer,
                        onSendOffer = {
                            pendingPeer = peer
                            pendingPush = false
                            filePicker.launch(arrayOf("*/*"))
                        },
                        onPushUpload = {
                            pendingPeer = peer
                            pendingPush = true
                            filePicker.launch(arrayOf("*/*"))
                        },
                    )
                }
            }
        }
    }

    if (showQr) {
        val uri = remember(showQr) { coordinator.buildMyPairingUri() }
        val bmp = remember(uri) { QrPairingManager.generateQrBitmap(uri, 512) }
        AlertDialog(
            onDismissRequest = { showQr = false },
            title = { Text("Pair with This Device") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Pairing QR",
                        modifier = Modifier.size(240.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = uri,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showQr = false }) { Text("Close") }
            },
        )
    }
}

@Composable
private fun PeerCard(
    peer: DiscoveredPeer,
    onSendOffer: () -> Unit,
    onPushUpload: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (peer.paired) "[PAIRED] ${peer.name}" else peer.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = peer.platform,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "${peer.host}:${peer.port}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSendOffer, modifier = Modifier.weight(1f)) {
                    Text("Send (IDM Pull)")
                }
                OutlinedButton(
                    onClick = onPushUpload,
                    enabled = peer.token.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Push Upload")
                }
            }
        }
    }
}
