package com.hackathon.npubench

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.measureNanoTime

data class LivePrediction(val label: String, val confidence: Float)
data class LiveInferenceResult(
    val predictions: List<LivePrediction>,
    val latencyMs: Double,
    val backend: Backend
)

/**
 * Runs a single TFLite model against live camera frames, on a chosen backend.
 * Kept separate from ModelBenchmark since this is real-time inference, not
 * a controlled timing loop — different job, different tuning needs.
 */
class LiveClassifier(
    context: Context,
    modelBytes: ByteArray,
    backend: Backend
) {
    private val labels: List<String> = try {
        context.assets.open("labels.txt").bufferedReader().readLines()
    } catch (e: Exception) {
        emptyList()
    }

    private var delegate: org.tensorflow.lite.Delegate? = null
    private val interpreter: Interpreter
    private val inputWidth: Int
    private val inputHeight: Int
    private val isQuantized: Boolean
    val backendUsed: Backend

    init {
        val buffer = ByteBuffer.allocateDirect(modelBytes.size).apply {
            order(ByteOrder.nativeOrder())
            put(modelBytes)
            rewind()
        }
        val options = Interpreter.Options().apply { setNumThreads(4) }
        var actualBackend = backend
        try {
            when (backend) {
                Backend.GPU -> { delegate = GpuDelegate(); options.addDelegate(delegate) }
                Backend.NNAPI -> { delegate = NnApiDelegate(); options.addDelegate(delegate) }
                else -> {}
            }
            interpreter = Interpreter(buffer, options)
        } catch (e: Exception) {
            // Backend unavailable — fall back to plain CPU rather than crash the camera screen.
            delegate = null
            actualBackend = Backend.CPU
            interpreter = Interpreter(buffer, Interpreter.Options().apply { setNumThreads(4) })
        }
        backendUsed = actualBackend

        val inputTensor = interpreter.getInputTensor(0)
        val shape = inputTensor.shape() // [1, height, width, channels]
        inputHeight = shape[1]
        inputWidth = shape[2]
        isQuantized = inputTensor.dataType() == DataType.UINT8
    }

    fun close() {
        interpreter.close()
        when (delegate) {
            is GpuDelegate -> (delegate as GpuDelegate).close()
            is NnApiDelegate -> (delegate as NnApiDelegate).close()
            else -> {}
        }
    }

    /** Converts a YUV camera frame to a Bitmap. Works regardless of CameraX version. */
    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer
        val ySize = yBuffer.remaining()
        val uSize = uBuffer.remaining()
        val vSize = vBuffer.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuffer.get(nv21, 0, ySize)
        vBuffer.get(nv21, ySize, vSize)
        uBuffer.get(nv21, ySize + vSize, uSize)

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 80, out)
        val bytes = out.toByteArray()
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

        val matrix = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun bitmapToInputBuffer(bitmap: Bitmap): ByteBuffer {
        val resized = Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)
        val bytesPerPixel = if (isQuantized) 1 else 4
        val buffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * bytesPerPixel)
            .apply { order(ByteOrder.nativeOrder()) }

        val pixels = IntArray(inputWidth * inputHeight)
        resized.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            if (isQuantized) {
                buffer.put(r.toByte()); buffer.put(g.toByte()); buffer.put(b.toByte())
            } else {
                buffer.putFloat((r - 127.5f) / 127.5f)
                buffer.putFloat((g - 127.5f) / 127.5f)
                buffer.putFloat((b - 127.5f) / 127.5f)
            }
        }
        buffer.rewind()
        return buffer
    }

    /** Runs one frame through the model. Call this off the main thread. */
    fun classify(image: ImageProxy): LiveInferenceResult {
        val bitmap = imageProxyToBitmap(image)
        val inputBuffer = bitmapToInputBuffer(bitmap)

        val outputTensor = interpreter.getOutputTensor(0)
        val outputSize = outputTensor.shape().last()

        val predictions: List<LivePrediction>
        val latency = measureNanoTime {
            if (isQuantized) {
                val output = Array(1) { ByteArray(outputSize) }
                interpreter.run(inputBuffer, output)
                predictions = topPredictions(output[0].map { (it.toInt() and 0xFF) / 255f }, outputSize)
            } else {
                val output = Array(1) { FloatArray(outputSize) }
                interpreter.run(inputBuffer, output)
                predictions = topPredictions(output[0].toList(), outputSize)
            }
        } / 1_000_000.0

        return LiveInferenceResult(predictions, latency, backendUsed)
    }

    private fun topPredictions(scores: List<Float>, outputSize: Int): List<LivePrediction> {
        val labelOffset = if (outputSize == labels.size + 1) 1 else 0
        return scores.withIndex()
            .sortedByDescending { it.value }
            .take(3)
            .map { (index, score) ->
                val labelIndex = index - labelOffset
                val name = labels.getOrNull(labelIndex) ?: "Class #$index"
                LivePrediction(name, score)
            }
    }
}