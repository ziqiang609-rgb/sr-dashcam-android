package com.example.srdashcam

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 经典 CV 车道线检测（2.3 新增，无模型）：
 * 降采样到约 160x120 灰度 → 下半画面（y 0.45..1.0）逐行扫描亮色标线边缘
 * （像素显著亮于左右邻域 = 白/黄标线脊）→ 左右两侧分别收集候选点 →
 * 最小二乘直线拟合 x = a*y + b（归一化坐标）+ 一轮离群点剔除重拟合 →
 * 几何校验（斜率方向、车道宽近/远、中心偏移、残差、点数）不过则该侧丢弃。
 *
 * 检不出就返回 null / 单侧为 null，绝不画假线。节流约 250ms；
 * 节流期内返回上一结果，超过 1s 无新结果则返回 null（不留旧线冒充当前）。
 * 后台线程调用（与 Detector.detect 同在分析 executor）。
 */
class LaneDetector {

    private var lastRunAtMs = 0L
    private var lastResult: LaneLines? = null
    private var lastResultAtMs = 0L
    // 时序平滑：两侧都有新结果时与上一帧 EMA，抑制抖动；单侧/丢失不平滑冒充
    private var smoothed: LaneLines? = null

    /** 对一帧直立 Bitmap 检车道线；null = 两侧均未检出。 */
    @Synchronized
    fun detect(bitmap: Bitmap): LaneLines? {
        val now = System.currentTimeMillis()
        if (now - lastRunAtMs < THROTTLE_MS) {
            return if (now - lastResultAtMs <= STALE_MS) lastResult else null
        }
        lastRunAtMs = now
        val result = try {
            detectInternal(bitmap)
        } catch (_: Exception) {
            null
        }
        val out = smooth(result)
        lastResult = out
        lastResultAtMs = now
        return out
    }

    private fun smooth(result: LaneLines?): LaneLines? {
        if (result == null) {
            smoothed = null
            return null
        }
        val prev = smoothed
        val merged = if (prev != null && result.left != null && result.right != null &&
            prev.left != null && prev.right != null
        ) {
            LaneLines(
                left = ema(prev.left, result.left),
                right = ema(prev.right, result.right)
            )
        } else {
            result
        }
        smoothed = merged
        return merged
    }

    private fun ema(prev: LaneLine, cur: LaneLine): LaneLine = LaneLine(
        nearX = prev.nearX * 0.45f + cur.nearX * 0.55f,
        farX = prev.farX * 0.45f + cur.farX * 0.55f,
        confidence = cur.confidence
    )

    private fun detectInternal(bitmap: Bitmap): LaneLines? {
        // 降采样约 160x120（保持宽高比近似，竖屏帧会压扁，x 归一化不受影响）
        val small = Bitmap.createScaledBitmap(bitmap, W, H, true)
        val pixels = IntArray(W * H)
        small.getPixels(pixels, 0, W, 0, 0, W, H)
        if (small !== bitmap) small.recycle()
        val gray = FloatArray(W * H)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        val leftPts = mutableListOf<Point>()
        val rightPts = mutableListOf<Point>()
        val yTop = (H * ROI_TOP).toInt()
        var y = yTop
        while (y < H - 2) {
            // 左右半区各找最强亮脊；搜索窗随行高收窄（远处车道线靠中心）
            val t = (y - yTop).toFloat() / (H - yTop) // 0 远 → 1 近
            val inner = (W * (0.46f - 0.10f * t)).toInt() // 近处允许更靠边
            scanRow(gray, y, xFrom = 4, xTo = inner)?.let { leftPts += it }
            scanRow(gray, y, xFrom = W - inner, xTo = W - 5)?.let { rightPts += it }
            y += ROW_STEP
        }

        var left = fitSide(leftPts, isLeft = true)
        var right = fitSide(rightPts, isLeft = false)

        // 双侧几何校验：车道宽与中心合理，否则丢弃置信度低的一侧（宁缺毋假）
        if (left != null && right != null) {
            val nearW = right.nearX - left.nearX
            val farW = right.farX - left.farX
            val nearCenter = (left.nearX + right.nearX) / 2f
            val ok = nearW in 0.22f..0.95f && farW in 0.04f..0.50f &&
                farW < nearW && nearCenter in 0.28f..0.72f
            if (!ok) {
                if (left.confidence < right.confidence) left = null else right = null
            }
        }
        if (left == null && right == null) return null
        return LaneLines(left, right)
    }

    private data class Point(val xNorm: Float, val yNorm: Float, val strength: Float)

