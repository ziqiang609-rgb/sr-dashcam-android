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
 * EfficientDet-Lite2 (COCO, int8 量化版) TFLite 检测器，输入 448x448 uint8，
 * 自带 TFLite_Detection_PostProcess 后处理（locations/classes/scores/count，最多 25 个）。
 * 相比旧 SSD MobileNet v1 300x300，暗光/小目标识别率明显更高。
 * 模型文件 detect.tflite 与 labelmap.txt 由 CI 构建时下载放入 assets，不进仓库。
 * 加载失败时 [loadError] 有值，调用方提示用户，其余功能不受影响。
 */
class Detector(context: Context) {

    private var interpreter: Interpreter? = null
    private var labels: List<String> = emptyList()
    val loadError: String?

    private val inputSize = 448

    // 多帧稳定：同一目标连续多帧检出才显示，滤掉单帧误报
    private class Track(
        val labelEn: String,
        var box: RectF,
        var hits: Int,
        var misses: Int,
        var latest: Detection
    )
    private val tracks = mutableListOf<Track>()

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

        // EfficientDet 后处理输出：locations[1][25][4] / classes[1][25] / scores[1][25] / count[1]
        val locations = Array(1) { Array(MAX_DETECTIONS) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(MAX_DETECTIONS) }
        val scores = Array(1) { FloatArray(MAX_DETECTIONS) }
        val count = FloatArray(1)
        val outputs = mapOf<Int, Any>(
            0 to locations, 1 to classes, 2 to scores, 3 to count
        )
        try {
            itp.runForMultipleInputsOutputs(arrayOf(input), outputs)
        } catch (e: Exception) {
            return emptyList()
        }

        val candidates = mutableListOf<Detection>()
        val n = count[0].toInt().coerceIn(0, MAX_DETECTIONS)
        for (i in 0 until n) {
            val score = scores[0][i]
            val classIdx = classes[0][i].toInt()
            val labelEn = labels.getOrNull(classIdx) ?: FALLBACK_LABELS[classIdx] ?: continue
            val labelZh = ZH_LABELS[labelEn] ?: continue // 只关心交通相关类别
            // 分类别置信度阈值：换强模型后回调，暗光下真目标分数偏低；
            // 误报主要靠大框/宽高比/多帧稳定过滤兜底
            val minScore = when (labelEn) {
                "bicycle", "motorcycle", "person" -> 0.45f
                "traffic light", "stop sign" -> 0.45f
                else -> 0.40f // car / bus / truck
            }
            if (score < minScore) continue
            val loc = locations[0][i] // top, left, bottom, right（归一化）
            val box = RectF(
                loc[1].coerceIn(0f, 1f),
                loc[0].coerceIn(0f, 1f),
                loc[3].coerceIn(0f, 1f),
                loc[2].coerceIn(0f, 1f)
            )
            val w = box.width()
            val h = box.height()
            if (w <= 0.015f || h <= 0.015f) continue
            // 超大框几乎都是误报（如车内画面被整框识别成自行车）
            if (w > 0.92f || h > 0.92f || w * h > 0.55f) continue
            // 类别宽高比合理性：行人/交通灯偏瘦高，车辆偏宽
            val aspect = w / h
            val aspectOk = when (labelEn) {
                "person" -> aspect in 0.15f..1.0f
                "traffic light" -> aspect in 0.2f..1.2f
                "stop sign" -> aspect in 0.6f..1.6f
                "bicycle", "motorcycle" -> aspect in 0.35f..3.2f
                else -> aspect in 0.6f..4.0f // car / bus / truck
            }
            if (!aspectOk) continue
            candidates += Detection(
                label = labelZh,
                labelEn = labelEn,
                confidence = score,
                box = box,
                distanceM = estimateDistanceM(labelEn, box)
            )
        }
        return stabilize(candidates).sortedByDescending { it.confidence }
    }

    /**
     * 多帧稳定过滤：与上一帧同类别、IoU>0.3 的目标算同一目标，
     * 连续检出 [MIN_HITS] 帧才显示；漏检 2 帧后移除。
     */
    @Synchronized
    private fun stabilize(candidates: List<Detection>): List<Detection> {
        val matched = mutableSetOf<Track>()
        for (cand in candidates) {
            val track = tracks
                .filter { it.labelEn == cand.labelEn && it !in matched }
                .maxByOrNull { iou(it.box, cand.box) }
                ?.takeIf { iou(it.box, cand.box) > 0.3f }
            if (track != null) {
                track.box = cand.box
                track.hits += 1
                track.misses = 0
                track.latest = cand
                matched += track
            } else {
                val t = Track(cand.labelEn, cand.box, hits = 1, misses = 0, latest = cand)
                tracks += t
                matched += t
            }
        }
        val iter = tracks.iterator()
        while (iter.hasNext()) {
            val t = iter.next()
            if (t !in matched) {
                t.misses += 1
                t.hits = 0
                if (t.misses >= 2) iter.remove()
            }
        }
        return tracks.filter { it.hits >= MIN_HITS }.map { it.latest }
    }

    private fun iou(a: RectF, b: RectF): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        val iw = right - left
        val ih = bottom - top
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    private fun bitmapToInput(bitmap: Bitmap, itp: Interpreter): ByteBuffer {
        val tensor = itp.getInputTensor(0)
        val quantized = tensor.dataType() == DataType.UINT8
        val bytesPerPixel = if (quantized) 3 else 12
        val buffer = ByteBuffer.allocateDirect(inputSize * inputSize * bytesPerPixel)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(inputSize * inputSize)
        bitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        // 暗光增强：按整帧平均亮度生成 gamma 查找表（地下车库等场景提亮中暗部），
        // 亮度正常时为恒等表。448x448 查表开销可忽略。
        val lut = buildBrightnessLut(pixels)
        for (p in pixels) {
            val r = lut[(p shr 16) and 0xFF]
            val g = lut[(p shr 8) and 0xFF]
            val b = lut[p and 0xFF]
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
     * 暗光增强查找表：抽样算平均亮度，低于 120 时做 gamma 提亮
     * （越暗 gamma 越小、提亮越强，下限 0.55 防过曝发白），并轻微增益。
     */
    private fun buildBrightnessLut(pixels: IntArray): IntArray {
        var sum = 0L
        var count = 0
        var i = 0
        while (i < pixels.size) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            sum += (r * 299 + g * 587 + b * 114) / 1000
            count++
            i += 16 // 每 16 个像素抽样一次，足够估平均亮度
        }
        val avg = if (count > 0) (sum / count).toFloat() else 128f
        val lut = IntArray(256)
        if (avg >= 120f) {
            for (v in 0..255) lut[v] = v
            return lut
        }
        val gamma = (avg / 140f).coerceIn(0.55f, 1.0f).toDouble()
        for (v in 0..255) {
            val lifted = 255.0 * Math.pow(v / 255.0, gamma) * 1.08
            lut[v] = lifted.toInt().coerceIn(0, 255)
        }
        return lut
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
        private const val MIN_HITS = 2 // 连续检出帧数达到此值才显示
        private const val MAX_DETECTIONS = 25 // EfficientDet 后处理最多输出个数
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

        // labelmap.txt 缺失时的兜底（EfficientDet-Lite2 labelmap 顺序，0-based COCO 90 类表）
        private val FALLBACK_LABELS = mapOf(
            0 to "person", 1 to "bicycle", 2 to "car", 3 to "motorcycle",
            5 to "bus", 7 to "truck", 9 to "traffic light", 12 to "stop sign"
        )
    }
}
