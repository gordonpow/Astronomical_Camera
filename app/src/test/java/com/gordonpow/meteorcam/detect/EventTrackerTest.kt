package com.gordonpow.meteorcam.detect

import com.gordonpow.meteorcam.detect.TrackerOutput.Candidate
import com.gordonpow.meteorcam.detect.TrackerOutput.Rejected
import com.gordonpow.meteorcam.detect.TrackerOutput.Started
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventTrackerTest {
    private val cfg = TrackerConfig(minLineLengthPx = 30f)
    private val ms = 1_000_000L

    /** 檢查不變式：每個 Started 恰好一個終結輸出。 */
    private fun assertInvariant(outputs: List<TrackerOutput>) {
        val started = outputs.filterIsInstance<Started>().map { it.id }
        val terminals = outputs.mapNotNull {
            when (it) {
                is Rejected -> it.id
                is Candidate -> it.event.id
                else -> null
            }
        }
        assertEquals(started.size, started.toSet().size)
        assertEquals(started.sorted(), terminals.sorted())
    }

    /** 水平軌跡上的一段線段，y 固定，從 x 開始長 len。 */
    private fun hseg(x: Float, y: Float, len: Float = 20f) = LineSegment(x, y, x + len, y, 200)

    /** 每 intervalMs 一影格，從 startMs 到 endMs（含）；[segFor] 回傳該影格線段。回傳全部輸出。 */
    private fun run(
        tracker: EventTracker,
        intervalMs: Double,
        startMs: Long,
        endMs: Long,
        segFor: (Long) -> List<LineSegment>,
    ): List<TrackerOutput> {
        val out = ArrayList<TrackerOutput>()
        var t = startMs.toDouble()
        while (t <= endMs) {
            val tm = t.toLong()
            out += tracker.process(tm * ms, segFor(tm), intervalMs)
            t += intervalMs
        }
        return out
    }

    @Test
    fun 單一短事件5影格成為候選() {
        val tr = EventTracker(cfg)
        val out = run(tr, 33.33, 0, 1000) { t ->
            if (t < 150) listOf(hseg(10f + t * 0.5f, 100f)) else emptyList()
        }
        assertInvariant(out)
        assertEquals(1, out.filterIsInstance<Started>().size)
        val c = out.filterIsInstance<Candidate>().single().event
        assertEquals(5, c.frameCount)
        assertEquals(1L, c.id)
        assertEquals(200, c.peakBrightness)
        assertEquals(100f, c.bbox.top, 1e-3f)
    }

    @Test
    fun 三十fps只有一影格被拒絕() {
        val tr = EventTracker(cfg)
        val out = run(tr, 33.33, 0, 1000) { t -> if (t == 0L) listOf(hseg(10f, 50f, 60f)) else emptyList() }
        assertInvariant(out)
        assertEquals(RejectReason.TOO_FEW_FRAMES, out.filterIsInstance<Rejected>().single().reason)
        assertTrue(out.none { it is Candidate })
    }

    @Test
    fun 四fps只有一影格仍是候選() {
        val tr = EventTracker(cfg)
        val out = run(tr, 250.0, 0, 3000) { t -> if (t == 0L) listOf(hseg(10f, 50f, 60f)) else emptyList() }
        assertInvariant(out)
        assertEquals(1, out.filterIsInstance<Candidate>().size)
    }

    @Test
    fun 太短的軌跡被拒絕() {
        val tr = EventTracker(cfg)
        val out = run(tr, 33.33, 0, 1000) { t -> if (t < 100) listOf(hseg(10f, 50f, 5f)) else emptyList() }
        assertInvariant(out)
        assertEquals(RejectReason.TOO_SHORT, out.filterIsInstance<Rejected>().single().reason)
    }

    @Test
    fun 超過3秒立即TOO_LONG且後續線段被吸收() {
        val tr = EventTracker(cfg)
        val out = ArrayList<TrackerOutput>()
        var t = 0.0
        var tooLongAt = -1L
        while (t <= 6000) {
            val tm = t.toLong()
            val segs = if (tm <= 4000) listOf(hseg(10f + tm * 0.1f, 100f)) else emptyList()
            val o = tr.process(tm * ms, segs, 33.33)
            if (o.any { it is Rejected && it.reason == RejectReason.TOO_LONG }) tooLongAt = tm
            out += o
            t += 33.33
        }
        assertInvariant(out)
        assertEquals(1, out.filterIsInstance<Started>().size)
        assertTrue("TOO_LONG 時間點 $tooLongAt", tooLongAt in 3001..3100)
        assertEquals(1, out.filterIsInstance<Rejected>().size)
        assertTrue(out.none { it is Candidate })
    }

    @Test
    fun 兩條平行遠離的軌跡是兩個事件() {
        val tr = EventTracker(cfg)
        val out = run(tr, 33.33, 0, 1000) { t ->
            if (t < 170) listOf(hseg(10f + t * 0.5f, 100f), hseg(10f + t * 0.5f, 200f)) else emptyList()
        }
        assertInvariant(out)
        assertEquals(2, out.filterIsInstance<Started>().size)
        assertEquals(2, out.filterIsInstance<Candidate>().size)
    }

    @Test
    fun 間隔超過maxGap是新事件() {
        val tr = EventTracker(cfg)
        val out = run(tr, 33.33, 0, 2000) { t ->
            when {
                t < 170 -> listOf(hseg(10f + t * 0.5f, 100f))
                t in 600..770 -> listOf(hseg(200f + t * 0.1f, 100f))
                else -> emptyList()
            }
        }
        assertInvariant(out)
        assertEquals(2, out.filterIsInstance<Started>().size)
        assertEquals(2, out.filterIsInstance<Candidate>().size)
    }

    @Test
    fun 同影格多段共線線段歸同一事件() {
        val tr = EventTracker(cfg)
        val out = run(tr, 33.33, 0, 1000) { t ->
            if (t < 100) listOf(hseg(10f + t, 100f), hseg(40f + t, 101f)) else emptyList()
        }
        assertInvariant(out)
        assertEquals(1, out.filterIsInstance<Started>().size)
        val c = out.filterIsInstance<Candidate>().single().event
        assertEquals(4, c.frameCount)
        assertEquals(8, c.segments.size)
    }

    @Test
    fun flush關閉進行中的事件() {
        val tr = EventTracker(cfg)
        val out = ArrayList<TrackerOutput>()
        for (i in 0 until 5) out += tr.process(i * 33L * ms, listOf(hseg(10f + i * 15f, 100f)), 33.33)
        assertTrue(out.none { it is Candidate })
        out += tr.flush(200L * ms)
        assertInvariant(out)
        assertEquals(1, out.filterIsInstance<Candidate>().size)
        assertTrue(tr.flush(300L * ms).isEmpty())
    }
}
