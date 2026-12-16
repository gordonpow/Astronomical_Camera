package com.gordonpow.meteorcam.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoClipExporterMathTest {
    private val sec = 1_000_000L

    @Test
    fun 範圍含前後緩衝() {
        assertEquals(8 * sec..14 * sec, clipRange(10 * sec, 12 * sec, 2, 2, 60 * sec))
    }

    @Test
    fun 範圍夾下界() {
        assertEquals(0L..4 * sec, clipRange(sec, 2 * sec, 2, 2, 60 * sec))
    }

    @Test
    fun 範圍夾上界() {
        assertEquals(58 * sec..60 * sec, clipRange(59 * sec, 59 * sec + 500_000, 1, 5, 60 * sec))
    }

    @Test
    fun 時長未知只夾下界() {
        assertEquals(0L..102 * sec, clipRange(sec, 100 * sec, 5, 2, 0L))
    }

    @Test
    fun 終點不小於起點() {
        val r = clipRange(100 * sec, 100 * sec, 0, 0, 50 * sec)
        assertEquals(100 * sec, r.first)
        assertEquals(100 * sec, r.last)
    }

    @Test
    fun 檔名基本() {
        assertEquals(
            "meteor_PXL_20261215_213000_00012345ms",
            importedClipBaseName("PXL_20261215_213000.mp4", 12_345_000),
        )
    }

    @Test
    fun 檔名中文與特殊字元() {
        assertEquals("meteor_a_b_00000000ms", importedClipBaseName("a 流星 b!.mov", 0))
        assertEquals("meteor_video_00001000ms", importedClipBaseName("流星.mp4", 1_000_000))
    }

    @Test
    fun 檔名空白與截斷() {
        assertEquals("meteor_video_00000000ms", importedClipBaseName("", 0))
        assertEquals("meteor_video_00000000ms", importedClipBaseName(".mp4", 0))
        val long = "a".repeat(100) + ".mp4"
        assertEquals("meteor_" + "a".repeat(40) + "_00000000ms", importedClipBaseName(long, 0))
    }

    @Test
    fun 只去掉最後副檔名() {
        assertEquals("meteor_my_video_00000000ms", importedClipBaseName("my.video.mp4", 0))
    }

    @Test
    fun 解析日期含毫秒() {
        // 2026-12-15T21:30:00.500Z
        assertEquals(1_797_370_200_500L, parseVideoDate("20261215T213000.500Z"))
    }

    @Test
    fun 解析日期不含毫秒() {
        assertEquals(1_797_370_200_000L, parseVideoDate("20261215T213000Z"))
    }

    @Test
    fun 年份過早或無效回傳null() {
        assertNull(parseVideoDate("19040101T000000.000Z"))
        assertNull(parseVideoDate("garbage"))
        assertNull(parseVideoDate(null))
        assertNull(parseVideoDate(""))
    }
}
