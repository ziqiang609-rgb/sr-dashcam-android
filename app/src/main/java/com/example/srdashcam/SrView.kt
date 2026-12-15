package com.example.srdashcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * SR 俯视图：本车、车道参考线、距离圈，以及真实检测目标的相对位置。
 * 目标横向位置由检测框中心估算，纵向由估算距离映射（对数压缩，远处不挤）。
 */
class SrView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    var detections: List<Detection> = emptyList()
        set(value) {
            field = value
            postInvalidate()
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(11, 15, 20) }
    private val lanePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 120, 180, 255); strokeWidth = 3f; style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(50, 160, 200, 255); strokeWidth = 2f; style = Paint.Style.STROKE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(200, 220, 240); textSize = 30f
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 180, 205, 230); textSize = 24f
    }
    private val carPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(64, 156, 255) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val cx = w / 2f
        val egoY = h * 0.86f
        val laneHalf = min(w * 0.16f, 90f)

        // 距离圈（10/20/35/50m）
        for (d in listOf(10f, 20f, 35f, 50f)) {
            val y = egoY - distToPx(d, h)
            canvas.drawLine(w * 0.06f, y, w * 0.94f, y, ringPaint)
            canvas.drawText("${d.toInt()}m", w * 0.07f, y - 6f, smallTextPaint)
        }

        // 车道参考线（透视收拢）
        canvas.drawLine(cx - laneHalf, h, cx - laneHalf * 0.35f, h * 0.05f, lanePaint)
        canvas.drawLine(cx + laneHalf, h, cx + laneHalf * 0.35f, h * 0.05f, lanePaint)
        canvas.drawLine(cx - laneHalf * 2.6f, h, cx - laneHalf * 1.05f, h * 0.05f, lanePaint)
        canvas.drawLine(cx + laneHalf * 2.6f, h, cx + laneHalf * 1.05f, h * 0.05f, lanePaint)

        // 检测目标
        for (det in detections) {
            val boxCx = (det.box.left + det.box.right) / 2f // 0..1
            // 横向：画面中心=本车道中心，偏移按车道宽放大
            val x = cx + (boxCx - 0.5f) * laneHalf * 5.2f
            val y = egoY - distToPx(det.distanceM, h)
            val color = when (det.risk) {
                2 -> Color.rgb(255, 70, 60)
                1 -> Color.rgb(255, 190, 40)
                else -> Color.rgb(90, 220, 140)
            }
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
            val tw = 34f; val th = 52f
            canvas.drawRoundRect(RectF(x - tw / 2, y - th / 2, x + tw / 2, y + th / 2), 8f, 8f, p)
            val label = "${det.label} ${det.distanceM.toInt()}m"
            val labelW = textPaint.measureText(label)
            canvas.drawText(label, (x - labelW / 2).coerceIn(4f, w - labelW - 4f), y - th / 2 - 8f, textPaint)
        }

        // 本车
        val ew = 52f; val eh = 92f
        canvas.drawRoundRect(
            RectF(cx - ew / 2, egoY - eh / 2, cx + ew / 2, egoY + eh / 2), 12f, 12f, carPaint
        )
        val windshield = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 200, 235, 255) }
        canvas.drawRoundRect(
            RectF(cx - ew / 2 + 7, egoY - eh / 2 + 16, cx + ew / 2 - 7, egoY - eh / 2 + 38),
            6f, 6f, windshield
        )

        if (detections.isEmpty()) {
            val t = "SR · 未检测到目标"
            canvas.drawText(t, cx - textPaint.measureText(t) / 2, 44f, textPaint)
        }
    }

    /** 距离→像素（对数压缩：近处展开、远处收拢）。 */
    private fun distToPx(distanceM: Float, viewH: Float): Float {
        val maxD = 60f
        val ratio = (kotlin.math.ln(1f + distanceM.coerceIn(0f, maxD)) /
            kotlin.math.ln(1f + maxD))
        return ratio * viewH * 0.78f
    }
}
