package com.gordonpow.meteorcam.clips

import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipMetadata
import com.gordonpow.meteorcam.encode.EventMeta
import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailTimeTest {
    private fun meta(vararg events: Pair<Long, Long>) = ClipMetadata(
        file = "a.mp4",
        startTime = "2026-12-15T22:31:05.123+08:00",
        durationMs = 5000,
        events = events.map { EventMeta(it.first, it.second, emptyList(), 100f, null, true, true) },
        camera = CameraMeta(33_333_333, 1600, true, 1920, 1080, 30, 90),
        appVersion = "1.0",
    )

    @Test
    fun 有事件取第一個事件中點() {
        assertEquals(2_150_000L, thumbnailTimeUs(meta(2000L to 300L, 4000L to 100L), 5000))
    }

    @Test
    fun 沒有事件取影片中間() {
        assertEquals(2_500_000L, thumbnailTimeUs(meta(), 5000))
    }

    @Test
    fun 沒有中繼資料取影片中間() {
        assertEquals(1_500_000L, thumbnailTimeUs(null, 3000))
    }

    @Test
    fun 超出影片長度時夾住() {
        assertEquals(5_000_000L, thumbnailTimeUs(meta(9000L to 400L), 5000))
        assertEquals(0L, thumbnailTimeUs(null, 0))
    }
}
