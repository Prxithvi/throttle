package com.hackathon.npubench

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlin.system.measureNanoTime

enum class Backend { CPU, GPU, NNAPI, NPU }

data class BenchmarkResult(
    val backendUsed: Backend,
    val backendLabel: String,
    val ranOnRequestedBackend: Boolean,
    val avgLatencyMs: Double,
    val medianLatencyMs: Double,
    val p95LatencyMs: Double,
    val minLatencyMs: Double,
    val maxLatencyMs: Double,
    val stdDevMs: Double,
    val iterations: Int,
    val telemetryBefore: TelemetrySnapshot,
    val telemetryAfter: TelemetrySnapshot,
    val note: String,
    val opSupportNote: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

data class StressPoint(
    val elapsedSeconds: Int,
    val batteryPercent: Int,
    val thermalStatus: String,
    val avgLatencyMs: Double
)

object ModelBenchmark {

    private fun buildBuffer(modelBytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(modelBytes.size).apply {
            order(ByteOrder.nativeOrder())
            put(modelBytes)
            rewind()
        }

    private fun timedRun(interpreter: Interpreter, iterations: Int, warmupRuns: Int = 2): DoubleArray {
        val inputTensor = interpreter.getInputTensor(0)
        val inputBuffer = ByteBuffer.allocateDirect(inputTensor.numBytes())
            .apply { order(ByteOrder.nativeOrder()) }
        val outputTensor = interpreter.getOutputTensor(0)
        val outputBuffer = ByteBuffer.allocateDirect(outputTensor.numBytes())
            .apply { order(ByteOrder.nativeOrder()) }

        repeat(warmupRuns) {
            inputBuffer.rewind(); outputBuffer.rewind()
            interpreter.run(inputBuffer, outputBuffer)
        }

        val timings = DoubleArray(iterations)
        for (i in 0 until iterations) {
            inputBuffer.rewind(); outputBuffer.rewind()
            timings[i] = measureNanoTime { interpreter.run(inputBuffer, outputBuffer) } / 1_000_000.0
        }
        return timings
    }

    private fun DoubleArray.stdDev(): Double {
        val mean = average()
        val variance = sumOf { (it - mean) * (it - mean) } / size
        return sqrt(variance)
    }

    private fun DoubleArray.percentile(p: Double): Double {
        val sorted = this.sorted()
        val index = ((p / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    /** Bare CPU run — used both as the CPU backend itself and as every backend's fallback. */
    private fun runCpuInternal(
        modelBytes: ByteArray,
        telemetry: DeviceTelemetry,
        iterations: Int
    ): BenchmarkResult {
        val before = telemetry.snapshot()
        val options = Interpreter.Options().apply { setNumThreads(4) }
        val interpreter = Interpreter(buildBuffer(modelBytes), options)
        val inputShape = interpreter.getInputTensor(0).shape()
        val timings = try { timedRun(interpreter, iterations) } finally { interpreter.close() }
        val after = telemetry.snapshot()

        return BenchmarkResult(
            backendUsed = Backend.CPU,
            backendLabel = "CPU",
            ranOnRequestedBackend = true,
            avgLatencyMs = timings.average(),
            medianLatencyMs = timings.percentile(50.0),
            p95LatencyMs = timings.percentile(95.0),
            minLatencyMs = timings.min(),
            maxLatencyMs = timings.max(),
            stdDevMs = timings.stdDev(),
            iterations = iterations,
            telemetryBefore = before,
            telemetryAfter = after,
            note = "Baseline CPU run. Input shape used: ${inputShape.joinToString()}"
        )
    }

    /**
     * One shared runner for every accelerated backend. Pass in how to build/close
     * its delegate; this function handles timing, telemetry, graceful CPU
     * fallback, and persistence identically for all of them — so a bug fixed
     * here is fixed everywhere, instead of needing to be fixed 3 times.
     */
    private fun runWithDelegate(
        modelBytes: ByteArray,
        telemetry: DeviceTelemetry,
        context: android.content.Context,
        backend: Backend,
        iterations: Int,
        save: Boolean,
        buildDelegate: () -> Delegate,
        closeDelegate: (Delegate) -> Unit,
        noteOnSuccess: String
    ): BenchmarkResult {
        val before = telemetry.snapshot()
        var delegate: Delegate? = null
        val result = try {
            delegate = buildDelegate()
            val options = Interpreter.Options().apply {
                setNumThreads(4)
                addDelegate(delegate)
            }
            val interpreter = Interpreter(buildBuffer(modelBytes), options)
            val timings = try { timedRun(interpreter, iterations) } finally { interpreter.close() }
            val after = telemetry.snapshot()

            BenchmarkResult(
                backendUsed = backend,
                backendLabel = backend.name,
                ranOnRequestedBackend = true,
                avgLatencyMs = timings.average(),
                medianLatencyMs = timings.percentile(50.0),
                p95LatencyMs = timings.percentile(95.0),
                minLatencyMs = timings.min(),
                maxLatencyMs = timings.max(),
                stdDevMs = timings.stdDev(),
                iterations = iterations,
                telemetryBefore = before,
                telemetryAfter = after,
                note = noteOnSuccess
            )
        } catch (e: Throwable) {
            // Never let a missing accelerator crash the demo — fall back to CPU
            // and record *why*, which feeds straight into your Fallback X-ray story.
            runCpuInternal(modelBytes, telemetry, iterations).copy(
                backendUsed = backend,
                backendLabel = "CPU (${backend.name} unavailable: ${e.message})",
                ranOnRequestedBackend = false,
                telemetryBefore = before
            )
        } finally {
            delegate?.let { closeDelegate(it) }
        }
        if (save) ResultsStore.saveResult(context, result)
        return result
    }

    suspend fun runCpuBenchmark(
        modelBytes: ByteArray,
        telemetry: DeviceTelemetry,
        context: android.content.Context,
        iterations: Int = 20,
        save: Boolean = true
    ): BenchmarkResult = withContext(Dispatchers.Default) {
        val result = runCpuInternal(modelBytes, telemetry, iterations)
        if (save) ResultsStore.saveResult(context, result)
        result
    }

    suspend fun runGpuBenchmark(
        modelBytes: ByteArray,
        telemetry: DeviceTelemetry,
        context: android.content.Context,
        iterations: Int = 20,
        save: Boolean = true
    ): BenchmarkResult = withContext(Dispatchers.Default) {
        runWithDelegate(
            modelBytes, telemetry, context, Backend.GPU, iterations, save,
            buildDelegate = { GpuDelegate() },
            closeDelegate = { (it as GpuDelegate).close() },
            noteOnSuccess = "Ran on GPU delegate."
        )
    }

    suspend fun runNnApiBenchmark(
        modelBytes: ByteArray,
        telemetry: DeviceTelemetry,
        context: android.content.Context,
        iterations: Int = 20,
        save: Boolean = true
    ): BenchmarkResult = withContext(Dispatchers.Default) {
        runWithDelegate(
            modelBytes, telemetry, context, Backend.NNAPI, iterations, save,
            buildDelegate = { NnApiDelegate() },
            closeDelegate = { (it as NnApiDelegate).close() },
            noteOnSuccess = "Ran via Android NNAPI (routes to whatever accelerator the OEM exposes)."
        )
    }

    suspend fun averaged(rounds: Int = 3, singleRun: suspend () -> BenchmarkResult): BenchmarkResult {
        val runs = (1..rounds).map { singleRun() }
        val avgs = DoubleArray(runs.size) { runs[it].avgLatencyMs }
        return runs.first().copy(
            avgLatencyMs = avgs.average(),
            minLatencyMs = runs.minOf { it.minLatencyMs },
            maxLatencyMs = runs.maxOf { it.maxLatencyMs },
            stdDevMs = avgs.stdDev(),
            note = "Averaged over $rounds runs. " + runs.first().note
        )
    }

    /** durationSeconds default kept at 120 to match your existing stress-test button; pass isActive to allow cancel-on-back. */
    suspend fun runStressTest(
        modelBytes: ByteArray,
        telemetry: DeviceTelemetry,
        durationSeconds: Int = 120,
        isActive: () -> Boolean = { true },
        onSample: (StressPoint) -> Unit
    ) = withContext(Dispatchers.Default) {
        val options = Interpreter.Options().apply { setNumThreads(4) }
        val interpreter = Interpreter(buildBuffer(modelBytes), options)
        try {
            val inputTensor = interpreter.getInputTensor(0)
            val inputBuffer = ByteBuffer.allocateDirect(inputTensor.numBytes()).apply { order(ByteOrder.nativeOrder()) }
            val outputTensor = interpreter.getOutputTensor(0)
            val outputBuffer = ByteBuffer.allocateDirect(outputTensor.numBytes()).apply { order(ByteOrder.nativeOrder()) }

            val startTime = System.currentTimeMillis()
            var lastSampleSecond = -1

            while (isActive() && (System.currentTimeMillis() - startTime) / 1000 < durationSeconds) {
                val elapsed = ((System.currentTimeMillis() - startTime) / 1000).toInt()
                val runTimings = mutableListOf<Double>()
                repeat(5) {
                    inputBuffer.rewind(); outputBuffer.rewind()
                    runTimings.add(measureNanoTime { interpreter.run(inputBuffer, outputBuffer) } / 1_000_000.0)
                }
                if (elapsed != lastSampleSecond) {
                    lastSampleSecond = elapsed
                    val snap = telemetry.snapshot()
                    onSample(StressPoint(elapsed, snap.batteryPercent, snap.thermalStatus, runTimings.average()))
                }
            }
        } finally {
            interpreter.close()
        }
    }
}