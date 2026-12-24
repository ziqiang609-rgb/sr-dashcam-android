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
import kotlin.math.pow
import kotlin.math.sin

/**
 * openpilot 风格感知轨迹带（竖屏全屏背景，2.2）：
 * 浅紫渐变底、中间蓝色行驶轨迹带向远处（地平线）收窄、白虚线车道线、
 * 轨迹带上自车（近处）与检测到的前车/行人等目标（按估算距离落在带上）。
 *
 * 只显示感知结果，不控制车辆：轨迹带只是本车道位置示意，
 * 不是规划路径，也没有横向/纵向控制。数据为真实检测结果：
 * 横向位置由检测框中心估算，纵向由单目估算距离映射（对数压缩）。
 * 没检测到目标时轨迹带上只有自车，不填充模拟目标。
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

    /** GPS 车速 km/h，null=无定位（轨迹带静止，不编造速度）。 */
    @Volatile
    var speedKmh: Float? = null
        set(value) {
            field = value
            postInvalidate()
        }

    /** 前车过近预警等级：0 无，1 黄色预警，2 红色警告（红闪边框）。 */
    @Volatile
    var alertLevel: Int = 0
        set(value) {
            if (field != value) {
                field = value
                postInvalidate()
            }
        }

    /** 最近前车估算距离（米），null=无前车。横幅文案由 MainActivity 显示。 */
    @Volatile
    var alertDistanceM: Float? = null

    // 动感动画状态（仅 UI 线程 onDraw 内推进）
    private var scrollPx = 0f          // 地面/车道线滚动累计像素
    private var wheelAngleDeg = 0f     // 本车车轮转角
    private var displaySpeedKmh = 0f   // 平滑后的显示车速，避免 GPS 跳变
    private var lastFrameAtMs = 0L

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(38, 48, 72); textSize = dp(11f)
        setShadowLayer(dp(3f), 0f, 0f, Color.argb(200, 255, 255, 255))
    }
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 60, 72, 100); textSize = dp(11f)
    }

    // 轨迹带几何（onDraw 内按当前尺寸计算）
    private var horizonY = 0f
    private var egoY = 0f
    private var laneHalfBottom = 0f
    private var laneHalfTop = 0f

    /** 某 y 处的轨迹带半宽：地平线处窄、自车处宽（透视收窄）。 */
    private fun laneHalfAt(y: Float): Float {
        val span = (egoY - horizonY).coerceAtLeast(1f)
        val t = ((y - horizonY) / span).coerceIn(0f, 1.6f)
        return laneHalfTop + (laneHalfBottom - laneHalfTop) * t.pow(1.25f)
    }

    /** 某 y 处的透视缩放：远处小、近处大。 */
    private fun perspScaleAt(y: Float): Float {
        val span = (egoY - horizonY).coerceAtLeast(1f)
        val t = ((y - horizonY) / span).coerceIn(0f, 1f)
        return 0.20f + 0.80f * t.pow(1.1f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        // ---- 动感推进：GPS 车速>0 时车道线/箭头向下滚、本车浮动、车轮转；静止停 ----
        val nowMs = System.currentTimeMillis()
        val dtSec = if (lastFrameAtMs == 0L) 0f
            else ((nowMs - lastFrameAtMs).coerceIn(0L, 100L)) / 1000f
        lastFrameAtMs = nowMs
        val targetSpeed = (speedKmh ?: 0f).coerceAtLeast(0f)
        // 平滑趋近真实车速（约 0.5s 时间常数），起步/停车不突跳
        displaySpeedKmh += (targetSpeed - displaySpeedKmh) * min(1f, dtSec * 2.5f)
        if (displaySpeedKmh < 0.3f && targetSpeed < 0.3f) displaySpeedKmh = 0f
        val speedMs = displaySpeedKmh / 3.6f
        // 滚动速度与车速成正比（封顶防眩晕）；无 GPS 速度时不滚
        scrollPx += speedMs * dtSec * h * 0.055f
        wheelAngleDeg = (wheelAngleDeg + speedMs * dtSec * 140f) % 360f
        val moving = displaySpeedKmh > 0.5f
        // 本车轻微浮动：幅度随车速略增，频率约 2Hz
        val bobAmp = if (moving) min(dp(3.5f), dp(1f) + displaySpeedKmh * dp(0.04f)) else 0f
        val egoBob = sin(nowMs / 1000.0 * 12.6).toFloat() * bobAmp

        horizonY = h * 0.335f
        egoY = h * 0.76f
        laneHalfBottom = w * 0.185f
        laneHalfTop = w * 0.022f
        val cx = w / 2f

        drawGround(canvas, w, h)
        drawRoad(canvas, w, h, cx)
        drawPathBand(canvas, w, h, cx)
        drawLaneDashes(canvas, w, h, cx)
        drawPathArrows(canvas, h, cx)

        // 检测目标（远的先画，近的后画，避免遮挡关系反了）
        for (det in detections.sortedByDescending { it.distanceM }) {
            val boxCx = (det.box.left + det.box.right) / 2f // 0..1
            val y = egoY - distToPx(det.distanceM)
            // 横向偏移随透视收窄：远处目标向轨迹带中心靠拢
            val x = cx + (boxCx - 0.5f) * laneHalfAt(y) * 5.4f
            val persp = perspScaleAt(y)
            when (det.labelEn) {
                "person" -> drawPedestrian(canvas, x, y, persp * density, det.risk)
                "bicycle", "motorcycle" -> drawTwoWheeler(canvas, x, y, persp * density, det.risk)
                "traffic light", "stop sign" -> drawSign(canvas, x, y, persp * density, det.labelEn)
                else -> {
                    val carW = w * 0.16f * persp
                    drawCar(
                        canvas, x, y,
                        carW = carW, carH = carW * 2.05f,
                        body = Color.rgb(248, 250, 252),
                        bodyDark = Color.rgb(203, 212, 222),
                        glass = Color.rgb(120, 135, 152),
                        risk = det.risk
                    )
                }
            }
            // 标签：类别 + 估算距离（远处小目标不标，避免糊成一团；风险目标必标）
            if (persp > 0.34f || det.risk > 0) {
                val label = "${det.label} 估算${det.distanceM.toInt()}m"
                val labelW = labelPaint.measureText(label)
                canvas.drawText(
                    label,
                    (x - labelW / 2).coerceIn(dp(4f), w - labelW - dp(4f)),
                    y - w * 0.16f * persp * 1.18f,
                    labelPaint
                )
            }
        }

        // 本车：深色俯视轿车，落在轨迹带近处（行驶时轻微浮动 + 车轮转动）
        val egoCarW = w * 0.165f
        drawCar(
            canvas, cx, egoY + egoBob,
            carW = egoCarW, carH = egoCarW * 2.05f,
            body = Color.rgb(34, 38, 46),
            bodyDark = Color.rgb(12, 14, 18),
            glass = Color.rgb(8, 10, 14),
            risk = 0, ego = true, wheelAngleDeg = wheelAngleDeg
        )

        // 距离来源注明（单目估算），放在底部按钮上方左侧
        val note = "距离为单目估算 · 仅感知显示，不控制车辆"
        canvas.drawText(note, dp(14f), h - dp(126f), notePaint)

        // 红色警告：全屏红闪边框（约 2.5Hz）
        if (alertLevel == 2) {
            val phase = (nowMs % 400L) / 400f
            stroke.color = Color.argb(if (phase < 0.5f) 230 else 60, 255, 60, 45)
            stroke.strokeWidth = dp(5f)
            canvas.drawRect(dp(3f), dp(3f), w - dp(3f), h - dp(3f), stroke)
        }

        // 行驶中或红闪时持续刷新动画帧（约 30fps）；静止且无警告时停，省电
        if (moving || alertLevel == 2) {
            postInvalidateDelayed(33L)
        } else {
            lastFrameAtMs = 0L
        }
    }

    /** 浅紫渐变底（openpilot 参考图色调）：上浅下略深。 */
    private fun drawGround(canvas: Canvas, w: Float, h: Float) {
        fill.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.rgb(233, 226, 244),
                Color.rgb(216, 214, 240),
                Color.rgb(188, 199, 232)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
    }

    /** 路面梯形：比底色深一档的蓝灰，从地平线向底部展开。 */
    private fun drawRoad(canvas: Canvas, w: Float, h: Float, cx: Float) {
        val topHalf = w * 0.10f
        val bottomHalf = w * 0.62f
        val road = Path().apply {
            moveTo(cx - topHalf, horizonY)
            lineTo(cx + topHalf, horizonY)
            lineTo(cx + bottomHalf, h)
            lineTo(cx - bottomHalf, h)
            close()
        }
        fill.shader = LinearGradient(
            0f, horizonY, 0f, h,
            intArrayOf(Color.argb(120, 150, 165, 205), Color.argb(185, 122, 142, 192)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawPath(road, fill)
        fill.shader = null
    }

    /** 蓝色行驶轨迹带：本车道示意带，向地平线收窄；白边线勾勒。 */
    private fun drawPathBand(canvas: Canvas, w: Float, h: Float, cx: Float) {
        val band = Path().apply {
            moveTo(cx - laneHalfAt(horizonY), horizonY)
            lineTo(cx + laneHalfAt(horizonY), horizonY)
            lineTo(cx + laneHalfAt(h), h)
            lineTo(cx - laneHalfAt(h), h)
            close()
        }
        fill.shader = LinearGradient(
            0f, horizonY, 0f, h,
            intArrayOf(Color.rgb(96, 170, 255), Color.rgb(38, 118, 246)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawPath(band, fill)
        fill.shader = null
        // 轨迹带两侧白边线
        stroke.color = Color.argb(220, 255, 255, 255)
        stroke.strokeWidth = dp(2f)
        canvas.drawLine(cx - laneHalfAt(horizonY), horizonY, cx - laneHalfAt(h), h, stroke)
        canvas.drawLine(cx + laneHalfAt(horizonY), horizonY, cx + laneHalfAt(h), h, stroke)
    }

    /**
     * 相邻车道白虚线 + 路面横纹，随 GPS 车速向下滚动（2.1 动感保留）；
     * 静止/无定位时 scrollPx 不变，画面静止。
     */
    private fun drawLaneDashes(canvas: Canvas, w: Float, h: Float, cx: Float) {
        val dashLen = h * 0.045f
        val period = h * 0.105f
        val offset = scrollPx % period
        stroke.color = Color.argb(200, 255, 255, 255)
        stroke.strokeWidth = dp(2.5f)
        for (side in listOf(-2f, 2f)) {
            var y = horizonY - period + offset
            while (y < h) {
                val y1 = y.coerceAtLeast(horizonY)
                val y2 = (y + dashLen).coerceAtMost(h)
                if (y2 > y1) {
                    canvas.drawLine(
                        cx + side * laneHalfAt(y1), y1,
                        cx + side * laneHalfAt(y2), y2, stroke
                    )
                }
                y += period
            }
        }
        // 路面横向细纹（接缝感），随滚动下移
        val rowPeriod = h * 0.16f
        val rowOffset = scrollPx % rowPeriod
        var ry = horizonY - rowPeriod + rowOffset
        while (ry < h) {
            if (ry >= horizonY) {
                val t = ((ry - horizonY) / (h - horizonY)).coerceIn(0f, 1f)
                stroke.color = Color.argb((16 + t * 34).toInt(), 70, 90, 140)
                stroke.strokeWidth = dp(1f)
                val half = w * (0.10f + t * 0.52f)
                canvas.drawLine(cx - half, ry, cx + half, ry, stroke)
            }
            ry += rowPeriod
        }
    }

    /** 轨迹带上的白色前进箭头，随滚动下移；大小随透视缩放。 */
    private fun drawPathArrows(canvas: Canvas, h: Float, cx: Float) {
        val period = h * 0.17f
        val offset = scrollPx % period
        fill.color = Color.argb(215, 255, 255, 255)
        var y = horizonY - period + offset
        while (y < egoY - h * 0.04f) {
            if (y > horizonY + h * 0.02f) {
                val s = perspScaleAt(y)
                val aw = laneHalfAt(y) * 0.42f          // 箭头半宽
                val ah = dp(26f) * s                    // 箭头高
                val shaftHalf = aw * 0.36f
                val arrow = Path().apply {
                    moveTo(cx, y - ah / 2)
                    lineTo(cx + aw, y + ah * 0.08f)
                    lineTo(cx + shaftHalf, y + ah * 0.08f)
                    lineTo(cx + shaftHalf, y + ah / 2)
                    lineTo(cx - shaftHalf, y + ah / 2)
                    lineTo(cx - shaftHalf, y + ah * 0.08f)
                    lineTo(cx - aw, y + ah * 0.08f)
                    close()
                }
                canvas.drawPath(arrow, fill)
            }
            y += period
        }
    }

    /**
     * 俯视轿车造型：圆角车身渐变、深色玻璃顶、四轮、车灯、柔和阴影。
     * risk>0 时车身外发黄/红光晕提醒。
     */
    private fun drawCar(
        canvas: Canvas, cx: Float, cy: Float,
        carW: Float, carH: Float,
        body: Int, bodyDark: Int, glass: Int,
        risk: Int, ego: Boolean = false, wheelAngleDeg: Float = 0f
    ) {
        val left = cx - carW / 2
        val top = cy - carH / 2
        val right = cx + carW / 2
        val bottom = cy + carH / 2
        val radius = carW * 0.34f

        // 风险光晕
        if (risk > 0) {
            val glow = if (risk == 2) Color.argb(110, 255, 70, 55) else Color.argb(100, 255, 190, 40)
            fill.shader = RadialGradient(
                cx, cy, carH * 0.72f,
                intArrayOf(glow, Color.argb(0, 255, 190, 40)),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, carH * 0.72f, fill)
            fill.shader = null
        }

        // 柔和阴影
        fill.color = Color.argb(70, 40, 55, 100)
        canvas.drawRoundRect(
            RectF(left + dp(2f), top + dp(5f), right + dp(2f), bottom + dp(6f)), radius, radius, fill
        )

        // 四轮（本车行驶时轮面亮纹随转角滚动，营造转动感）
        fill.color = Color.rgb(22, 24, 28)
        val wheelW = carW * 0.13f
        val wheelH = carH * 0.15f
        for (wx in listOf(left - wheelW * 0.35f, right - wheelW * 0.65f)) {
            for (wy in listOf(top + carH * 0.13f, bottom - carH * 0.13f - wheelH)) {
                canvas.drawRoundRect(RectF(wx, wy, wx + wheelW, wy + wheelH), dp(2f), dp(2f), fill)
                if (ego) {
                    // 轮胎横纹：相位随转角在轮高内循环下移
                    val phase = ((wheelAngleDeg % 60f) / 60f) * wheelH
                    fill.color = Color.argb(150, 170, 185, 205)
                    for (k in -1..1) {
                        val ty = wy + ((phase + k * wheelH / 3f) % wheelH)
                        canvas.drawRect(wx + 1f, ty, wx + wheelW - 1f, ty + dp(1.2f), fill)
                    }
                    fill.color = Color.rgb(22, 24, 28)
                }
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

        // 车身边缘（浅底上白车靠描边区分）
        stroke.color = if (ego) Color.argb(140, 200, 215, 235) else Color.argb(150, 110, 128, 152)
        stroke.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(RectF(left, top, right, bottom), radius, radius, stroke)

        // 玻璃顶：前挡风 + 车顶 + 后挡风一体深色
        val glassLeft = left + carW * 0.13f
        val glassRight = right - carW * 0.13f
        val glassTop = top + carH * 0.20f
        val glassBottom = bottom - carH * 0.17f
        val glassPath = Path().apply {
            moveTo(glassLeft + carW * 0.10f, glassTop)
            lineTo(glassRight - carW * 0.10f, glassTop)
            quadTo(glassRight, glassTop + carH * 0.05f, glassRight, glassTop + carH * 0.16f)
            lineTo(glassRight, glassBottom - carH * 0.10f)
            quadTo(glassRight, glassBottom, glassRight - carW * 0.10f, glassBottom)
            lineTo(glassLeft + carW * 0.10f, glassBottom)
            quadTo(glassLeft, glassBottom, glassLeft, glassBottom - carH * 0.10f)
            lineTo(glassLeft, glassTop + carH * 0.16f)
            quadTo(glassLeft, glassTop + carH * 0.05f, glassLeft + carW * 0.10f, glassTop)
            close()
        }
        fill.color = glass
        canvas.drawPath(glassPath, fill)
        // 玻璃反光
        fill.color = Color.argb(if (ego) 55 else 70, 210, 230, 250)
        canvas.drawRoundRect(
            RectF(glassLeft + dp(2f), glassTop + dp(3f), glassLeft + carW * 0.30f, glassBottom - dp(5f)),
            dp(4f), dp(4f), fill
        )

        // 前大灯 / 尾灯
        fill.color = Color.argb(235, 235, 245, 255)
        val lightW = carW * 0.20f
        canvas.drawRoundRect(
            RectF(left + dp(2.5f), top + dp(1.5f), left + dp(2.5f) + lightW, top + dp(5f)),
            dp(2f), dp(2f), fill
        )
        canvas.drawRoundRect(
            RectF(right - dp(2.5f) - lightW, top + dp(1.5f), right - dp(2.5f), top + dp(5f)),
            dp(2f), dp(2f), fill
        )
        fill.color = Color.argb(220, 230, 60, 55)
        canvas.drawRoundRect(
            RectF(left + dp(2.5f), bottom - dp(5f), left + dp(2.5f) + lightW, bottom - dp(1.5f)),
            dp(2f), dp(2f), fill
        )
        canvas.drawRoundRect(
            RectF(right - dp(2.5f) - lightW, bottom - dp(5f), right - dp(2.5f), bottom - dp(1.5f)),
            dp(2f), dp(2f), fill
        )

        // 后视镜
        fill.color = bodyDark
        canvas.drawRoundRect(
            RectF(left - carW * 0.10f, top + carH * 0.24f, left + dp(1f), top + carH * 0.30f),
            dp(2f), dp(2f), fill
        )
        canvas.drawRoundRect(
            RectF(right - dp(1f), top + carH * 0.24f, right + carW * 0.10f, top + carH * 0.30f),
            dp(2f), dp(2f), fill
        )
    }

    /** 行人小标记：圆点头 + 身体，带阴影与风险色环（scale 已含密度）。 */
    private fun drawPedestrian(canvas: Canvas, x: Float, y: Float, scale: Float, risk: Int) {
        fill.color = Color.argb(70, 40, 55, 100)
        canvas.drawOval(RectF(x - 7f * scale, y + 8f * scale, x + 8f * scale, y + 15f * scale), fill)
        if (risk > 0) {
            stroke.color = if (risk == 2) Color.rgb(255, 80, 65) else Color.rgb(255, 170, 30)
            stroke.strokeWidth = 1.6f * scale
            canvas.drawCircle(x, y, 13f * scale, stroke)
        }
        fill.color = Color.rgb(250, 251, 253)
        canvas.drawCircle(x, y - 7f * scale, 5f * scale, fill) // 头
        stroke.color = Color.argb(150, 110, 128, 152)
        stroke.strokeWidth = 1f * scale
        canvas.drawCircle(x, y - 7f * scale, 5f * scale, stroke)
        fill.color = Color.rgb(250, 251, 253)
        canvas.drawRoundRect(
            RectF(x - 4.5f * scale, y - 2f * scale, x + 4.5f * scale, y + 12f * scale),
            4f * scale, 4f * scale, fill
        ) // 身体
        canvas.drawRoundRect(
            RectF(x - 4.5f * scale, y - 2f * scale, x + 4.5f * scale, y + 12f * scale),
            4f * scale, 4f * scale, stroke
        )
    }

    /** 两轮车标记：细长车身 + 骑行者点（scale 已含密度）。 */
    private fun drawTwoWheeler(canvas: Canvas, x: Float, y: Float, scale: Float, risk: Int) {
        fill.color = Color.argb(70, 40, 55, 100)
        canvas.drawRoundRect(
            RectF(x - 4f * scale, y - 17f * scale, x + 6f * scale, y + 20f * scale),
            4f * scale, 4f * scale, fill
        )
        if (risk > 0) {
            stroke.color = if (risk == 2) Color.rgb(255, 80, 65) else Color.rgb(255, 170, 30)
            stroke.strokeWidth = 1.6f * scale
            canvas.drawCircle(x, y, 15f * scale, stroke)
        }
        fill.color = Color.rgb(242, 245, 249)
        canvas.drawRoundRect(
            RectF(x - 3.5f * scale, y - 19f * scale, x + 3.5f * scale, y + 19f * scale),
            3.5f * scale, 3.5f * scale, fill
        )
        stroke.color = Color.argb(150, 110, 128, 152)
        stroke.strokeWidth = 1f * scale
        canvas.drawRoundRect(
            RectF(x - 3.5f * scale, y - 19f * scale, x + 3.5f * scale, y + 19f * scale),
            3.5f * scale, 3.5f * scale, stroke
        )
        fill.color = Color.rgb(110, 124, 140)
        canvas.drawCircle(x, y - 2f * scale, 4.5f * scale, fill)
    }

    /** 交通灯/停车标志小标记（scale 已含密度）。 */
    private fun drawSign(canvas: Canvas, x: Float, y: Float, scale: Float, labelEn: String) {
        fill.color = Color.argb(70, 40, 55, 100)
        canvas.drawOval(RectF(x - 6f * scale, y + 7f * scale, x + 7f * scale, y + 13f * scale), fill)
        if (labelEn == "traffic light") {
            fill.color = Color.rgb(34, 37, 42)
            canvas.drawRoundRect(
                RectF(x - 5f * scale, y - 15f * scale, x + 5f * scale, y + 8f * scale),
                3f * scale, 3f * scale, fill
            )
            fill.color = Color.rgb(255, 80, 65)
            canvas.drawCircle(x, y - 9f * scale, 2.5f * scale, fill)
            fill.color = Color.rgb(255, 195, 50)
            canvas.drawCircle(x, y - 2f * scale, 2.5f * scale, fill)
            fill.color = Color.rgb(70, 220, 130)
            canvas.drawCircle(x, y + 5f * scale, 2.5f * scale, fill)
        } else {
            fill.color = Color.rgb(215, 45, 45)
            canvas.drawCircle(x, y - 4f * scale, 8f * scale, fill)
            stroke.color = Color.WHITE
            stroke.strokeWidth = 1.5f * scale
            canvas.drawCircle(x, y - 4f * scale, 8f * scale, stroke)
        }
    }

    /** 距离→像素（对数压缩：近处展开、远处收拢到地平线）。 */
    private fun distToPx(distanceM: Float): Float {
        val maxD = 60f
        val ratio = (kotlin.math.ln(1f + distanceM.coerceIn(0f, maxD)) /
            kotlin.math.ln(1f + maxD))
        return ratio * (egoY - horizonY)
    }
}
