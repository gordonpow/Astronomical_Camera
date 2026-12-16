package com.gordonpow.meteorcam.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimingStatsTest {
    private fun ms(vararg v: Int) = LongArray(v.size) { v[it] * 1_000_000L }

    @Test
    fun 平均與P95() {
        val nanos = LongArray(100) { (it + 1) * 1_000_000L } // 1..100 ms
        val s = computeTimingStats(nanos, 30.0)
        assertEquals(50.5, s.avgFrameMs, 1e-9)
        assertEquals(95.0, s.p95FrameMs, 1e-9)
        assertEquals(1000.0 / 50.5, s.processingFps, 1e-9)
    }

    @Test
    fun 小樣本P95取最大值() {
        val s = computeTimingStats(ms(10, 20), 30.0)
        assertEquals(20.0, s.p95FrameMs, 1e-9)
    }

    @Test
    fun 達標邊界剛好一半() {
        // 平均 50 ms = 20 fps，影片 40 fps -> 剛好一半，達標
        assertTrue(computeTimingStats(ms(50, 50), 40.0).meetsRealtime)
        // 影片 40.1 fps -> 低於一半，不達標
        assertFalse(computeTimingStats(ms(50, 50), 40.1).meetsRealtime)
    }

    @Test
    fun 空資料不達標() {
        val s = computeTimingStats(LongArray(0), 30.0)
        assertEquals(0.0, s.avgFrameMs, 0.0)
        assertFalse(s.meetsRealtime)
    }
}
