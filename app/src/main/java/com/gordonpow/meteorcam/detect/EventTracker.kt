package com.gordonpow.meteorcam.detect

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 追蹤設定。
 * @property minLineLengthPx 整條軌跡的最短跨距（像素）。
 */
data class TrackerConfig(
    val minLineLengthPx: Float,
    val maxEventMs: Long = 3000,
    val minFrames: Int = 3,
    val maxDistancePx: Float = 12f,
    val maxAngleDeg: Float = 12f,
)

enum class RejectReason { TOO_LONG, TOO_FEW_FRAMES, TOO_SHORT }

/**
 * [EventTracker] 的輸出。
 *
 * 不變式：每個 [Started] 的 id 之後，恰好會有一個終結輸出
 * （[Rejected] 或 [Candidate] 擇一），不會兩者皆有，也不會重複。
 * [Updated] 只會出現在 [Started] 與終結輸出之間。
 */
sealed interface TrackerOutput {
    data class Started(val id: Long, val timestampNs: Long) : TrackerOutput
    data class Updated(val id: Long, val timestampNs: Long, val segment: LineSegment) : TrackerOutput
    data class Rejected(val id: Long, val reason: RejectReason) : TrackerOutput
    data class Candidate(val event: CandidateEvent) : TrackerOutput
}

/**
 * 跨影格把線段串成事件。純 Kotlin、非執行緒安全。
 *
 * 每個影格都必須呼叫 [process]（即使沒有線段），才能依時間戳關閉事件。
 *
 * 不變式：每個 Started(id) 恰好對應一個終結輸出（Rejected 或 Candidate）。
 * TOO_LONG 在持續時間超過 maxEventMs 時立即輸出 Rejected；之後事件仍保持開啟以吸收
 * 同一軌跡的線段（不再輸出任何東西），直到靜默關閉。
 */
class EventTracker(private var config: TrackerConfig) {

    private class Event(val id: Long, val startNs: Long) {
        val segments = ArrayList<TimedSegment>()
        var lastNs = startNs
        var frameCount = 0
        var tooLong = false
    }

    private class Fit(val cx: Double, val cy: Double, val dx: Double, val dy: Double) {
        val angleDeg: Float
            get() = LineSegment.normalizeAngleDeg(Math.toDegrees(atan2(dy, dx)).toFloat())

        fun distance(x: Double, y: Double): Double = abs(-(x - cx) * dy + (y - cy) * dx)
        fun project(x: Double, y: Double): Double = (x - cx) * dx + (y - cy) * dy
    }

    private val open = ArrayList<Event>()
    private var nextId = 1L
    private var lastIntervalMs = 33.33

    fun updateConfig(config: TrackerConfig) {
        this.config = config
    }

    fun process(timestampNs: Long, segments: List<LineSegment>, frameIntervalMs: Double): List<TrackerOutput> {
        val out = ArrayList<TrackerOutput>()
        lastIntervalMs = frameIntervalMs
        val maxGapMs = max(250.0, 2.5 * frameIntervalMs)
        val closeAfterMs = max(400.0, 3.0 * frameIntervalMs)

        for (seg in segments) {
            var best: Event? = null
            var bestDist = Double.MAX_VALUE
            for (ev in open) {
                if ((timestampNs - ev.lastNs) / 1e6 > maxGapMs) continue
                val fit = fitOf(ev)
                if (LineSegment.angleDiffDeg(seg.angleDeg, fit.angleDeg) > config.maxAngleDeg) continue
                val d = fit.distance(seg.midX.toDouble(), seg.midY.toDouble())
                if (d > config.maxDistancePx) continue
                if (d < bestDist) {
                    bestDist = d
                    best = ev
                }
            }
            val ev = best ?: Event(nextId++, timestampNs).also {
                open.add(it)
                out.add(TrackerOutput.Started(it.id, timestampNs))
            }
            // frameCount 以不同時間戳計數
            if (ev.segments.isEmpty() || ev.segments.last().timestampNs != timestampNs) ev.frameCount++
            ev.segments.add(TimedSegment(timestampNs, seg))
            ev.lastNs = timestampNs
            if (!ev.tooLong) {
                out.add(TrackerOutput.Updated(ev.id, timestampNs, seg))
                if ((ev.lastNs - ev.startNs) / 1e6 > config.maxEventMs) {
                    ev.tooLong = true
                    out.add(TrackerOutput.Rejected(ev.id, RejectReason.TOO_LONG))
                }
            }
        }

        val it = open.iterator()
        while (it.hasNext()) {
            val ev = it.next()
            if ((timestampNs - ev.lastNs) / 1e6 > closeAfterMs) {
                it.remove()
                close(ev, frameIntervalMs, out)
            }
        }
        return out
    }

    /** 關閉所有進行中的事件（停止偵測時使用）。 */
    fun flush(timestampNs: Long): List<TrackerOutput> {
        val out = ArrayList<TrackerOutput>()
        for (ev in open) close(ev, lastIntervalMs, out)
        open.clear()
        return out
    }

    private fun close(ev: Event, frameIntervalMs: Double, out: MutableList<TrackerOutput>) {
        if (ev.tooLong) return
        val effMinFrames = if (frameIntervalMs > 100.0) 1 else config.minFrames
        if (ev.frameCount < effMinFrames) {
            out.add(TrackerOutput.Rejected(ev.id, RejectReason.TOO_FEW_FRAMES))
            return
        }
        val fit = fitOf(ev)
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        var peak = 0
        for (ts in ev.segments) {
            val s = ts.segment
            for ((x, y) in listOf(s.x1 to s.y1, s.x2 to s.y2)) {
                val p = fit.project(x.toDouble(), y.toDouble())
                lo = min(lo, p)
                hi = max(hi, p)
                left = min(left, x); right = max(right, x)
                top = min(top, y); bottom = max(bottom, y)
            }
            peak = max(peak, s.peakBrightness)
        }
        if (hi - lo < config.minLineLengthPx) {
            out.add(TrackerOutput.Rejected(ev.id, RejectReason.TOO_SHORT))
            return
        }
        out.add(
            TrackerOutput.Candidate(
                CandidateEvent(
                    id = ev.id,
                    startNs = ev.startNs,
                    endNs = ev.lastNs,
                    segments = ev.segments.toList(),
                    frameCount = ev.frameCount,
                    peakBrightness = peak,
                    bbox = BoundingBox(left, top, right, bottom),
                )
            )
        )
    }

    /** 所有端點的總體最小平方（TLS）擬合直線。 */
    private fun fitOf(ev: Event): Fit {
        var n = 0
        var sx = 0.0
        var sy = 0.0
        for (ts in ev.segments) {
            val s = ts.segment
            sx += s.x1.toDouble() + s.x2; sy += s.y1.toDouble() + s.y2; n += 2
        }
        val cx = sx / n
        val cy = sy / n
        var sxx = 0.0
        var syy = 0.0
        var sxy = 0.0
        for (ts in ev.segments) {
            val s = ts.segment
            for ((x, y) in listOf(s.x1 to s.y1, s.x2 to s.y2)) {
                val dx = x - cx
                val dy = y - cy
                sxx += dx * dx; syy += dy * dy; sxy += dx * dy
            }
        }
        val theta = if (sxx + syy < 1e-9) {
            Math.toRadians(ev.segments.first().segment.angleDeg.toDouble())
        } else {
            0.5 * atan2(2 * sxy, sxx - syy)
        }
        return Fit(cx, cy, cos(theta), sin(theta))
    }
}
