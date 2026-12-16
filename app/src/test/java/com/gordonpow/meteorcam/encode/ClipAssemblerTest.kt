package com.gordonpow.meteorcam.encode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipAssemblerTest {
    private val pre = 3 * SEC
    private val post = 3 * SEC

    private fun newAssembler(maxClip: Long = 30 * SEC) =
        ClipAssembler<String>(EncodedRingBuffer(pre + 2 * SEC), pre, post, maxClip)

    /** 餵樣本 [from, to)，收集所有輸出。 */
    private fun ClipAssembler<String>.feed(from: Int, to: Int): List<ClipToWrite<String>> =
        (from until to).flatMap { onSample(sampleAt(it)) }

    @Test
    fun acceptedClipCoversPreAndPost() {
        val a = newAssembler()
        a.feed(0, 300) // 10s
        val start = 300 * FRAME_US
        a.onEventStarted(1, start)
        a.feed(300, 330)
        val end = 330 * FRAME_US
        assertTrue(a.onDecision(1, true, end, "e1").isEmpty())
        val clips = a.feed(330, 600)
        assertEquals(1, clips.size)
        val c = clips[0]
        assertEquals(listOf("e1"), c.events)
        assertTrue(c.samples.first().isKeyFrame)
        assertTrue(c.firstPtsUs <= start - pre)
        assertTrue(c.firstPtsUs > start - pre - SEC)
        assertTrue(c.samples.last().ptsUs >= end + post)
    }

    @Test
    fun rejectedWritesNothing() {
        val a = newAssembler()
        a.feed(0, 200)
        a.onEventStarted(1, 200 * FRAME_US)
        a.onDecision(1, false, 210 * FRAME_US, "e1")
        assertTrue(a.feed(200, 500).isEmpty())
        assertNull(a.flush())
    }

    @Test
    fun lateNotifiedEventStillHasFullPreRoll() {
        val a = newAssembler()
        a.feed(0, 300)
        // 事件實際開始於 1 秒前，現在才通知
        val start = 300 * FRAME_US - SEC
        a.onEventStarted(1, start)
        a.onDecision(1, true, 300 * FRAME_US, "e1")
        val clips = a.feed(300, 600)
        assertEquals(1, clips.size)
        assertTrue(clips[0].firstPtsUs <= start - pre)
        assertTrue(clips[0].samples.first().isKeyFrame)
    }

    @Test
    fun newEventDuringPostRollMerges() {
        val a = newAssembler()
        a.feed(0, 300)
        a.onEventStarted(1, 300 * FRAME_US)
        a.feed(300, 330)
        a.onDecision(1, true, 330 * FRAME_US, "e1")
        a.feed(330, 400) // 後緩衝期間
        a.onEventStarted(2, 400 * FRAME_US)
        a.feed(400, 420)
        a.onDecision(2, false, 420 * FRAME_US, "e2")
        val clips = a.feed(420, 700)
        assertEquals(1, clips.size)
        assertEquals(listOf("e1", "e2"), clips[0].events)
        assertTrue(clips[0].samples.last().ptsUs >= 420 * FRAME_US + post)
    }

    @Test
    fun earlyRejectionBeforeEventEnd() {
        val a = newAssembler()
        a.feed(0, 200)
        a.onEventStarted(1, 200 * FRAME_US)
        // 事件還在進行就被否決（TOO_LONG），end 為決定當下
        a.feed(200, 260)
        a.onDecision(1, false, 260 * FRAME_US, "e1")
        assertTrue(a.feed(260, 600).isEmpty())
    }

    @Test
    fun capWithAcceptedSplitsAtKeyframe() {
        val a = newAssembler(maxClip = 10 * SEC)
        a.feed(0, 100)
        a.onEventStarted(1, 100 * FRAME_US)
        a.onDecision(1, true, 100 * FRAME_US, "e1")
        a.onEventStarted(2, 101 * FRAME_US) // 保持未決，片段持續
        val clips = a.feed(100, 400)
        assertEquals(1, clips.size)
        val c = clips[0]
        assertTrue(c.samples.last().ptsUs - c.samples.first().ptsUs <= 10 * SEC)
        // 之後仍在 PENDING；決定事件 2 後，第二段從關鍵幀開始
        val cutPts = c.samples.last().ptsUs + FRAME_US
        a.onDecision(2, true, 400 * FRAME_US, "e2")
        val rest = a.feed(400, 700)
        assertEquals(1, rest.size)
        assertTrue(rest[0].samples.first().isKeyFrame)
        assertEquals(cutPts, rest[0].firstPtsUs)
    }

    @Test
    fun capWithoutAcceptedStaysBounded() {
        val a = newAssembler(maxClip = 10 * SEC)
        a.feed(0, 100)
        a.onEventStarted(1, 100 * FRAME_US)
        assertTrue(a.feed(100, 900).isEmpty())
        a.onDecision(1, true, 900 * FRAME_US, "e1")
        val clips = a.feed(900, 1100)
        assertTrue(clips.isNotEmpty())
        for (c in clips) {
            assertTrue(c.samples.first().isKeyFrame)
            assertTrue(c.samples.last().ptsUs - c.samples.first().ptsUs <= 10 * SEC)
        }
    }

    @Test
    fun flushBehavior() {
        val a = newAssembler()
        a.feed(0, 200)
        a.onEventStarted(1, 200 * FRAME_US)
        a.onDecision(1, true, 205 * FRAME_US, "e1")
        a.feed(200, 230)
        val c = a.flush()
        assertNotNull(c)
        assertEquals(listOf("e1"), c!!.events)
        assertNull(a.flush())

        val b = newAssembler()
        b.feed(0, 200)
        b.onEventStarted(1, 200 * FRAME_US)
        assertNull(b.flush())
    }

    @Test
    fun unknownDecisionIgnored() {
        val a = newAssembler()
        a.feed(0, 100)
        assertTrue(a.onDecision(99, true, 0, "x").isEmpty())
    }
}
