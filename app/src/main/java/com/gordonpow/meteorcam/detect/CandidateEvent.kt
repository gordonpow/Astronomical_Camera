package com.gordonpow.meteorcam.detect

/** 帶時間戳的線段。 */
data class TimedSegment(val timestampNs: Long, val segment: LineSegment)

/** 分析影像座標的外框。 */
data class BoundingBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** 追蹤結束後判定為候選的事件。 */
data class CandidateEvent(
    val id: Long,
    val startNs: Long,
    val endNs: Long,
    val segments: List<TimedSegment>,
    val frameCount: Int,
    val peakBrightness: Int,
    val bbox: BoundingBox,
) {
    val durationMs: Long get() = (endNs - startNs) / 1_000_000L
}
