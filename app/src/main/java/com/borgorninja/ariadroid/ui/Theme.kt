package com.borgorninja.ariadroid.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val AriaUploadGreen = Color(0xFF10B981)
val AriaUploadTint = Color(0xFF064E3B)
val AriaDownloadCyan = Color(0xFF38BDF8)
val AriaDownloadTint = Color(0xFF0C4A6E)
val AriaWarningAmber = Color(0xFFFBBF24)

private val AriaDarkColors = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF082032),
    secondary = Color(0xFF7DD3FC),
    background = Color(0xFF0F141C),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF161D27),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF1F2A38),
    onSurfaceVariant = Color(0xFF94A3B8),
    error = Color(0xFFEF4444),
)

@Composable
fun AriaDroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AriaDarkColors,
        content = content,
    )
}
