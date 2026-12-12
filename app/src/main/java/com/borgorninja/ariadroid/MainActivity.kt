package com.borgorninja.ariadroid

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.borgorninja.ariadroid.service.TransferForegroundService
import com.borgorninja.ariadroid.ui.AriaDroidTheme
import com.borgorninja.ariadroid.ui.MainScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val app = application as AriaDroidApp
        TransferForegroundService.start(this)
        app.coordinator.startAll()

        lifecycleScope.launch {
            app.coordinator.shutdownEvents.collect {
                finishAndRemoveTask()
            }
        }

        setContent {
            AriaDroidTheme {
                MainScreen(coordinator = app.coordinator)
            }
        }
    }
}
