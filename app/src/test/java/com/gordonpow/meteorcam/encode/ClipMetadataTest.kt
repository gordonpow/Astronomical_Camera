package com.gordonpow.meteorcam.encode

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipMetadataTest {
    private fun sample() = ClipMetadata(
        file = "meteor_20261215_223105_123.mp4",
        startTime = "2026-12-15T22:31:05.123+08:00",
        durationMs = 8000,
        events = listOf(
            EventMeta(3000, 500, listOf(SegmentMeta(1f, 2f, 3f, 4f)), 200f, null, true, true),
        ),
        camera = CameraMeta(100_000_000, 800, true, 1920, 1080, 30, 90),
        appVersion = "1.0",
    )

    @Test
    fun jsonHasExactKeys() {
        val json = sample().toJson()
        for (k in listOf(
            "file", "start_time", "duration_ms", "events", "start_offset_ms", "segments",
            "x1", "y1", "x2", "y2", "peak_brightness", "ml_score", "ml_skipped", "accepted",
            "camera", "exposure_ns", "iso", "manual", "width", "height", "fps",
            "orientation_degrees", "app_version", "source",
        )) {
            assertTrue("缺少 $k", json.contains("\"$k\":"))
        }
        assertTrue(json.contains("\"ml_score\": null"))
        assertTrue(!json.contains("startTime"))
    }

    @Test
    fun isoTimeTaipei() {
        val s = formatIsoTime(1_765_809_065_123L, ZoneId.of("Asia/Taipei"))
        assertTrue(s, s.endsWith("+08:00"))
        assertEquals("2025-12-15T22:31:05.123+08:00", s)
    }

    @Test
    fun sourceRoundTrip() {
        val m = sample().copy(source = SourceMeta("PXL_1.mp4", 12_345))
        val json = m.toJson()
        assertTrue(json.contains("\"clip_start_ms\": 12345"))
        assertTrue(json.contains("\"file\": \"PXL_1.mp4\""))
        assertEquals(m, com.gordonpow.meteorcam.clips.parseClipMetadata(json))
    }

    @Test
    fun liveClipSourceIsNull() {
        assertTrue(sample().toJson().contains("\"source\": null"))
    }
}
