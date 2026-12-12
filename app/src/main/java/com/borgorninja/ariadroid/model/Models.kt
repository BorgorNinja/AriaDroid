package com.borgorninja.ariadroid.model

import java.io.File

object ProtocolConstants {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_HTTP_PORT = 53318
    const val DEFAULT_DISCOVERY_PORT = 53319
    const val DEFAULT_RPC_PORT = 6800
    const val STREAM_BLOCK_SIZE = 256 * 1024
}

data class PairingInfo(
    val host: String,
    val port: Int,
    val token: String,
    val name: String,
    val v: Int = ProtocolConstants.PROTOCOL_VERSION,
)

data class DiscoveredPeer(
    val deviceId: String,
    val name: String,
    val platform: String,
    val host: String,
    val port: Int,
    val v: Int,
    val lastSeenMs: Long,
    val token: String = "",
    val paired: Boolean = false,
)

enum class TransferState {
    ACTIVE,
    WAITING,
    PAUSED,
    COMPLETE,
    ERROR,
}

enum class TransferKind {
    ARIA2,
    FALLBACK_PULL,
    PUSH_UPLOAD,
    OFFER_SEND,
    INCOMING_PUSH,
}

data class TransferItem(
    val id: String,
    val name: String,
    val kind: TransferKind,
    val state: TransferState,
    val totalBytes: Long,
    val completedBytes: Long,
    val speedBytesPerSec: Long,
    val connections: Int,
    val errorMessage: String = "",
    val statusLabel: String = "",
) {
    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f else (completedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}

data class OfferFileItem(
    val index: Int,
    val name: String,
    val size: Long,
    val sha256: String = "",
)

data class OfferManifest(
    val transferId: String,
    val senderId: String,
    val senderName: String,
    val senderHost: String,
    val senderPort: Int,
    val downloadToken: String,
    val files: List<OfferFileItem>,
)

data class AppSettings(
    val deviceId: String,
    val deviceName: String,
    val downloadDir: File,
    val httpPort: Int = ProtocolConstants.DEFAULT_HTTP_PORT,
    val discoveryPort: Int = ProtocolConstants.DEFAULT_DISCOVERY_PORT,
    val chunkCount: Int = 8,
    val pairingToken: String,
    val allowLanOffers: Boolean = true,
) {
    fun normalizedChunks(): Int = chunkCount.coerceIn(1, 16)
}
