package com.borgorninja.ariadroid.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.borgorninja.ariadroid.pairing.QrPairingManager
import com.borgorninja.ariadroid.service.AriaDroidCoordinator
import java.util.concurrent.Executors

@Composable
fun QrScanPairScreen(
    coordinator: AriaDroidCoordinator,
    onPaired: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var uriInput by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf("") }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp),
        ) {
            if (!hasCameraPermission) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Grant Camera Permission to Scan QR")
                    }
                }
            } else {
                val executor = remember { Executors.newSingleThreadExecutor() }
                DisposableEffect(Unit) {
                    onDispose { executor.shutdown() }
                }

                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        val previewView = PreviewView(ctx)
                        val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                        cameraProviderFuture.addListener({
                            val provider = cameraProviderFuture.get()
                            val preview = Preview.Builder().build().apply {
                                setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(executor) { image ->
                                try {
                                    val plane = image.planes.firstOrNull()
                                    if (plane != null) {
                                        val buf = plane.buffer
                                        val w = image.width
                                        val h = image.height
                                        val rowStride = plane.rowStride
                                        val bytes = ByteArray(w * h)
                                        if (rowStride == w) {
                                            buf.get(bytes, 0, minOf(bytes.size, buf.remaining()))
                                        } else {
                                            val rowBuf = ByteArray(rowStride)
                                            for (row in 0 until h) {
                                                val toRead = minOf(rowStride, buf.remaining())
                                                if (toRead <= 0) break
                                                buf.get(rowBuf, 0, toRead)
                                                System.arraycopy(rowBuf, 0, bytes, row * w, minOf(w, toRead))
                                            }
                                        }
                                        val decoded = QrPairingManager.decodeQrFromYuv(bytes, w, h)
                                        if (decoded != null && decoded.startsWith("ariashare://pair")) {
                                            coordinator.pairWithUri(decoded).onSuccess {
                                                previewView.post { onPaired() }
                                            }.onFailure { err ->
                                                feedback = err.message ?: "Invalid QR"
                                            }
                                        }
                                    }
                                } finally {
                                    image.close()
                                }
                            }
                            runCatching {
                                provider.unbindAll()
                                provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis,
                                )
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    },
                )
            }
        }

        Text(
            text = "Or paste pairing URI:",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        OutlinedTextField(
            value = uriInput,
            onValueChange = { uriInput = it },
            placeholder = { Text("ariashare://pair?host=...&port=53318&token=...&v=1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                coordinator.pairWithUri(uriInput)
                    .onSuccess {
                        feedback = "Paired with ${it.name}"
                        onPaired()
                    }
                    .onFailure { err -> feedback = err.message ?: "Invalid URI" }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Pair Manually")
        }

        if (feedback.isNotEmpty()) {
            Text(
                text = feedback,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
}
