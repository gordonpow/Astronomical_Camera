package com.gordonpow.meteorcam.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlayerPaneMathTest {
    @Test fun rangeAddsPrePostInMs() {
        assertEquals(8_000L..14_000L, previewRangeMs(10.0, 12.0, 2, 2, 60_000_000L))
    }

    @Test fun rangeClampedToVideo() {
        assertEquals(0L..4_000L, previewRangeMs(1.0, 2.0, 2, 2, 60_000_000L))
        assertEquals(58_000L..60_000L, previewRangeMs(59.0, 59.5, 1, 5, 60_000_000L))
    }

    @Test fun loopBackAtEnd() {
        assertFalse(shouldLoopBack(13_999L, 14_000L))
        assertTrue(shouldLoopBack(14_000L, 14_000L))
        assertTrue(shouldLoopBack(14_500L, 14_000L))
    }

    @Test fun relativePosition() {
        assertEquals(1_500L, relativeToRange(9_500L, 8_000L))
        assertEquals(0L, relativeToRange(7_000L, 8_000L))
    }
}
