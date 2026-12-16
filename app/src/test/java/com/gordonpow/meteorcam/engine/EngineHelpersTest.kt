package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.detect.LineSegment
import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.SegmentMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineHelpersTest {

    @Test
    fun 座標縮放_640寬分析到1920寬影片() {
        assertEquals(3f, analysisToVideoScale(1920, 640), 1e-6f)
        assertEquals(1f, analysisToVideoScale(1920, 0), 1e-6f)
        val out = scaleSegments(listOf(LineSegment(10f, 20f, 30f, 40f, 200)), 3f)
        assertEquals(SegmentMeta(30f, 60f, 90f, 120f), out.single())
    }

    @Test
    fun 牆鐘換算_REALTIME與非REALTIME() {
        // 影格 2 秒前拍到：wall = now - 2000
        assertEquals(
            998_000L,
            wallClockMillis(8_000_000_000L, 1_000_000L, 10_000_000_000L, true),
        )
        // 非 REALTIME：用收到影格當下時間
        assertEquals(
            1_000_000L,
            wallClockMillis(8_000_000_000L, 1_000_000L, 10_000_000_000L, false),
        )
        val offset = wallClockOffsetMs(8_000_000_000L, 1_000_000L, 10_000_000_000L, true)
        assertEquals(998_000L, wallMillisFromPtsUs(offset, 8_000_000L))
    }

    @Test
    fun 通知文字與停止理由() {
        assertEquals("已保存 3 個片段・候選 5 個", detectionNotificationText(3, 5))
        assertEquals("電量過低", stopReasonText(StopReason.LOW_BATTERY))
        assertEquals("手機過熱", stopReasonText(StopReason.OVERHEATED))
        assertEquals("儲存空間不足", stopReasonText(StopReason.LOW_STORAGE))
        assertFalse(isAutomaticStop(null))
        assertFalse(isAutomaticStop(MeteorEngine.REASON_USER))
        assertTrue(isAutomaticStop("電量過低"))
    }

    @Test
    fun 片段中繼資料_事件偏移相對第一個樣本() {
        val info = EventInfo(
            id = 1,
            startNs = 12_000_000_000L,
            endNs = 12_500_000_000L,
            segments = listOf(SegmentMeta(1f, 2f, 3f, 4f)),
            peakBrightness = 200f,
            mlScore = null,
            mlSkipped = true,
            accepted = true,
        )
        val meta = buildClipMetadata(
            fileName = "meteor.mp4",
            durationMs = 6000,
            startEpochMillis = 0L,
            firstPtsUs = 10_000_000L,
            events = listOf(info),
            camera = CameraMeta(1, 2, true, 1920, 1080, 30, 90),
            appVersion = "0.1.0",
        )
        val ev = meta.events.single()
        assertEquals(2000L, ev.startOffsetMs)
        assertEquals(500L, ev.durationMs)
        assertNull(ev.mlScore)
        assertTrue(ev.mlSkipped)
        assertEquals("meteor.mp4", meta.file)
    }

    @Test
    fun AI決定_分數達門檻即接受() {
        val d = decideCandidate(0.4f, 0.4f, keepRejected = false)
        assertEquals(CandidateDecision(aiAccepted = true, save = true, mlSkipped = false), d)
    }

    @Test
    fun AI決定_否決且不保留時不保存() {
        val d = decideCandidate(0.39f, 0.4f, keepRejected = false)
        assertEquals(CandidateDecision(aiAccepted = false, save = false, mlSkipped = false), d)
    }

    @Test
    fun AI決定_否決但保留時仍保存() {
        val d = decideCandidate(0.1f, 0.4f, keepRejected = true)
        assertEquals(CandidateDecision(aiAccepted = false, save = true, mlSkipped = false), d)
    }

    @Test
    fun AI決定_沒有分數視為接受並標記未判斷() {
        val d = decideCandidate(null, 0.4f, keepRejected = false)
        assertEquals(CandidateDecision(aiAccepted = true, save = true, mlSkipped = true), d)
    }

    @Test
    fun 分段預留空間_SDR() {
        // 8 Mbps × 60 秒 ÷ 8 = 60 MB（十進位），6 段
        assertEquals(8_000_000L * 60 / 8 * 6, segmentReserveBytes(8_000_000, false, 1))
        assertEquals(8_000_000L * 600 / 8 * 6, segmentReserveBytes(8_000_000, false, 10))
    }

    @Test
    fun 分段預留空間_HDR乘上係數且不超過上限() {
        assertEquals(10_000_000L * 60 / 8 * 6, segmentReserveBytes(8_000_000, true, 1))
        assertEquals(20_000_000L * 60 / 8 * 6, segmentReserveBytes(20_000_000, true, 1))
    }

    @Test
    fun 空間不足訊息以MB進位() {
        assertEquals("儲存空間不足，至少需要 1 MB", insufficientStorageMessage(1))
        assertEquals("儲存空間不足，至少需要 2 MB", insufficientStorageMessage(1_048_577L))
    }
}
