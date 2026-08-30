package com.hackathon.npubench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BenchScreen()
                }
            }
        }
    }
}

fun colorForBackend(b: Backend): Color = when (b) {
    Backend.CPU -> Color(0xFF757575)
    Backend.GPU -> Color(0xFF2E7D32)
    Backend.NNAPI -> Color(0xFF1565C0)
    Backend.NPU -> Color(0xFF6A1B9A)
}

/** Traffic-light trust signal per result: fell back, jittery, or genuinely stable+accelerated. */
fun confidenceBadge(r: BenchmarkResult): Pair<String, Color> {
    if (!r.ranOnRequestedBackend) return "🔴 Fell back to CPU" to Color(0xFFC62828)
    val jitterRatio = if (r.avgLatencyMs > 0) r.stdDevMs / r.avgLatencyMs else 0.0
    return if (jitterRatio > 0.15) "🟡 Accelerated but jittery" to Color(0xFFF9A825)
    else "🟢 Stable & accelerated" to Color(0xFF2E7D32)
}

/** One-line plain-English summary of which backend to pick and why. */
fun generateVerdict(results: List<BenchmarkResult>): String? {
    val valid = results.filter { it.ranOnRequestedBackend }
    if (valid.isEmpty()) return null
    val byBackend = valid.groupBy { it.backendUsed }
    val avgLatency = byBackend.mapValues { (_, list) -> list.map { it.avgLatencyMs }.average() }
    val avgDrain = byBackend.mapValues { (_, list) ->
        list.map { (it.telemetryBefore.batteryPercent - it.telemetryAfter.batteryPercent).coerceAtLeast(0) }.average()
    }
    val bestSpeed = avgLatency.minByOrNull { it.value }?.key ?: return null
    val bestBattery = avgDrain.minByOrNull { it.value }?.key ?: return null
    return if (bestSpeed == bestBattery) {
        "${bestSpeed.name} wins on both speed and battery — clear choice for this model."
    } else {
        "${bestSpeed.name} is fastest, but ${bestBattery.name} sips less battery — pick based on whether this runs briefly or continuously."
    }
}

/** Maps Android thermal status strings to a severity rank so we can detect "getting worse". */
fun thermalRank(status: String): Int = when (status.uppercase(Locale.US)) {
    "NONE" -> 0
    "LIGHT" -> 1
    "MODERATE" -> 2
    "SEVERE" -> 3
    "CRITICAL" -> 4
    "EMERGENCY" -> 5
    "SHUTDOWN" -> 6
    else -> -1
}

