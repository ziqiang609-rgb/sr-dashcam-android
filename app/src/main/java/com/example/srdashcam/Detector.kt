package com.example.srdashcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * 多模型 TFLite 检测器：App 内可切换 4 个识别模型对比效果，切换即时生效不用重启。
 *
 * 1. EfficientDet-Lite2 448（detect.tflite，TFHub metadata 版，自带后处理，最多 25 个）
 * 2. EfficientDet-Lite0 320（efficientdet_lite0.tflite，同上，最多 25 个）
 * 3. SSD MobileNet v1 300（ssd_mobilenet.tflite，自带后处理，最多 10 个）
 * 4. YOLOv8n 640 float32（yolov8n.tflite，无 NMS，原始输出 [1,84,8400]，本地解码+NMS）
 *
 * 类别索引（本地实测确认）：前三个后处理模型输出均为 0-based COCO 90 类表索引
 * （person=0, bicycle=1, car=2, motorcycle=3, bus=5, truck=7, traffic light=9,
 * stop sign=12）。注意 SSD 自带 labelmap.txt 第一行是 "???"，直接按行号取标签会
 * 整体错位一格（汽车被认成自行车），所以这里不用 labelmap 文件，统一硬编码映射。
 * YOLOv8n 是 COCO 80 类序（stop sign=11，其余交通类索引与上面相同）。
 *
 * 模型文件由 CI 构建时下载放入 assets，不进仓库。
 * 加载失败时 [loadError] 有值，调用方提示用户，其余功能不受影响。
 */
class Detector(private val context: Context, initialModelId: String = DEFAULT_MODEL_ID) {

    /** 一个可选识别模型的规格。 */
    data class ModelSpec(
        val id: String,
        val displayName: String,   // 界面短名
        val description: String,   // 选择器里的说明
        val assetName: String,
        val inputSize: Int,
        val isYolo: Boolean,       // true=YOLO 原始输出需解码；false=自带后处理
        val maxDetections: Int     // 后处理模型最多输出个数（YOLO 不用）
    )

    @Volatile var currentModel: ModelSpec = MODELS.firstOrNull { it.id == initialModelId }
        ?: MODELS.first()
        private set

    @Volatile var loadError: String? = null
        private set

    /** 最近一次推理耗时（毫秒，含预处理+解码），界面对比显示用。 */
    @Volatile var lastInferenceMs: Long = 0
        private set

    /** 最近一次过滤后、稳定前的候选数。 */
    @Volatile var lastCandidateCount: Int = 0
        private set

    private var interpreter: Interpreter? = null

