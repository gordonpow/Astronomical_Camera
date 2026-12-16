package com.gordonpow.meteorcam.clips

import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipMetadata
import com.gordonpow.meteorcam.encode.EventMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiResultTest {
    private fun ev(score: Float?, skipped: Boolean, accepted: Boolean) =
        EventMeta(0, 100, emptyList(), 200f, score, skipped, accepted)

    private fun meta(vararg e: EventMeta) = ClipMetadata(
        "a.mp4", "2026-12-16T00:00:00.000+08:00", 1000, e.toList(),
        CameraMeta(1, 100, true, 1920, 1080, 30, 90), "1.0",
    )

    @Test
    fun 沒有中繼資料或沒有事件_未判斷() {
        assertEquals(AiVerdict.UNJUDGED, aiResultOf(null).verdict)
        assertEquals(AiVerdict.UNJUDGED, aiResultOf(meta()).verdict)
        assertNull(aiResultOf(null).bestScore)
    }

    @Test
    fun 全部略過_未判斷() {
        assertEquals(AiVerdict.UNJUDGED, aiResultOf(meta(ev(null, true, true))).verdict)
    }

    @Test
    fun 任一事件被接受_流星並取最高分() {
        val r = aiResultOf(meta(ev(0.1f, false, false), ev(0.8f, false, true)))
        assertEquals(AiVerdict.METEOR, r.verdict)
        assertEquals(0.8f, r.bestScore!!, 0f)
    }

    @Test
    fun 全部否決_否決() {
        val r = aiResultOf(meta(ev(0.1f, false, false), ev(0.2f, false, false)))
        assertEquals(AiVerdict.REJECTED, r.verdict)
        assertEquals(0.2f, r.bestScore!!, 0f)
    }
}
