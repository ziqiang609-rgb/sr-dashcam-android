package com.example.srdashcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * SR 俯视图（小鹏 SR 风格渲染）：深蓝渐变地面、本车黑色俯视轿车、
 * 周边检测车辆白色俯视轿车、行人标记、车道线（白实线+黄双线）、柔和阴影。
 * 数据为真实检测结果：横向位置由检测框中心估算，纵向由估算距离映射
 * （对数压缩，远处不挤）。只改渲染，不改检测数据。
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

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 220, 235, 255); textSize = 28f
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 190, 215, 245); textSize = 23f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        drawGround(canvas, w, h)

        val cx = w / 2f
        val egoY = h * 0.84f
        val laneHalf = min(w * 0.17f, 96f)

        drawLaneLines(canvas, w, h, cx, laneHalf)
        drawDistanceHints(canvas, w, h, egoY)

        // 检测目标（远的先画，近的后画，避免遮挡关系反了）
        for (det in detections.sortedByDescending { it.distanceM }) {
            val boxCx = (det.box.left + det.box.right) / 2f // 0..1
            val x = cx + (boxCx - 0.5f) * laneHalf * 5.4f
            val y = egoY - distToPx(det.distanceM, h)
            // 远小近大，贴近真实俯视比例
            val scale = (1.15f - (det.distanceM.coerceIn(0f, 60f) / 60f) * 0.45f)
            when (det.labelEn) {
                "person" -> drawPedestrian(canvas, x, y, scale, det.risk)
                "bicycle", "motorcycle" -> drawTwoWheeler(canvas, x, y, scale, det.risk)
                "traffic light", "stop sign" -> drawSign(canvas, x, y, scale, det.labelEn)
                else -> drawCar(
                    canvas, x, y,
                    carW = 54f * scale, carH = 118f * scale,
                    body = Color.rgb(242, 245, 248),
                    bodyDark = Color.rgb(196, 205, 214),
                    glass = Color.rgb(150, 160, 170),
                    risk = det.risk
                )
            }
            val label = "${det.label} ${det.distanceM.toInt()}m"
            val labelW = smallTextPaint.measureText(label)
            canvas.drawText(
                label,
                (x - labelW / 2).coerceIn(4f, w - labelW - 4f),
                y - 66f * scale,
                smallTextPaint
            )
        }

        // 本车：黑色俯视轿车
        drawCar(
            canvas, cx, egoY,
            carW = 62f, carH = 136f,
            body = Color.rgb(28, 30, 34),
            bodyDark = Color.rgb(8, 9, 11),
            glass = Color.rgb(5, 6, 8),
            risk = 0, ego = true
        )

        if (detections.isEmpty()) {
            val t = "SR · 未检测到目标"
            canvas.drawText(t, cx - textPaint.measureText(t) / 2, 46f, textPaint)
        }
    }

    /** 深蓝渐变地面 + 中心柔光，营造小鹏 SR 的蓝色场。 */
    private fun drawGround(canvas: Canvas, w: Float, h: Float) {
        fill.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.rgb(24, 64, 168),
                Color.rgb(18, 52, 150),
                Color.rgb(13, 40, 128)
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = RadialGradient(
            w / 2f, h * 0.62f, maxOf(w, h) * 0.75f,
            intArrayOf(Color.argb(70, 90, 150, 255), Color.argb(0, 90, 150, 255)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
    }

    /** 车道线：本车道白实线、相邻车道白线、对向黄双线（轻微透视收拢）。 */
    private fun drawLaneLines(canvas: Canvas, w: Float, h: Float, cx: Float, laneHalf: Float) {
        val topY = h * 0.03f
        fun laneX(offset: Float, y: Float): Float {
            val t = (h - y) / h // 底部 0，顶部 1
            return cx + offset * (1f - t * 0.55f)
        }
        // 本车道两侧白实线
        stroke.color = Color.argb(215, 245, 248, 255)
        stroke.strokeWidth = 4f
        for (off in listOf(-laneHalf, laneHalf)) {
            canvas.drawLine(laneX(off, h), h, laneX(off, topY), topY, stroke)
        }
        // 相邻车道外侧白线（稍淡）
        stroke.color = Color.argb(130, 230, 238, 250)
        stroke.strokeWidth = 3f
        for (off in listOf(-laneHalf * 3f, laneHalf * 3f)) {
            canvas.drawLine(laneX(off, h), h, laneX(off, topY), topY, stroke)
        }
        // 对向车道黄双线（左侧）
        stroke.color = Color.rgb(245, 180, 30)
        stroke.strokeWidth = 4f
        for (off in listOf(-laneHalf * 3.35f, -laneHalf * 3.62f)) {
            canvas.drawLine(laneX(off, h), h, laneX(off, topY), topY, stroke)
        }
    }

    /** 距离提示线（淡，不抢画面）。 */
    private fun drawDistanceHints(canvas: Canvas, w: Float, h: Float, egoY: Float) {
        stroke.color = Color.argb(45, 190, 220, 255)
        stroke.strokeWidth = 2f
        for (d in listOf(10f, 20f, 35f, 50f)) {
            val y = egoY - distToPx(d, h)
            canvas.drawLine(w * 0.05f, y, w * 0.95f, y, stroke)
            canvas.drawText("${d.toInt()}m", w * 0.06f, y - 6f, smallTextPaint)
        }
    }

    /**
     * 俯视轿车造型：圆角车身渐变、深色玻璃顶（前挡+车顶+后挡一体）、
     * 四轮、车灯、柔和阴影。risk>0 时车身外发黄/红光晕提醒。
     */
    private fun drawCar(
        canvas: Canvas, cx: Float, cy: Float,
        carW: Float, carH: Float,
        body: Int, bodyDark: Int, glass: Int,
        risk: Int, ego: Boolean = false
    ) {
        val left = cx - carW / 2
        val top = cy - carH / 2
        val right = cx + carW / 2
        val bottom = cy + carH / 2
        val radius = carW * 0.34f

        // 风险光晕
        if (risk > 0) {
            val glow = if (risk == 2) Color.argb(90, 255, 70, 55) else Color.argb(80, 255, 190, 40)
            fill.shader = RadialGradient(
                cx, cy, carH * 0.72f,
                intArrayOf(glow, Color.argb(0, 255, 190, 40)),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, carH * 0.72f, fill)
            fill.shader = null
        }

        // 柔和阴影
        fill.color = Color.argb(85, 4, 12, 40)
        canvas.drawRoundRect(
            RectF(left + 4f, top + 10f, right + 4f, bottom + 12f), radius, radius, fill
        )

        // 四轮
        fill.color = Color.rgb(18, 19, 22)
        val wheelW = carW * 0.13f
        val wheelH = carH * 0.15f
        for (wx in listOf(left - wheelW * 0.35f, right - wheelW * 0.65f)) {
            for (wy in listOf(top + carH * 0.13f, bottom - carH * 0.13f - wheelH)) {
                canvas.drawRoundRect(RectF(wx, wy, wx + wheelW, wy + wheelH), 4f, 4f, fill)
            }
        }

        // 车身（纵向渐变立体感）
        fill.shader = LinearGradient(
            left, top, right, bottom,
            intArrayOf(body, bodyDark),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(RectF(left, top, right, bottom), radius, radius, fill)
        fill.shader = null

        // 车身边缘高光
        stroke.color = if (ego) Color.argb(120, 200, 215, 235) else Color.argb(90, 120, 135, 155)
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(RectF(left, top, right, bottom), radius, radius, stroke)

        // 玻璃顶：前挡风 + 车顶 + 后挡风一体深色
        val glassLeft = left + carW * 0.13f
        val glassRight = right - carW * 0.13f
        val glassTop = top + carH * 0.20f
        val glassBottom = bottom - carH * 0.17f
        val glassPath = Path().apply {
            moveTo(glassLeft + carW * 0.10f, glassTop)
            lineTo(glassRight - carW * 0.10f, glassTop)
            quadraticTo(glassRight, glassTop + carH * 0.05f, glassRight, glassTop + carH * 0.16f)
            lineTo(glassRight, glassBottom - carH * 0.10f)
            quadraticTo(glassRight, glassBottom, glassRight - carW * 0.10f, glassBottom)
            lineTo(glassLeft + carW * 0.10f, glassBottom)
            quadraticTo(glassLeft, glassBottom, glassLeft, glassBottom - carH * 0.10f)
            lineTo(glassLeft, glassTop + carH * 0.16f)
            quadraticTo(glassLeft, glassTop + carH * 0.05f, glassLeft + carW * 0.10f, glassTop)
            close()
        }
        fill.color = glass
        canvas.drawPath(glassPath, fill)
        // 玻璃反光
        fill.color = Color.argb(if (ego) 55 else 70, 210, 230, 250)
        canvas.drawRoundRect(
            RectF(glassLeft + 4f, glassTop + 6f, glassLeft + carW * 0.30f, glassBottom - 10f),
            8f, 8f, fill
        )

        // 前大灯 / 尾灯
        fill.color = Color.argb(235, 235, 245, 255)
        val lightW = carW * 0.20f
        canvas.drawRoundRect(RectF(left + 5f, top + 3f, left + 5f + lightW, top + 10f), 4f, 4f, fill)
        canvas.drawRoundRect(RectF(right - 5f - lightW, top + 3f, right - 5f, top + 10f), 4f, 4f, fill)
        fill.color = Color.argb(220, 230, 60, 55)
        canvas.drawRoundRect(RectF(left + 5f, bottom - 10f, left + 5f + lightW, bottom - 3f), 4f, 4f, fill)
        canvas.drawRoundRect(RectF(right - 5f - lightW, bottom - 10f, right - 5f, bottom - 3f), 4f, 4f, fill)

        // 后视镜
        fill.color = bodyDark
        canvas.drawRoundRect(
            RectF(left - carW * 0.10f, top + carH * 0.24f, left + 2f, top + carH * 0.30f), 4f, 4f, fill
        )
        canvas.drawRoundRect(
            RectF(right - 2f, top + carH * 0.24f, right + carW * 0.10f, top + carH * 0.30f), 4f, 4f, fill
        )
    }

    /** 行人小标记：圆点头 + 身体，带阴影与风险色环。 */
    private fun drawPedestrian(canvas: Canvas, x: Float, y: Float, scale: Float, risk: Int) {
        fill.color = Color.argb(85, 4, 12, 40)
        canvas.drawOval(RectF(x - 14f * scale, y + 16f * scale, x + 16f * scale, y + 30f * scale), fill)
        if (risk > 0) {
            stroke.color = if (risk == 2) Color.rgb(255, 80, 65) else Color.rgb(255, 195, 50)
            stroke.strokeWidth = 3f
            canvas.drawCircle(x, y, 26f * scale, stroke)
        }
        fill.color = Color.rgb(245, 247, 250)
        canvas.drawCircle(x, y - 14f * scale, 10f * scale, fill) // 头
        canvas.drawRoundRect(
            RectF(x - 9f * scale, y - 4f * scale, x + 9f * scale, y + 24f * scale),
            8f * scale, 8f * scale, fill
        ) // 身体
    }

    /** 两轮车标记：细长车身 + 骑行者点。 */
    private fun drawTwoWheeler(canvas: Canvas, x: Float, y: Float, scale: Float, risk: Int) {
        fill.color = Color.argb(85, 4, 12, 40)
        canvas.drawRoundRect(
            RectF(x - 8f * scale, y - 34f * scale, x + 12f * scale, y + 40f * scale),
            8f * scale, 8f * scale, fill
        )
        if (risk > 0) {
            stroke.color = if (risk == 2) Color.rgb(255, 80, 65) else Color.rgb(255, 195, 50)
            stroke.strokeWidth = 3f
            canvas.drawCircle(x, y, 30f * scale, stroke)
        }
        fill.color = Color.rgb(238, 242, 246)
        canvas.drawRoundRect(
            RectF(x - 7f * scale, y - 38f * scale, x + 7f * scale, y + 38f * scale),
            7f * scale, 7f * scale, fill
        )
        fill.color = Color.rgb(120, 132, 145)
        canvas.drawCircle(x, y - 4f * scale, 9f * scale, fill)
    }

    /** 交通灯/停车标志小标记。 */
    private fun drawSign(canvas: Canvas, x: Float, y: Float, scale: Float, labelEn: String) {
        fill.color = Color.argb(85, 4, 12, 40)
        canvas.drawOval(RectF(x - 12f * scale, y + 14f * scale, x + 14f * scale, y + 26f * scale), fill)
        if (labelEn == "traffic light") {
            fill.color = Color.rgb(30, 32, 36)
            canvas.drawRoundRect(
                RectF(x - 10f * scale, y - 30f * scale, x + 10f * scale, y + 16f * scale),
                6f * scale, 6f * scale, fill
            )
            fill.color = Color.rgb(255, 80, 65)
            canvas.drawCircle(x, y - 18f * scale, 5f * scale, fill)
            fill.color = Color.rgb(255, 195, 50)
            canvas.drawCircle(x, y - 4f * scale, 5f * scale, fill)
            fill.color = Color.rgb(70, 220, 130)
            canvas.drawCircle(x, y + 10f * scale, 5f * scale, fill)
        } else {
            fill.color = Color.rgb(215, 45, 45)
            canvas.drawCircle(x, y - 8f * scale, 16f * scale, fill)
            stroke.color = Color.WHITE
            stroke.strokeWidth = 3f
            canvas.drawCircle(x, y - 8f * scale, 16f * scale, stroke)
        }
    }

    /** 距离→像素（对数压缩：近处展开、远处收拢）。 */
    private fun distToPx(distanceM: Float, viewH: Float): Float {
        val maxD = 60f
        val ratio = (kotlin.math.ln(1f + distanceM.coerceIn(0f, maxD)) /
            kotlin.math.ln(1f + maxD))
        return ratio * viewH * 0.74f
    }
}
