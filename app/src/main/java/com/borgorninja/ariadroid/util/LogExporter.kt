package com.borgorninja.ariadroid.util

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object LogExporter {

    private const val LOGCAT_TIMEOUT_SEC = 15L

    /**
     * Dumps the logcat buffer readable by this app and writes it, with a
     * device header, to cacheDir/logs. Blocking: call from Dispatchers.IO.
     */
    fun exportToFile(context: Context): File {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val out = File(dir, "ariadroid-logs-$stamp.txt")

        val header = buildString {
            appendLine("AriaDroid log export")
            appendLine("Exported: $stamp")
            appendLine("Package: ${context.packageName}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("----- logcat -----")
        }

        out.bufferedWriter().use { writer ->
            writer.write(header)
            writer.write(readLogcat())
        }
        return out
    }

    /** Intent that shares an exported log file through the app's FileProvider. */
    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun readLogcat(): String {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime")
            .redirectErrorStream(true)
            .start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(LOGCAT_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return "\n[logcat timed out after ${LOGCAT_TIMEOUT_SEC}s; output may be incomplete]\n"
        }
        return text
    }
}
