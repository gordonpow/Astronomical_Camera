package com.gordonpow.meteorcam.detect

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameRateEstimatorTest {
    @Test
    fun 樣本不足時回傳預設值() {
        val e = FrameRateEstimator()
        assertEquals(33.33, e.frameIntervalMs, 1e-9)
        e.addTimestamp(1_000_000_000L)
        assertEquals(33.33, e.frameIntervalMs, 1e-9)
    }

    @Test
    fun 取中位數且忽略離群值() {
        val e = FrameRateEstimator()
        var t = 0L
        e.addTimestamp(t)
        repeat(10) { t += 250_000_000L; e.addTimestamp(t) }
        t += 2_000_000_000L; e.addTimestamp(t)
        assertEquals(250.0, e.frameIntervalMs, 1e-6)
    }

    @Test
    fun 只取最近30個差值() {
        val e = FrameRateEstimator()
        var t = 0L
        e.addTimestamp(t)
        repeat(40) { t += 100_000_000L; e.addTimestamp(t) }
        repeat(30) { t += 20_000_000L; e.addTimestamp(t) }
        assertEquals(20.0, e.frameIntervalMs, 1e-6)
    }
}