@Composable
fun BenchScreen() {
    val context = LocalContext.current
    val telemetry = remember { DeviceTelemetry(context) }
    val scope = rememberCoroutineScope()

    var selectedAsset by remember { mutableStateOf<String?>(null) }
    var pickedUri by remember { mutableStateOf<Uri?>(null) }
    var pickedName by remember { mutableStateOf("No model selected") }
    var isRunning by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<BenchmarkResult>>(ResultsStore.loadResults(context)) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var compatibilityNote by remember { mutableStateOf<String?>(null) }
    var useAveraged by remember { mutableStateOf(false) }
    var backendFilter by remember { mutableStateOf<Backend?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var regressionWarning by remember { mutableStateOf<String?>(null) }

    var stressRunning by remember { mutableStateOf(false) }
    var stressActive by remember { mutableStateOf(true) }
    var stressPoints by remember { mutableStateOf(listOf<StressPoint>()) }
    var throttleWarning by remember { mutableStateOf<String?>(null) }
    var stressCostPer1000 by remember { mutableStateOf<Double?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedAsset = null
            pickedUri = uri
            pickedName = uri.lastPathSegment ?: "model.tflite"
            errorText = null
        }
    }

    suspend fun loadModelBytes(): ByteArray = withContext(Dispatchers.IO) {
        val asset = selectedAsset
        if (asset != null) {
            context.assets.open(asset).use { it.readBytes() }
        } else {
            val uri = pickedUri ?: error("No model selected")
            context.contentResolver.openInputStream(uri)!!.readBytes()
        }
    }

    fun runAndStore(bench: suspend (ByteArray) -> BenchmarkResult) {
        isRunning = true
        errorText = null
        scope.launch {
            try {
                val bytes = loadModelBytes()
                val raw = if (useAveraged) {
                    ModelBenchmark.averaged(rounds = 3) { bench(bytes) }
                } else {
                    bench(bytes)
                }
                val opNote = CompatibilitySignal.check(bytes)
                val tagged = raw.copy(
                    note = "[$pickedName] ${raw.note}",
                    opSupportNote = opNote
                )

                // Regression check against this backend+model's best-ever recorded run.
                val historicalBest = results
                    .filter { it.backendUsed == tagged.backendUsed && it.note.startsWith("[$pickedName]") && it.ranOnRequestedBackend }
                    .minOfOrNull { it.avgLatencyMs }
                regressionWarning = if (historicalBest != null && tagged.ranOnRequestedBackend &&
                    tagged.avgLatencyMs > historicalBest * 1.15
                ) {
                    val pct = ((tagged.avgLatencyMs - historicalBest) / historicalBest * 100).toInt()
                    "${tagged.backendLabel} is running $pct% slower than your best recorded run for this model — possible thermal throttling or background interference."
                } else null

                results = listOf(tagged) + results
                ResultsStore.save(context, results)
            } catch (e: Exception) {
                errorText = "Failed: ${e.message}"
            } finally {
                isRunning = false
            }
        }
    }

    val canRun = (selectedAsset != null || pickedUri != null) && !isRunning && !stressRunning
    val filteredResults = backendFilter?.let { f -> results.filter { it.backendUsed == f } } ?: results
    val best = remember(results) { BestPick.pick(results) }
    val verdict = remember(results) { generateVerdict(results) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("NPU Bench Suite", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Pick a bundled model below, or use your own .tflite file.",
            style = MaterialTheme.typography.bodySmall
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                selectedAsset = "mobilenet_v1_1.0_224.tflite"
                pickedUri = null
                pickedName = "Float32 (bundled)"
                errorText = null
                scope.launch { compatibilityNote = CompatibilitySignal.check(loadModelBytes()) }
            }) { Text("Float32 model") }

            Button(onClick = {
                selectedAsset = "mobilenet_v1_1.0_224_quant.tflite"
                pickedUri = null
                pickedName = "Quantized (bundled)"
                errorText = null
                scope.launch { compatibilityNote = CompatibilitySignal.check(loadModelBytes()) }
            }) { Text("Quantized model") }
        }

        Button(onClick = { filePicker.launch(arrayOf("*/*")) }) {
            Text("...or pick a different .tflite file")
        }
        Text("Selected: $pickedName")

        compatibilityNote?.let {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(it, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        verdict?.let {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            ) {
                Text(
                    it,
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        regressionWarning?.let {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Text(it, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = useAveraged, onCheckedChange = { useAveraged = it })
            Spacer(Modifier.width(8.dp))
            Text(
                if (useAveraged) "Averaged mode: 3 runs blended (steadier numbers)"
                else "Single-run mode (faster, noisier)",
                style = MaterialTheme.typography.bodySmall
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = canRun, onClick = {
                runAndStore { bytes -> ModelBenchmark.runCpuBenchmark(bytes, telemetry, context, 20, save = false) }
            }) { Text(if (isRunning) "..." else "CPU") }

            Button(enabled = canRun, onClick = {
                runAndStore { bytes -> ModelBenchmark.runGpuBenchmark(bytes, telemetry, context, 20, save = false) }
            }) { Text(if (isRunning) "..." else "GPU") }

            Button(enabled = canRun, onClick = {
                runAndStore { bytes -> ModelBenchmark.runNnApiBenchmark(bytes, telemetry, context, 20, save = false) }
            }) { Text(if (isRunning) "..." else "NNAPI") }
        }

        if (isRunning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        if (!stressRunning) {
            Button(
                enabled = canRun,
                onClick = {
                    stressRunning = true
                    stressActive = true
                    stressPoints = emptyList()
                    throttleWarning = null
                    stressCostPer1000 = null
                    scope.launch {
                        val bytes = loadModelBytes()
                        ModelBenchmark.runStressTest(
                            bytes, telemetry,
                            durationSeconds = 60,
                            isActive = { stressActive }
                        ) { point ->
                            val prevPoint = stressPoints.lastOrNull()
                            stressPoints = stressPoints + point
                            if (prevPoint != null) {
                                val thermalRose = thermalRank(point.thermalStatus) > thermalRank(prevPoint.thermalStatus)
                                val latencyJumped = point.avgLatencyMs > prevPoint.avgLatencyMs * 1.2
                                if (thermalRose && latencyJumped) {
                                    throttleWarning = "⚠️ Throttling detected around ${point.elapsedSeconds}s — " +
                                            "thermal state rose to ${point.thermalStatus} while latency jumped."
                                }
                            }
                        }
                        stressRunning = false
                        if (stressPoints.size >= 2) {
                            val totalInferences = stressPoints.size * 5
                            val batteryDrop = stressPoints.first().batteryPercent - stressPoints.last().batteryPercent
                            stressCostPer1000 = if (batteryDrop > 0) {
                                (batteryDrop.toDouble() / totalInferences) * 1000
                            } else null
                        }
                    }
                }
            ) { Text("Run 60s stress test") }
        } else {
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                onClick = { stressActive = false }
            ) { Text("Stop stress test (${stressPoints.size}s so far)") }
        }

        throttleWarning?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        if (stressPoints.isNotEmpty()) {
            Text("Latency over time under sustained load:", style = MaterialTheme.typography.labelMedium)
            LatencyChart(stressPoints)
            val first = stressPoints.first()
            val last = stressPoints.last()
            Text(
                "Battery: ${first.batteryPercent}% → ${last.batteryPercent}%   " +
                        "Thermal: ${first.thermalStatus} → ${last.thermalStatus}",
                style = MaterialTheme.typography.bodySmall
            )
            stressCostPer1000?.let {
                Text(
                    "Estimated cost: %.3f%% battery per 1,000 inferences".format(it),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        HorizontalDivider()

        best?.let { winner ->
            val runnerUp = results.filter { it.backendUsed != winner.backendUsed }.minByOrNull { it.avgLatencyMs }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(colorForBackend(winner.backendUsed), shape = CircleShape)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Recommendation", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(BestPick.explain(winner, runnerUp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (results.size >= 2) {
            Text("Latency comparison:", style = MaterialTheme.typography.labelMedium)
            BarChart(results.take(6).reversed())
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val report = buildReport(results)
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("NPU Bench Suite report", report))
            }) { Text("Copy report") }

            Button(onClick = {
                val report = buildReport(results)
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                context.startActivity(Intent.createChooser(sendIntent, "Share report"))
            }) { Text("Share") }

            Button(onClick = { showClearConfirm = true }) { Text("Clear saved results") }
        }

        if (showClearConfirm) {
            AlertDialog(
                onDismissRequest = { showClearConfirm = false },
                title = { Text("Clear all results?") },
                text = { Text("This deletes every saved benchmark run. This can't be undone.") },
                confirmButton = {
                    TextButton(onClick = {
                        ResultsStore.clearResults(context)
                        results = emptyList()
                        showClearConfirm = false
                    }) { Text("Clear") }
                },
                dismissButton = {
                    TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
                }
            )
        }

        if (results.isNotEmpty()) {
            Text("Filter:", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = backendFilter == null,
                    onClick = { backendFilter = null },
                    label = { Text("All") }
                )
                Backend.values().forEach { b ->
                    if (results.any { it.backendUsed == b }) {
                        FilterChip(
                            selected = backendFilter == b,
                            onClick = { backendFilter = if (backendFilter == b) null else b },
                            label = { Text(b.name) }
                        )
                    }
                }
            }
        }

        Text("Results (newest first):", style = MaterialTheme.typography.titleMedium)

        if (results.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Run your first benchmark above to see results here.",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val dateFormat = remember { SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()) }
            filteredResults.forEach { r ->
                val (badgeText, badgeColor) = confidenceBadge(r)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .background(colorForBackend(r.backendUsed), shape = CircleShape)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(r.backendLabel, style = MaterialTheme.typography.titleSmall)
                        }
                        Text(badgeText, style = MaterialTheme.typography.labelSmall, color = badgeColor)
                        Text(
                            "Avg %.2f ms  ·  median %.2f  ·  p95 %.2f  ·  jitter ±%.2f".format(
                                r.avgLatencyMs, r.medianLatencyMs, r.p95LatencyMs, r.stdDevMs
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "min %.2f / max %.2f ms  ·  %d iterations".format(
                                r.minLatencyMs, r.maxLatencyMs, r.iterations
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text("Battery: ${r.telemetryBefore.batteryPercent}% → ${r.telemetryAfter.batteryPercent}%")
                        Text("Thermal: ${r.telemetryBefore.thermalStatus} → ${r.telemetryAfter.thermalStatus}")
                        Text(dateFormat.format(Date(r.timestamp)), style = MaterialTheme.typography.labelSmall)
                        if (r.opSupportNote.isNotBlank()) {
                            Text(
                                r.opSupportNote,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        Text(r.note, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun BarChart(results: List<BenchmarkResult>) {
    val maxLatency = results.maxOf { it.avgLatencyMs }.toFloat().coerceAtLeast(1f)
    Canvas(modifier = Modifier.fillMaxWidth().height(140.dp)) {
        val barWidth = size.width / (results.size * 1.5f)
        results.forEachIndexed { index, r ->
            val barHeight = (r.avgLatencyMs.toFloat() / maxLatency) * size.height * 0.85f
            val x = index * (barWidth * 1.5f) + barWidth * 0.25f
            drawRect(
                color = colorForBackend(r.backendUsed),
                topLeft = Offset(x, size.height - barHeight),
                size = androidx.compose.ui.geometry.Size(barWidth, barHeight)
            )
        }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        results.forEach { r -> Text(r.backendUsed.name, style = MaterialTheme.typography.labelSmall) }
    }
}

@Composable
fun LatencyChart(points: List<StressPoint>) {
    if (points.size < 2) return
    val maxLatency = points.maxOf { it.avgLatencyMs }.toFloat().coerceAtLeast(1f)
    Canvas(modifier = Modifier.fillMaxWidth().height(120.dp)) {
        val stepX = size.width / (points.size - 1)
        for (i in 0 until points.size - 1) {
            val y1 = size.height - (points[i].avgLatencyMs.toFloat() / maxLatency) * size.height
            val y2 = size.height - (points[i + 1].avgLatencyMs.toFloat() / maxLatency) * size.height
            drawLine(
                color = Color(0xFF7C4DFF),
                start = Offset(i * stepX, y1),
                end = Offset((i + 1) * stepX, y2),
                strokeWidth = 4f
            )
        }
    }
}

fun buildReport(results: List<BenchmarkResult>): String {
    if (results.isEmpty()) return "NPU Bench Suite — no results yet."
    val sb = StringBuilder("NPU Bench Suite — Results Report\n\n")
    generateVerdict(results)?.let { sb.append("Verdict: $it\n\n") }
    results.forEach { r ->
        sb.append("Backend: ${r.backendLabel}\n")
        sb.append(
            "Avg %.2f ms (median %.2f, p95 %.2f, min %.2f, max %.2f, jitter ±%.2f)\n".format(
                r.avgLatencyMs, r.medianLatencyMs, r.p95LatencyMs, r.minLatencyMs, r.maxLatencyMs, r.stdDevMs
            )
        )
        sb.append("Battery: ${r.telemetryBefore.batteryPercent}%% -> ${r.telemetryAfter.batteryPercent}%%\n")
        if (r.opSupportNote.isNotBlank()) sb.append("${r.opSupportNote}\n")
        sb.append("${r.note}\n\n")
    }
    return sb.toString()
}