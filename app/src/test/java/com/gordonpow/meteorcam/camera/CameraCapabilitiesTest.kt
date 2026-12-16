package com.gordonpow.meteorcam.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraCapabilitiesTest {
    @Test
    fun orientationHint_標準公式() {
        assertEquals(90, computeOrientationHint(90, 0))
        assertEquals(0, computeOrientationHint(90, 90))
        assertEquals(180, computeOrientationHint(90, 270))
        assertEquals(270, computeOrientationHint(0, 90))
    }

    @Test
    fun closestSize_選最接近的十六比九() {
        val sizes = listOf(1920 to 1080, 1280 to 720, 640 to 480, 1600 to 1200)
        assertEquals(1, closestSizeIndex(sizes, 1280, 720))
    }

    @Test
    fun closestSize_沒有相同比例時選面積最近() {
        val sizes = listOf(640 to 480, 1600 to 1200, 4000 to 3000)
        assertEquals(0, closestSizeIndex(sizes, 1280, 720))
    }

    @Test
    fun closestSize_空清單回傳負一() {
        assertEquals(-1, closestSizeIndex(emptyList(), 1280, 720))
    }
}