    /**
     * 一行内找最强亮脊：score = gray[x] - max(gray[x-d], gray[x+d])，
     * 标线比路面亮且两侧暗时得分高；低于阈值视为无标线。
     */
    private fun scanRow(gray: FloatArray, y: Int, xFrom: Int, xTo: Int): Point? {
        var bestX = -1
        var bestScore = 0f
        val rowBase = y * W
        var x = xFrom.coerceAtLeast(D)
        val end = xTo.coerceAtMost(W - 1 - D)
        while (x <= end) {
            val c = gray[rowBase + x]
            if (c > MIN_BRIGHT) {
                val side = maxOf(gray[rowBase + x - D], gray[rowBase + x + D])
                val score = c - side
                if (score > bestScore) {
                    bestScore = score
                    bestX = x
                }
            }
            x++
        }
        if (bestX < 0 || bestScore < MIN_EDGE) return null
        return Point(bestX.toFloat() / W, y.toFloat() / H, bestScore)
    }

    /** 单侧拟合 + 几何校验；不过返回 null。 */
    private fun fitSide(points: List<Point>, isLeft: Boolean): LaneLine? {
        if (points.size < MIN_POINTS) return null
        var fit = leastSquares(points) ?: return null
        // 一轮离群剔除：残差 > 0.035（归一化 x）剔掉后重拟合
        val inliers = points.filter { abs(it.xNorm - (fit.first * it.yNorm + fit.second)) <= 0.035f }
        if (inliers.size >= MIN_POINTS && inliers.size < points.size) {
            fit = leastSquares(inliers) ?: return null
        }
        val used = if (inliers.size >= MIN_POINTS) inliers else points
        val (a, b) = fit // x = a*y + b，y 归一化 0..1
        val nearX = a * 1.0f + b
        val farX = a * ROI_TOP + b
        // 斜率方向：左线近端应在远端左侧（a<0），右线相反（a>0）；幅度不能离谱
        if (isLeft && a > -0.05f) return null
        if (!isLeft && a < 0.05f) return null
        if (abs(a) > 1.6f) return null
        // 位置合理：近端在本侧半区附近，远端向中心收拢
        if (isLeft && (nearX !in -0.05f..0.52f || farX !in 0.05f..0.62f)) return null
        if (!isLeft && (nearX !in 0.48f..1.05f || farX !in 0.38f..0.95f)) return null
        // 残差校验
        var sq = 0f
        for (p in used) {
            val r = p.xNorm - (a * p.yNorm + b)
            sq += r * r
        }
        val rms = sqrt(sq / used.size)
        if (rms > 0.030f) return null
        // 纵向覆盖：点不能全挤在几行（疑似横向亮物）
        val ySpan = (used.maxOf { it.yNorm } - used.minOf { it.yNorm })
        if (ySpan < 0.18f) return null

        val avgStrength = used.map { it.strength }.average().toFloat()
        val conf = (
            0.35f * (used.size.toFloat() / MAX_ROWS).coerceIn(0f, 1f) +
                0.35f * (1f - (rms / 0.030f)).coerceIn(0f, 1f) +
                0.30f * (avgStrength / 60f).coerceIn(0f, 1f)
            ).coerceIn(0f, 1f)
        if (conf < 0.25f) return null
        return LaneLine(
            nearX = nearX.coerceIn(0f, 1f),
            farX = farX.coerceIn(0f, 1f),
            confidence = conf
        )
    }

    /** 最小二乘 x = a*y + b；退化返回 null。 */
    private fun leastSquares(points: List<Point>): Pair<Float, Float>? {
        val n = points.size.toFloat()
        var sumY = 0f; var sumX = 0f; var sumYY = 0f; var sumYX = 0f
        for (p in points) {
            sumY += p.yNorm; sumX += p.xNorm
            sumYY += p.yNorm * p.yNorm; sumYX += p.yNorm * p.xNorm
        }
        val denom = n * sumYY - sumY * sumY
        if (abs(denom) < 1e-6f) return null
        val a = (n * sumYX - sumY * sumX) / denom
        val b = (sumX - a * sumY) / n
        return a to b
    }

    companion object {
        private const val W = 160
        private const val H = 120
        private const val ROI_TOP = 0.45f   // 远端 y（归一化），与 LaneLine.farX 对应
        private const val ROW_STEP = 3
        private const val D = 4             // 亮脊两侧比较距离（降采样像素）
        private const val MIN_BRIGHT = 90f  // 标线最低亮度（灰度）
        private const val MIN_EDGE = 16f    // 亮脊最小对比
        private const val MIN_POINTS = 6
        private const val MAX_ROWS = 22f    // ROI 内扫描行数约数，置信度归一用
        private const val THROTTLE_MS = 250L
        private const val STALE_MS = 1000L
    }
}
