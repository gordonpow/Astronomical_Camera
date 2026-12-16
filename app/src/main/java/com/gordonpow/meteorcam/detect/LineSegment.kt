package com.gordonpow.meteorcam.detect

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 單一影格偵測到的線段，座標為分析影像的像素座標。
 * [peakBrightness] 為沿線最大亮度（0..255）。
 */
data class LineSegment(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val peakBrightness: Int,
) {
    /** 線段長度（像素）。 */
    val length: Float get() = hypot(x2 - x1, y2 - y1)

    /** 方向角，正規化到 [0, 180)。 */
    val angleDeg: Float get() = normalizeAngleDeg(Math.toDegrees(atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())).toFloat())

    val midX: Float get() = (x1 + x2) / 2f
    val midY: Float get() = (y1 + y2) / 2f

    /** 與另一線段的方向差（0..90），處理 179 度與 1 度的繞回。 */
    fun angleDiffDeg(other: LineSegment): Float = angleDiffDeg(angleDeg, other.angleDeg)

    companion object {
        /** 把角度正規化到 [0, 180)。 */
        fun normalizeAngleDeg(deg: Float): Float {
            var a = deg % 180f
            if (a < 0f) a += 180f
            if (a >= 180f) a -= 180f
            return a
        }

        /** 兩個方向角（度）的最小差，範圍 0..90。 */
        fun angleDiffDeg(a: Float, b: Float): Float {
            val d = abs(normalizeAngleDeg(a) - normalizeAngleDeg(b))
            return if (d > 90f) 180f - d else d
        }
    }
}
