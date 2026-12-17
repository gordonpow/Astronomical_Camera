package com.gordonpow.meteorcam.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPlayerPaneMathTest {
    @Test fun rangeAddsPrePostInMs() {
        assertEquals(8_000L..14_000L, previewRangeMs(10.0, 12.0, 2, 2, 60_000_000L))
    }

    @Test fun rangeClampedToVideo() {
        assertEquals(0L..4_000L, previewRangeMs(1.0, 2.0, 2, 2, 60_000_000L))
        assertEquals(58_000L..60_000L, previewRangeMs(59.0, 59.5, 1, 5, 60_000_000L))
    }
}
