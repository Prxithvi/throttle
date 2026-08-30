package com.hackathon.npubench

import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.DataType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rule-based "which one should I use" summary. Not real AI — plain logic —
 * but it reads as an intelligent recommendation in a demo, and it's honest
 * about what it's actually doing (which matters if a judge asks).
 */
object Recommendation {
    fun recommend(results: List<BenchmarkResult>): String {
        if (results.isEmpty()) return "Run at least one benchmark to get a recommendation."
        val successful = results.filter { it.ranOnRequestedBackend }
        if (successful.isEmpty()) return "Every backend you tried fell back to CPU — nothing to recommend yet."

        val fastest = successful.minByOrNull { it.avgLatencyMs }!!
        val battery = successful.minByOrNull {
            it.telemetryBefore.batteryPercent - it.telemetryAfter.batteryPercent
        }

        return buildString {
            append("Fastest: ${fastest.backendUsed} at %.2f ms avg. ".format(fastest.avgLatencyMs))
            if (battery != null && battery.backendUsed != fastest.backendUsed) {
                append("${battery.backendUsed} drained less battery over its run — worth it if this runs continuously rather than occasionally.")
            } else {
                append("It also matched or beat the others on battery impact.")
            }
        }
    }
}

/**
 * V1 approximation of "will this model accelerate well." True per-operation
 * fallback visualization needs TFLite's internal flatbuffer schema classes,
 * which aren't in the public Android AAR — that's a real stretch goal, not
 * something to fake. This instead checks a well-documented, real rule of
 * thumb: NPU/HTP delegates need full INT8 quantization to accelerate most
 * layers; FLOAT32 models mostly fall back to CPU/GPU regardless of which
 * delegate you request.
 */
object CompatibilitySignal {
    fun check(modelBytes: ByteArray): String {
        return try {
            val buffer = ByteBuffer.allocateDirect(modelBytes.size).apply {
                order(ByteOrder.nativeOrder())
                put(modelBytes)
                rewind()
            }
            val interpreter = Interpreter(buffer)
            val inputType = interpreter.getInputTensor(0).dataType()
            val outputType = interpreter.getOutputTensor(0).dataType()
            interpreter.close()

            when {
                inputType == DataType.UINT8 || inputType == DataType.INT8 -> {
                    "✅ Fully quantized (${inputType}). Good candidate for real NPU acceleration."
                }
                inputType == DataType.FLOAT32 && outputType == DataType.FLOAT32 -> {
                    "⚠️ FLOAT32 model. Most NPU delegates need INT8 quantization for full " +
                            "acceleration — expect this to mostly run on CPU/GPU regardless of " +
                            "which backend you request. Consider quantizing before deployment."
                }
                else -> "Mixed/unusual tensor types (in=$inputType, out=$outputType) — check manually."
            }
        } catch (e: Exception) {
            "Couldn't inspect model: ${e.message}"
        }
    }
}

object BestPick {
    fun score(result: BenchmarkResult): Double {
        val latencyScore = 1.0 / result.avgLatencyMs
        val batteryDrainPct = (result.telemetryBefore.batteryPercent - result.telemetryAfter.batteryPercent)
            .coerceAtLeast(0)
        val batteryScore = 1.0 / (1.0 + batteryDrainPct)
        val consistencyScore = 1.0 / (1.0 + result.stdDevMs)
        val fallbackPenalty = if (result.ranOnRequestedBackend) 1.0 else 0.5
        return (latencyScore * 0.45 + batteryScore * 0.25 + consistencyScore * 0.15) * fallbackPenalty
    }

    fun pick(results: List<BenchmarkResult>): BenchmarkResult? =
        results.maxByOrNull { score(it) }

    fun explain(winner: BenchmarkResult, runnerUp: BenchmarkResult?): String {
        if (runnerUp == null) return "Best pick: ${winner.backendLabel} — only result so far."
        val pctFaster = ((runnerUp.avgLatencyMs - winner.avgLatencyMs) / runnerUp.avgLatencyMs * 100).toInt()
        return "Best pick: ${winner.backendLabel} — " +
                "$pctFaster% faster than ${runnerUp.backendLabel}, " +
                "jitter ±%.2f ms".format(winner.stdDevMs)
    }
}