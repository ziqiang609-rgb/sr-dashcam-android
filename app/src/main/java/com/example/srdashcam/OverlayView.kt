package com.example.srdashcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** 叠加在摄像头预览上的检测框层。坐标为归一化，按预览裁剪方式近似对齐。 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    var detections: List<Detection> = emptyList()
        set(value) {
            field = value
            postInvalidate()
        }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 34f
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
            val label = "${det.label} ${(det.confidence * 100).toInt()}% · 约${det.distanceM.toInt()}m"
            val ty = (rect.top - 10f).coerceAtLeast(38f)
            canvas.drawText(label, rect.left.coerceAtLeast(4f), ty, textPaint)
        }
    }
}
