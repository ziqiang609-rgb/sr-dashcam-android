package com.example.srdashcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** 叠加在摄像头小窗预览上的检测框层（竖屏直立画面）。坐标为归一化，按预览裁剪方式近似对齐；距离为单目估算并标注。 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    var detections: List<Detection> = emptyList()
        set(value) {
            field = value
            postInvalidate()
        }

    /** 前车过近预警等级：2 时画面边框红闪。 */
    @Volatile
    var alertLevel: Int = 0
        set(value) {
            if (field != value) {
                field = value
                postInvalidate()
            }
        }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 30f
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        for (det in detections) {
            val color = when (det.risk) {
                2 -> Color.rgb(255, 70, 60)
                1 -> Color.rgb(255, 190, 40)
                else -> Color.rgb(90, 220, 140)
            }
            boxPaint.color = color
            val rect = RectF(
                det.box.left * w, det.box.top * h,
                det.box.right * w, det.box.bottom * h
            )
            canvas.drawRect(rect, boxPaint)
            val label = "${det.label} ${(det.confidence * 100).toInt()}% · 估算${det.distanceM.toInt()}m"
            val ty = (rect.top - 10f).coerceAtLeast(38f)
            val labelX = rect.left.coerceIn(4f, (w - textPaint.measureText(label) - 4f).coerceAtLeast(4f))
            canvas.drawText(label, labelX, ty, textPaint)
        }
        // 红色警告：实景画面边框红闪（约 2.5Hz）
        if (alertLevel == 2 && w > 0 && h > 0) {
            val phase = (System.currentTimeMillis() % 400L) / 400f
            boxPaint.color = Color.argb(if (phase < 0.5f) 235 else 60, 255, 60, 45)
            boxPaint.strokeWidth = 12f
            canvas.drawRect(6f, 6f, w - 6f, h - 6f, boxPaint)
            boxPaint.strokeWidth = 5f
            postInvalidateDelayed(66L)
        }
    }
}
