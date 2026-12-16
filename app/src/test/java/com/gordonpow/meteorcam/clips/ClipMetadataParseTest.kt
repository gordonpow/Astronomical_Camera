package com.gordonpow.meteorcam.clips

import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipMetadata
import com.gordonpow.meteorcam.encode.EventMeta
import com.gordonpow.meteorcam.encode.SegmentMeta
import com.gordonpow.meteorcam.encode.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipMetadataParseTest {
    private val sample = ClipMetadata(
        file = "meteor_20261215_223105_123.mp4",
        startTime = "2026-12-15T22:31:05.123+08:00",
        durationMs = 5000,
        events = listOf(
            EventMeta(
                startOffsetMs = 2000,
                durationMs = 300,
                segments = listOf(SegmentMeta(1f, 2f, 3f, 4f)),
                peakBrightness = 250f,
                mlScore = null,
                mlSkipped = true,
                accepted = true,
            ),
        ),
        camera = CameraMeta(33_333_333, 1600, true, 1920, 1080, 30, 90),
        appVersion = "1.0",
    )

    @Test
    fun 往返解析結果相等() {
        assertEquals(sample, parseClipMetadata(sample.toJson()))
    }

    @Test
    fun 未知欄位會被忽略() {
        val text = sample.toJson().replaceFirst("{", "{\"extra\": 123,")
        assertNotNull(parseClipMetadata(text))
        assertEquals(sample, parseClipMetadata(text))
    }

    @Test
    fun 無效文字回傳null() {
        assertNull(parseClipMetadata("not json"))
        assertNull(parseClipMetadata(""))
        assertNull(parseClipMetadata("{\"file\": 1}"))
    }

    @Test
    fun 舊JSON沒有source仍可解析() {
        val old = sample.toJson().lines().filterNot { it.contains("\"source\"") }.joinToString("\n")
            .replace("\"app_version\": \"1.0\",", "\"app_version\": \"1.0\"")
        val parsed = parseClipMetadata(old)
        assertNotNull(parsed)
        assertNull(parsed!!.source)
    }

    @Test
    fun 舊版JSON沒有複查欄位仍可解析() {
        val old = sample.toJson().replace(
            Regex(",\\s*\"recheck_class\".*?\"reject_reason\":[^\\n]*", RegexOption.DOT_MATCHES_ALL), "",
        )
        assertTrue(!old.contains("recheck_class"))
        val parsed = parseClipMetadata(old)
        assertNotNull(parsed)
        assertNull(parsed!!.events.single().recheckClass)
        assertNull(parsed.events.single().rejectReason)
    }

    @Test
    fun 複查欄位往返且null也會輸出() {
        val ev = sample.events.single().copy(recheckClass = "METEOR", pBackground = 0.12f, rejectReason = null)
        val meta = sample.copy(events = listOf(ev))
        val json = meta.toJson()
        assertTrue(json.contains("\"recheck_class\": \"METEOR\""))
        assertTrue(json.contains("\"reject_reason\": null"))
        assertEquals(meta, parseClipMetadata(json))
    }
}
