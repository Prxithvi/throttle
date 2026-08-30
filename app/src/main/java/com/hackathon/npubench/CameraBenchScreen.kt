package com.hackathon.npubench

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

@Composable
fun CameraBenchScreen(
    modelBytes: ByteArray?,
    modelName: String,
    initialBackend: Backend,
    telemetry: DeviceTelemetry
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    var selectedBackend by remember { mutableStateOf(initialBackend) }
    var lastResult by remember { mutableStateOf<LiveInferenceResult?>(null) }
    var liveSnapshot by remember { mutableStateOf(telemetry.snapshot()) }

    LaunchedEffect(Unit) {
        while (true) {
            liveSnapshot = telemetry.snapshot()
            kotlinx.coroutines.delay(2000) // refresh every 2s — battery/thermal don't change faster than this
        }
    }
    var fps by remember { mutableStateOf(0.0) }

    LaunchedEffect(Unit) {
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }
    var liveSnapshot by remember { mutableStateOf(telemetry.snapshot()) }

    LaunchedEffect(Unit) {
        while (true) {
            liveSnapshot = telemetry.snapshot()
            kotlinx.coroutines.delay(2000)
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            "Live Camera Classification",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(12.dp)
        )

        if (modelBytes == null) {
            Text(
                "Pick a model on the Benchmark tab first.",
                modifier = Modifier.padding(16.dp)
            )
            return@Column
        }

        if (!hasPermission) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Camera permission is required for live classification.")
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant permission")
                }
            }
            return@Column
        }

        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(Backend.CPU, Backend.GPU, Backend.NNAPI).forEach { b ->
                FilterChip(
                    selected = selectedBackend == b,
                    onClick = { selectedBackend = b },
                    label = { Text(b.name) }
                )
            }
        }

        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val previewView = PreviewView(ctx)
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    val executor = Executors.newSingleThreadExecutor()

                    cameraProviderFuture.addListener({
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }

                        var classifier = LiveClassifier(ctx, modelBytes, selectedBackend)
                        var lastBackendUsed = selectedBackend
                        var lastFrameTime = System.currentTimeMillis()

                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(executor) { imageProxy ->
                            try {
                                if (selectedBackend != lastBackendUsed) {
                                    classifier.close()
                                    classifier = LiveClassifier(ctx, modelBytes, selectedBackend)
                                    lastBackendUsed = selectedBackend
                                }
                                val result = classifier.classify(imageProxy)
                                val now = System.currentTimeMillis()
                                val delta = now - lastFrameTime
                                lastFrameTime = now
                                fps = if (delta > 0) 1000.0 / delta else 0.0
                                lastResult = result
                            } catch (e: Exception) {
                                Log.e("CameraBenchScreen", "Frame failed: ${e.message}")
                            } finally {
                                imageProxy.close()
                            }
                        }

                        try {
                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis
                            )
                        } catch (e: Exception) {
                            Log.e("CameraBenchScreen", "Camera bind failed: ${e.message}")
                        }
                    }, ContextCompat.getMainExecutor(ctx))

                    previewView
                }
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .background(Color.Black.copy(alpha = 0.6f), shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "🔋 ${liveSnapshot.batteryPercent}%  ·  ${liveSnapshot.batteryTempCelsius}°C  ·  ${liveSnapshot.thermalStatus}",
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium
                )
            }

            lastResult?.let { result ->
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.6f))
                        .padding(12.dp)
                ) {
                    Text(
                        "${result.backend.name} · %.1f ms · %.0f fps".format(result.latencyMs, fps),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge
                    )
                    result.predictions.forEach { p ->
                        Text(
                            "${p.label}: %.1f%%".format(p.confidence * 100),
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}