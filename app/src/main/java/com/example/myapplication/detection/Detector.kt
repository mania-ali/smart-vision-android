package com.example.myapplication.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate

class Detector(context: Context) {
    private val interpreter: Interpreter
    private val labels: List<String>
    private val inputSize: Int
    private var channelsFirst = false
    private var gpuDelegate: GpuDelegate? = null

    init {
        val model = loadModel(context, "yolov8n.tflite")
        interpreter = Interpreter(model, Interpreter.Options().apply { setNumThreads(6) })
        labels = context.assets.open("labels.txt").bufferedReader()
            .readLines().map { it.trim() }.filter { it.isNotEmpty() }
        val inShape = interpreter.getInputTensor(0).shape()
        channelsFirst = inShape[1] == 3
        inputSize = if (channelsFirst) inShape[2] else inShape[1]
    }

    private fun buildInterpreter(model: MappedByteBuffer): Interpreter {
        val compat = CompatibilityList()
        return if (compat.isDelegateSupportedOnThisDevice) {
            try {
                val delegate = GpuDelegate(compat.bestOptionsForThisDevice)
                gpuDelegate = delegate
                val gpuInterpreter = Interpreter(model, Interpreter.Options().addDelegate(delegate))
                Log.d("SVA_FPS", "Using GPU")
                gpuInterpreter
            } catch (e: Exception) {
                Log.d("SVA_FPS", "GPU failed, using CPU: ${e.message}")
                gpuDelegate?.close(); gpuDelegate = null
                Interpreter(model, Interpreter.Options().setNumThreads(6))
            }
        } else {
            Log.d("SVA_FPS", "GPU not supported, using CPU")
            Interpreter(model, Interpreter.Options().setNumThreads(6))
        }
    }

    fun close() {
        interpreter.close()
        gpuDelegate?.close()
        gpuDelegate = null
    }

    private fun loadModel(context: Context, name: String): MappedByteBuffer {
        val fd = context.assets.openFd(name)
        FileInputStream(fd.fileDescriptor).use { stream ->
            return stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    fun detect(bitmap: Bitmap, threshold: Float = 0.45f): List<Detection> {
        // Letterbox: keep the shape, pad the rest with grey (like YOLO training)
        val scale = minOf(inputSize.toFloat() / bitmap.width, inputSize.toFloat() / bitmap.height)
        val newW = (bitmap.width * scale).toInt()
        val newH = (bitmap.height * scale).toInt()
        val padX = (inputSize - newW) / 2f
        val padY = (inputSize - newH) / 2f

        val resized = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        Canvas(resized).apply {
            drawColor(Color.rgb(114, 114, 114))
            drawBitmap(Bitmap.createScaledBitmap(bitmap, newW, newH, true), padX, padY, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val input = ByteBuffer.allocateDirect(4 * inputSize * inputSize * 3)
            .order(ByteOrder.nativeOrder())
        val pixels = IntArray(inputSize * inputSize)
        resized.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        if (channelsFirst) {
            for (p in pixels) input.putFloat(((p shr 16) and 0xFF) / 255f)
            for (p in pixels) input.putFloat(((p shr 8) and 0xFF) / 255f)
            for (p in pixels) input.putFloat((p and 0xFF) / 255f)
        } else {
            for (p in pixels) {
                input.putFloat(((p shr 16) and 0xFF) / 255f)
                input.putFloat(((p shr 8) and 0xFF) / 255f)
                input.putFloat((p and 0xFF) / 255f)
            }
        }
        input.rewind()

        val shape = interpreter.getOutputTensor(0).shape()
        val output = Array(1) { Array(shape[1]) { FloatArray(shape[2]) } }
        interpreter.run(input, output)

        val transposed = shape[1] > shape[2]
        val numBoxes = if (transposed) shape[1] else shape[2]
        val numChannels = if (transposed) shape[2] else shape[1]
        fun v(c: Int, i: Int) = if (transposed) output[0][i][c] else output[0][c][i]

        val results = mutableListOf<Detection>()
        for (i in 0 until numBoxes) {
            var best = 0f
            var bestClass = -1
            for (c in 4 until numChannels) {
                val s = v(c, i)
                if (s > best) { best = s; bestClass = c - 4 }
            }
            if (best < threshold || bestClass < 0) continue

            var cx = v(0, i); var cy = v(1, i); var w = v(2, i); var h = v(3, i)
            // Convert to model pixels if the model gave 0..1 values
            if (cx <= 1.5f) {
                cx *= inputSize; cy *= inputSize; w *= inputSize; h *= inputSize
            }
// Remove the padding and scale back to the original image, as 0..1 values
            val left = ((cx - w / 2) - padX) / newW
            val top = ((cy - h / 2) - padY) / newH
            val right = ((cx + w / 2) - padX) / newW
            val bottom = ((cy + h / 2) - padY) / newH
            val box = RectF(left.coerceIn(0f, 1f), top.coerceIn(0f, 1f), right.coerceIn(0f, 1f), bottom.coerceIn(0f, 1f))
            val label = labels.getOrElse(bestClass) { "object" }
            results.add(Detection(box, label, best))
        }
        return nms(results)
    }

    private fun nms(dets: List<Detection>, iouThreshold: Float = 0.5f): List<Detection> {
        val sorted = dets.sortedByDescending { it.score }.toMutableList()
        val kept = mutableListOf<Detection>()
        while (sorted.isNotEmpty()) {
            val top = sorted.removeAt(0)
            kept.add(top)
            sorted.removeAll { it.label == top.label && iou(it.box, top.box) > iouThreshold }
        }
        return kept
    }

    private fun iou(a: RectF, b: RectF): Float {
        val left = maxOf(a.left, b.left); val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right); val bottom = minOf(a.bottom, b.bottom)
        val inter = maxOf(0f, right - left) * maxOf(0f, bottom - top)
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }
}