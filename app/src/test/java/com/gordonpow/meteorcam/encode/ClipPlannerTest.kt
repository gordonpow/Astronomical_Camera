package com.gordonpow.meteorcam.encode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipPlannerTest {
    private val pre = 3 * SEC
    private val post = 3 * SEC

    private fun newPlanner(maxClip: Long = 30 * SEC) = ClipPlanner<String>(pre, post, maxClip)

    /** 餵樣本 [from, to)（30 fps、每 30 張一個關鍵影格），收集所有輸出。 */
    private fun ClipPlanner<String>.feed(from: Int, to: Int): List<ClipRange<String>> =
        (from until to).flatMap { onSample(it * FRAME_US, it % 30 == 0) }

    @Test
    fun acceptedRangeCoversPreAndPost() {
        val p = newPlanner()
        p.feed(0, 300)
        val start = 300 * FRAME_US
        p.onEventStarted(1, start)
        p.feed(300, 330)
        val end = 330 * FRAME_US
        assertTrue(p.onDecision(1, true, end, "e1").isEmpty())
        val ranges = p.feed(330, 600)
        assertEquals(1, ranges.size)
        val r = ranges[0]
        assertEquals(listOf("e1"), r.events)
        assertEquals(start - pre, r.startUs)
        assertEquals(end + post, r.endUs)
        assertNull(p.openRangeStartUs())
    }

    @Test
    fun rejectedProducesNothing() {
        val p = newPlanner()
        p.feed(0, 200)
        p.onEventStarted(1, 200 * FRAME_US)
        p.onDecision(1, false, 210 * FRAME_US, "e1")
        assertTrue(p.feed(200, 500).isEmpty())
        assertNull(p.flush(500 * FRAME_US))
    }

    @Test
    fun lateNotifiedEventStillHasFullPreRoll() {
        val p = newPlanner()
        p.feed(0, 300)
        // 事件實際開始於 1 秒前，現在才通知
        val start = 300 * FRAME_US - SEC
        p.onEventStarted(1, start)
        p.onDecision(1, true, 300 * FRAME_US, "e1")
        val ranges = p.feed(300, 600)
        assertEquals(1, ranges.size)
        assertEquals(start - pre, ranges[0].startUs)
    }

    @Test
    fun newEventDuringPostRollMerges() {
        val p = newPlanner()
        p.feed(0, 300)
        p.onEventStarted(1, 300 * FRAME_US)
        p.feed(300, 330)
        p.onDecision(1, true, 330 * FRAME_US, "e1")
        p.feed(330, 400) // 後緩衝期間
        p.onEventStarted(2, 400 * FRAME_US)
        p.feed(400, 420)
        p.onDecision(2, false, 420 * FRAME_US, "e2")
        val ranges = p.feed(420, 700)
        assertEquals(1, ranges.size)
        assertEquals(listOf("e1", "e2"), ranges[0].events)
        assertEquals(420 * FRAME_US + post, ranges[0].endUs)
        assertEquals(300 * FRAME_US - pre, ranges[0].startUs)
    }

    @Test
    fun earlyRejectionBeforeEventEnd() {
        val p = newPlanner()
        p.feed(0, 200)
        p.onEventStarted(1, 200 * FRAME_US)
        p.feed(200, 260)
        p.onDecision(1, false, 260 * FRAME_US, "e1")
        assertTrue(p.feed(260, 600).isEmpty())
    }

    @Test
    fun capWithAcceptedSplitsAtKeyframe() {
        val p = newPlanner(maxClip = 10 * SEC)
        p.feed(0, 100)
        p.onEventStarted(1, 100 * FRAME_US)
        p.onDecision(1, true, 100 * FRAME_US, "e1")
        p.onEventStarted(2, 350 * FRAME_US) // 保持未決，範圍持續；切點不可越過它的 start − preUs（約第 260 張）
        val ranges = p.feed(100, 400)
        assertEquals(1, ranges.size)
        val head = ranges[0]
        assertTrue(head.endUs - head.startUs <= 10 * SEC)
        // 切點是關鍵影格，前半段結尾為切點 − 1
        val cut = head.endUs + 1
        assertEquals(0L, cut % (30 * FRAME_US))
        assertTrue(cut <= 350 * FRAME_US - pre)
        assertEquals(cut, p.openRangeStartUs())
        p.onDecision(2, true, 400 * FRAME_US, "e2")
        val rest = p.feed(400, 700)
        assertEquals(1, rest.size)
        assertEquals(cut, rest[0].startUs)
        assertEquals(400 * FRAME_US + post, rest[0].endUs)
    }

    @Test
    fun capWithoutAcceptedStaysBounded() {
        val p = newPlanner(maxClip = 10 * SEC)
        p.feed(0, 100)
        p.onEventStarted(1, 100 * FRAME_US)
        p.onDecision(1, false, 110 * FRAME_US, "e1")
        p.onEventStarted(2, 800 * FRAME_US)
        assertTrue(p.feed(100, 900).isEmpty())
        // 沒有被接受的事件時範圍起點被往前推（但不越過未決事件 2 的起點），長度不超過上限
        assertTrue(899 * FRAME_US - p.openRangeStartUs()!! <= 10 * SEC)
        p.onDecision(2, true, 900 * FRAME_US, "e2")
        val ranges = p.feed(900, 1100)
        assertTrue(ranges.isNotEmpty())
        for (r in ranges) assertTrue(r.endUs - r.startUs <= 10 * SEC)
    }

    @Test
    fun flushBehavior() {
        val a = newPlanner()
        a.feed(0, 200)
        a.onEventStarted(1, 200 * FRAME_US)
        a.onDecision(1, true, 205 * FRAME_US, "e1")
        a.feed(200, 230)
        val r = a.flush(229 * FRAME_US)
        assertNotNull(r)
        assertEquals(listOf("e1"), r!!.events)
        assertEquals(229 * FRAME_US, r.endUs) // 結尾不超過最後一個樣本
        assertNull(a.flush(229 * FRAME_US))

        val b = newPlanner()
        b.feed(0, 200)
        b.onEventStarted(1, 200 * FRAME_US)
        assertNull(b.flush(200 * FRAME_US))
    }

    @Test
    fun unknownDecisionIgnored() {
        val p = newPlanner()
        p.feed(0, 100)
        assertTrue(p.onDecision(99, true, 0, "x").isEmpty())
    }

    @Test
    fun 未決事件時不可切掉它的前緩衝() {
        val p = newPlanner(maxClip = 10 * SEC)
        p.feed(0, 300)
        // 事件 1 已被接受；事件 2 很晚才開始，之後一直未決
        p.onEventStarted(1, 300 * FRAME_US)
        p.feed(300, 330)
        p.onDecision(1, true, 330 * FRAME_US, "e1")
        p.onEventStarted(2, 600 * FRAME_US)
        val early = 600 * FRAME_US - pre
        // 範圍超過上限，但切點不可晚於事件 2 的 start − preUs
        val out = p.feed(330, 900)
        for (r in out) assertTrue("切點 ${r.endUs} 不可越過 $early", r.endUs < early)
        assertNotNull(p.openRangeStartUs())
        assertTrue(p.openRangeStartUs()!! <= early)
    }

    @Test
    fun 全部未決時丟棄舊段也不越過最早未決起點() {
        val p = newPlanner(maxClip = 10 * SEC)
        p.feed(0, 100)
        p.onEventStarted(1, 100 * FRAME_US)
        val early = 100 * FRAME_US - pre
        p.feed(100, 900)
        assertEquals(early, p.openRangeStartUs())
        // 決定之後仍有完整前緩衝
        val ranges = p.onDecision(1, true, 110 * FRAME_US, "e1") + p.feed(900, 1000)
        assertEquals(1, ranges.size)
        assertEquals(early, ranges[0].startUs)
    }
}
