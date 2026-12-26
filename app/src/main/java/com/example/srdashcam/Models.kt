package com.example.srdashcam

import android.graphics.RectF

/** 一次真实检测到的目标（归一化坐标 0..1，相对摄像头画面）。 */
data class Detection(
    val label: String,          // 中文类别名
    val labelEn: String,        // 模型原始英文类别
    val confidence: Float,      // 0..1
    val box: RectF,             // left/top/right/bottom 归一化
    val distanceM: Float        // 粗略估算距离（米），仅供参考
) {
    /** 是否大致在本车道内（画面横向中心区域）。 */
    val inOwnLane: Boolean
        get() {
            val cx = (box.left + box.right) / 2f
            return cx in 0.35f..0.65f
        }

    /** 风险等级：0 正常，1 提醒（黄），2 警告（红）。 */
    val risk: Int
        get() = when {
            inOwnLane && distanceM < 8f -> 2
            inOwnLane && distanceM < 18f -> 1
            else -> 0
        }
}

/** 一段录制片段。 */
data class Clip(
    val fileName: String,
    val locked: Boolean,
    val sizeBytes: Long,
    val lastModified: Long
)

/**
 * 一条检出的车道线（归一化 x，相对摄像头画面宽 0..1）。
 * nearX：画面底部（近端，y≈1.0）处 x；farX：远端（y≈0.45，地平线附近）处 x。
 * confidence：0..1，由拟合点数/残差/边缘强度综合，经典 CV 估计，非模型概率。
 */
data class LaneLine(
    val nearX: Float,
    val farX: Float,
    val confidence: Float
)

/**
 * 一帧车道线检测结果。left/right 任一可为 null（该侧未检出，不编造）；
 * 两侧都 null 时调用方应传 null 而不是空对象，界面显示「未检出」。
 */
data class LaneLines(
    val left: LaneLine?,
    val right: LaneLine?
) {
    /** 界面如实状态文案：已识别 / 单侧 / 未检出。 */
    val statusText: String
        get() = when {
            left != null && right != null -> "已识别"
            left != null || right != null -> "单侧"
            else -> "未检出"
        }
}
