package com.example.srdashcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max

/**
 * SSD MobileNet v1 (COCO, 量化版) TFLite 检测器。
 * 模型文件 detect.tflite 与 labelmap.txt 由 CI 构建时下载放入 assets，不进仓库。
 * 加载失败时 [loadError] 有值，调用方提示用户，其余功能不受影响。
 */
class Detector(context: Context) {

    private var interpreter: Interpreter? = null
    private var labels: List<String> = emptyList()
    val loadError: String?

    private val inputSize = 300

    init {
        var err: String? = null
        try {
            val model = loadModelFile(context, "detect.tflite")
            interpreter = Interpreter(model, Interpreter.Options().setNumThreads(4))
            labels = try {
                context.assets.open("labelmap.txt").bufferedReader().readLines()
            } catch (e: Exception) {
                emptyList()
            }
        } catch (e: Exception) {
            err = e.message ?: e.javaClass.simpleName
            interpreter = null
        }
        loadError = err
    }

    val isReady: Boolean get() = interpreter != null

    fun close() {
        interpreter?.close()
        interpreter = null
    }

    private fun loadModelFile(context: Context, name: String): ByteBuffer {
        val fd = context.assets.openFd(name)
        FileInputStream(fd.fileDescriptor).use { input ->
            val channel = input.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    /** 对一帧 Bitmap 做检测，返回关心的交通目标（已按置信度过滤）。后台线程调用。 */
    fun detect(bitmap: Bitmap): List<Detection> {
        val itp = interpreter ?: return emptyList()
        val scaled = Bitmap.createScaledBitmap(bitmap, inputSize, inputSize, true)
        val input = bitmapToInput(scaled, itp)
        if (scaled !== bitmap) scaled.recycle()

        // SSD 输出：locations[1][10][4] / classes[1][10] / scores[1][10] / count[1]
        val locations = Array(1) { Array(10) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(10) }
        val scores = Array(1) { FloatArray(10) }
        val count = FloatArray(1)
        val outputs = mapOf<Int, Any>(
            0 to locations, 1 to classes, 2 to scores, 3 to count
        )
        try {
            itp.runForMultipleInputsOutputs(arrayOf(input), outputs)
        } catch (e: Exception) {
            return emptyList()
        }

        val result = mutableListOf<Detection>()
        val n = count[0].toInt().coerceIn(0, 10)
        for (i in 0 until n) {
            val score = scores[0][i]
            if (score < 0.45f) continue
            val classIdx = classes[0][i].toInt()
            val labelEn = labels.getOrNull(classIdx) ?: FALLBACK_LABELS[classIdx] ?: continue
            val labelZh = ZH_LABELS[labelEn] ?: continue // 只关心交通相关类别
            val loc = locations[0][i] // top, left, bottom, right（归一化）
            val box = RectF(
                loc[1].coerceIn(0f, 1f),
                loc[0].coerceIn(0f, 1f),
                loc[3].coerceIn(0f, 1f),
                loc[2].coerceIn(0f, 1f)
            )
            if (box.width() <= 0f || box.height() <= 0f) continue
            result += Detection(
                label = labelZh,
                labelEn = labelEn,
                confidence = score,
                box = box,
                distanceM = estimateDistanceM(labelEn, box)
            )
        }
        return result.sortedByDescending { it.confidence }
    }

    private fun bitmapToInput(bitmap: Bitmap, itp: Interpreter): ByteBuffer {
        val tensor = itp.getInputTensor(0)
        val quantized = tensor.dataType() == DataType.UINT8
        val bytesPerPixel = if (quantized) 3 else 12
        val buffer = ByteBuffer.allocateDirect(inputSize * inputSize * bytesPerPixel)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(inputSize * inputSize)
        bitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (quantized) {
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

    /**
     * 按目标在画面中的高度粗略估算距离：框越高越近。
     * 单摄像头无深度信息，仅供 SR 显示参考，不能用于驾驶判断。
     */
    private fun estimateDistanceM(labelEn: String, box: RectF): Float {
        val typicalHeightM = when (labelEn) {
            "person" -> 1.7f
            "bicycle", "motorcycle" -> 1.4f
            "car" -> 1.5f
            "bus", "truck" -> 3.0f
            "traffic light" -> 0.9f
            else -> 1.5f
        }
        // 经验系数：框高占比 0.5 约对应 6m（小汽车），按真实高度缩放
        val h = max(box.height(), 0.02f)
        val d = typicalHeightM * 2.0f / h
        return d.coerceIn(2f, 80f)
    }

    companion object {
        private val ZH_LABELS = mapOf(
            "person" to "行人",
            "bicycle" to "自行车",
            "car" to "汽车",
            "motorcycle" to "摩托车",
            "bus" to "公交车",
            "truck" to "货车",
            "traffic light" to "交通灯",
            "stop sign" to "停车标志"
        )

        // labelmap.txt 缺失时的兜底（COCO SSD MobileNet labelmap 顺序）
        private val FALLBACK_LABELS = mapOf(
            1 to "person", 2 to "bicycle", 3 to "car", 4 to "motorcycle",
            6 to "bus", 8 to "truck", 10 to "traffic light", 13 to "stop sign"
        )
    }
}
