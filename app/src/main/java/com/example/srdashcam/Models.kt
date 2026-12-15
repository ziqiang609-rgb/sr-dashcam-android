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
