package com.gordonpow.meteorcam.detect

import org.junit.Assert.assertEquals
import org.junit.Test

class LineSegmentTest {
    private fun seg(x1: Float, y1: Float, x2: Float, y2: Float) = LineSegment(x1, y1, x2, y2, 200)

    @Test
    fun 角度正規化到0至180() {
        assertEquals(0f, seg(0f, 0f, 10f, 0f).angleDeg, 1e-3f)
        assertEquals(0f, seg(10f, 0f, 0f, 0f).angleDeg, 1e-3f)
        assertEquals(45f, seg(0f, 0f, 10f, 10f).angleDeg, 1e-3f)
        assertEquals(135f, seg(10f, 0f, 0f, 10f).angleDeg, 1e-3f)
    }

    @Test
    fun 角度差處理繞回() {
        assertEquals(2f, LineSegment.angleDiffDeg(179f, 1f), 1e-4f)
        assertEquals(90f, LineSegment.angleDiffDeg(0f, 90f), 1e-4f)
        assertEquals(10f, LineSegment.angleDiffDeg(10f, 20f), 1e-4f)
    }

    @Test
    fun 長度與中點() {
        val s = seg(0f, 0f, 3f, 4f)
        assertEquals(5f, s.length, 1e-4f)
        assertEquals(1.5f, s.midX, 1e-4f)
        assertEquals(2f, s.midY, 1e-4f)
    }
}