    // YOLO 输出缓冲复用，避免每帧分配 84x8400 float
    private val yoloOutput = Array(1) { Array(YOLO_CHANNELS) { FloatArray(YOLO_ANCHORS) } }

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
        loadError = tryLoad(currentModel)
    }

    val isReady: Boolean get() = interpreter != null

    /**
     * 切换模型：先加载新模型，成功才关旧的换上；失败保留旧模型继续用。
     * 返回 null 表示成功，否则是错误信息。后台线程调用（与 detect 同步互斥）。
     */
    @Synchronized
    fun switchModel(modelId: String): String? {
        val spec = MODELS.firstOrNull { it.id == modelId } ?: return "未知模型 $modelId"
        if (spec.id == currentModel.id && interpreter != null) return null
        val newInterpreter = try {
            Interpreter(loadModelFile(spec.assetName), Interpreter.Options().setNumThreads(4))
        } catch (e: Exception) {
            return e.message ?: e.javaClass.simpleName
        }
        interpreter?.close()
        interpreter = newInterpreter
        currentModel = spec
        loadError = null
        tracks.clear() // 换模型后重新积累多帧稳定
        lastInferenceMs = 0
        lastCandidateCount = 0
        return null
    }

    @Synchronized
    fun close() {
        interpreter?.close()
        interpreter = null
    }

    private fun tryLoad(spec: ModelSpec): String? {
        return try {
            interpreter = Interpreter(
                loadModelFile(spec.assetName), Interpreter.Options().setNumThreads(4)
            )
            null
        } catch (e: Exception) {
            interpreter = null
            e.message ?: e.javaClass.simpleName
        }
    }

    private fun loadModelFile(name: String): ByteBuffer {
        val fd = context.assets.openFd(name)
        FileInputStream(fd.fileDescriptor).use { input ->
            val channel = input.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    /** 对一帧 Bitmap 做检测，返回关心的交通目标（已过滤+多帧稳定）。后台线程调用。 */
    @Synchronized
    fun detect(bitmap: Bitmap): List<Detection> {
        val itp = interpreter ?: return emptyList()
        val spec = currentModel
        val startNs = System.nanoTime()
        val raw = try {
            if (spec.isYolo) detectYolo(bitmap, itp, spec)
            else detectPostProcess(bitmap, itp, spec)
        } catch (e: Exception) {
            emptyList()
        }
        val candidates = raw.filter { passesFilters(it) }
        lastCandidateCount = candidates.size
        val result = stabilize(candidates).sortedByDescending { it.confidence }
        lastInferenceMs = (System.nanoTime() - startNs) / 1_000_000
        return result
    }

    // ---------- 自带后处理的模型（EfficientDet-Lite2/Lite0、SSD MobileNet） ----------
    private fun detectPostProcess(
        bitmap: Bitmap, itp: Interpreter, spec: ModelSpec
    ): List<Detection> {
        val scaled = Bitmap.createScaledBitmap(bitmap, spec.inputSize, spec.inputSize, true)
        val input = bitmapToInput(scaled, itp, spec.inputSize, floatScale01 = false)
        if (scaled !== bitmap) scaled.recycle()

        // 后处理输出：locations[1][N][4] / classes[1][N] / scores[1][N] / count[1]
        val n = spec.maxDetections
        val locations = Array(1) { Array(n) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(n) }
        val scores = Array(1) { FloatArray(n) }
        val count = FloatArray(1)
        val outputs = mapOf<Int, Any>(0 to locations, 1 to classes, 2 to scores, 3 to count)
        itp.runForMultipleInputsOutputs(arrayOf(input), outputs)

        val result = mutableListOf<Detection>()
        val total = count[0].toInt().coerceIn(0, n)
        for (i in 0 until total) {
            val labelEn = COCO90_LABELS[classes[0][i].toInt()] ?: continue
            val loc = locations[0][i] // top, left, bottom, right（归一化）
            val box = RectF(
                loc[1].coerceIn(0f, 1f),
                loc[0].coerceIn(0f, 1f),
                loc[3].coerceIn(0f, 1f),
                loc[2].coerceIn(0f, 1f)
            )
            result += makeDetection(labelEn, scores[0][i], box)
        }
        return result
    }

    // ---------- YOLOv8n（原始输出 [1,84,8400]，本地解码 + NMS） ----------
    private fun detectYolo(bitmap: Bitmap, itp: Interpreter, spec: ModelSpec): List<Detection> {
        val size = spec.inputSize // 640
        // letterbox：等比缩放居中，灰边 114，与训练/导出预处理一致
        val scale = min(size.toFloat() / bitmap.width, size.toFloat() / bitmap.height)
        val scaledW = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val scaledH = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val padX = (size - scaledW) / 2
        val padY = (size - scaledH) / 2
        val canvasBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        canvasBitmap.eraseColor(0xFF727272.toInt()) // RGB 114 灰
        val scaled = Bitmap.createScaledBitmap(bitmap, scaledW, scaledH, true)
        Canvas(canvasBitmap).drawBitmap(scaled, padX.toFloat(), padY.toFloat(), null)
        if (scaled !== bitmap) scaled.recycle()
        val input = bitmapToInput(canvasBitmap, itp, size, floatScale01 = true)
        canvasBitmap.recycle()

        itp.run(input, yoloOutput)
        val out = yoloOutput[0] // [84][8400]：cx, cy, w, h（归一化）+ 80 类分数

        val candidates = mutableListOf<Detection>()
        for (a in 0 until YOLO_ANCHORS) {
            // 只看交通相关类别，取其中最高分
            var bestLabel: String? = null
            var bestScore = 0f
            for ((classIdx, labelEn) in COCO80_LABELS) {
                val s = out[4 + classIdx][a]
                if (s > bestScore) {
                    bestScore = s
                    bestLabel = labelEn
                }
            }
            val labelEn = bestLabel ?: continue
            if (bestScore < YOLO_PREFILTER_SCORE) continue
            // letterbox 归一化坐标 → 原图归一化坐标
            val cx = out[0][a] * size
            val cy = out[1][a] * size
            val bw = out[2][a] * size
            val bh = out[3][a] * size
            val box = RectF(
                ((cx - bw / 2f - padX) / scaledW).coerceIn(0f, 1f),
                ((cy - bh / 2f - padY) / scaledH).coerceIn(0f, 1f),
                ((cx + bw / 2f - padX) / scaledW).coerceIn(0f, 1f),
                ((cy + bh / 2f - padY) / scaledH).coerceIn(0f, 1f)
            )
            candidates += makeDetection(labelEn, bestScore, box)
        }
        return nonMaxSuppression(candidates)
    }

    /** 同类别 NMS：按分数从高到低保留，IoU>0.45 的同类框抑制掉。 */
    private fun nonMaxSuppression(candidates: List<Detection>): List<Detection> {
        val sorted = candidates.sortedByDescending { it.confidence }
        val kept = mutableListOf<Detection>()
        for (cand in sorted) {
            if (kept.none { it.labelEn == cand.labelEn && iou(it.box, cand.box) > 0.45f }) {
                kept += cand
            }
            if (kept.size >= 25) break
        }
        return kept
    }

    private fun makeDetection(labelEn: String, score: Float, box: RectF): Detection =
        Detection(
            label = ZH_LABELS.getValue(labelEn),
            labelEn = labelEn,
            confidence = score,
            box = box,
            distanceM = estimateDistanceM(labelEn, box)
        )

    /** 四个模型共用的误识别过滤：置信度 / 超大框 / 宽高比。 */
    private fun passesFilters(det: Detection): Boolean {
        // 分类别置信度阈值：暗光下真目标分数偏低，误报靠大框/宽高比/多帧稳定兜底
        val minScore = when (det.labelEn) {
            "bicycle", "motorcycle", "person" -> 0.45f
            "traffic light", "stop sign" -> 0.45f
            else -> 0.40f // car / bus / truck
        }
        if (det.confidence < minScore) return false
        val w = det.box.width()
        val h = det.box.height()
        if (w <= 0.015f || h <= 0.015f) return false
        // 超大框几乎都是误报（如车内画面被整框识别成自行车）
        if (w > 0.92f || h > 0.92f || w * h > 0.55f) return false
        // 类别宽高比合理性：行人/交通灯偏瘦高，车辆偏宽
        val aspect = w / h
        return when (det.labelEn) {
            "person" -> aspect in 0.15f..1.0f
            "traffic light" -> aspect in 0.2f..1.2f
            "stop sign" -> aspect in 0.6f..1.6f
            "bicycle", "motorcycle" -> aspect in 0.35f..3.2f
            else -> aspect in 0.6f..4.0f // car / bus / truck
        }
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
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        val iw = right - left
        val ih = bottom - top
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    /**
     * Bitmap → 输入 ByteBuffer，含暗光增强。
     * 量化模型（EfficientDet/SSD）uint8 直填；YOLO float32 填 0..1（[floatScale01]）；
     * 其余 float 模型填 -1..1。
     */
    private fun bitmapToInput(
        bitmap: Bitmap, itp: Interpreter, size: Int, floatScale01: Boolean
    ): ByteBuffer {
        val tensor = itp.getInputTensor(0)
        val quantized = tensor.dataType() == DataType.UINT8
        val bytesPerPixel = if (quantized) 3 else 12
        val buffer = ByteBuffer.allocateDirect(size * size * bytesPerPixel)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        // 暗光增强：按整帧平均亮度生成 gamma 查找表（地下车库等场景提亮中暗部），
        // 亮度正常时为恒等表。查表开销可忽略。
        val lut = buildBrightnessLut(pixels)
        for (p in pixels) {
            val r = lut[(p shr 16) and 0xFF]
            val g = lut[(p shr 8) and 0xFF]
            val b = lut[p and 0xFF]
            when {
                quantized -> {
                    buffer.put(r.toByte()); buffer.put(g.toByte()); buffer.put(b.toByte())
                }
                floatScale01 -> {
                    buffer.putFloat(r / 255f)
                    buffer.putFloat(g / 255f)
                    buffer.putFloat(b / 255f)
                }
                else -> {
                    buffer.putFloat((r - 127.5f) / 127.5f)
                    buffer.putFloat((g - 127.5f) / 127.5f)
                    buffer.putFloat((b - 127.5f) / 127.5f)
                }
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
        const val DEFAULT_MODEL_ID = "efficientdet_lite2"

        val MODELS = listOf(
            ModelSpec(
                id = "efficientdet_lite2",
                displayName = "Lite2",
                description = "EfficientDet-Lite2 · 448 · 准，稍慢（默认）",
                assetName = "detect.tflite",
                inputSize = 448, isYolo = false, maxDetections = 25
            ),
            ModelSpec(
                id = "efficientdet_lite0",
                displayName = "Lite0",
                description = "EfficientDet-Lite0 · 320 · 快，精度略低",
                assetName = "efficientdet_lite0.tflite",
                inputSize = 320, isYolo = false, maxDetections = 25
            ),
            ModelSpec(
                id = "ssd_mobilenet",
                displayName = "SSD",
                description = "SSD MobileNet v1 · 300 · 最快最老，误报多",
                assetName = "ssd_mobilenet.tflite",
                inputSize = 300, isYolo = false, maxDetections = 10
            ),
            ModelSpec(
                id = "yolov8n",
                displayName = "YOLOv8n",
                description = "YOLOv8n · 640 · 新模型，小目标强，较吃性能",
                assetName = "yolov8n.tflite",
                inputSize = 640, isYolo = true, maxDetections = 0
            )
        )

        private const val MIN_HITS = 2 // 连续检出帧数达到此值才显示
        private const val YOLO_CHANNELS = 84 // 4 框坐标 + 80 类
        private const val YOLO_ANCHORS = 8400
        private const val YOLO_PREFILTER_SCORE = 0.30f // 解码预筛，正式阈值在共用过滤里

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

        // 后处理模型（EfficientDet/SSD）类别索引：0-based COCO 90 类表，只留交通相关
        private val COCO90_LABELS = mapOf(
            0 to "person", 1 to "bicycle", 2 to "car", 3 to "motorcycle",
            5 to "bus", 7 to "truck", 9 to "traffic light", 12 to "stop sign"
        )

        // YOLOv8n 类别索引：COCO 80 类序，只留交通相关
        private val COCO80_LABELS = mapOf(
            0 to "person", 1 to "bicycle", 2 to "car", 3 to "motorcycle",
            5 to "bus", 7 to "truck", 9 to "traffic light", 11 to "stop sign"
        )
    }
}
