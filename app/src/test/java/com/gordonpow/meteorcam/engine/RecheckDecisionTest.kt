package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.detect.YoloBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecheckDecisionTest {
    private fun box(cls: Int, score: Float) = YoloBox(0f, 0f, 1f, 1f, cls, score)

    @Test
    fun 背景機率達門檻即否決_不看YOLO() {
        val r = decideRecheck(0.47f, box(0, 0.99f), true, 0.25f)
        assertEquals(false, r.accepted)
        assertEquals(RecheckReason.BACKGROUND, r.reason)
        assertEquals(0f, r.score)
        assertEquals(0.47f, r.pBackground)
    }

    @Test
    fun 背景機率略低於門檻不否決() {
        val r = decideRecheck(0.469f, box(0, 0.5f), true, 0.25f)
        assertEquals(true, r.accepted)
        assertNull(r.reason)
        assertEquals("METEOR", r.cls)
    }

    @Test
    fun YOLO不可用回傳未判斷() {
        val r = decideRecheck(0.1f, null, false, 0.25f)
        assertNull(r.accepted)
        assertNull(r.score)
    }

    @Test
    fun 沒有對應框_否決且分數為0() {
        val r = decideRecheck(0.1f, null, true, 0.25f)
        assertEquals(false, r.accepted)
        assertEquals(RecheckReason.YOLO_NO_BOX, r.reason)
        assertEquals(0f, r.score)
        assertNull(r.cls)
    }

    @Test
    fun 非流星類別否決() {
        val r = decideRecheck(0.1f, box(1, 0.9f), true, 0.25f)
        assertEquals(false, r.accepted)
        assertEquals(RecheckReason.YOLO_OTHER_CLASS, r.reason)
        assertEquals("PLANE_SATELLITE", r.cls)
        assertEquals(0.9f, r.score)
    }

    @Test
    fun 分數低於門檻否決_等於門檻接受() {
        assertEquals(RecheckReason.LOW_SCORE, decideRecheck(0.1f, box(0, 0.24f), true, 0.25f).reason)
        val ok = decideRecheck(0.1f, box(0, 0.25f), true, 0.25f)
        assertEquals(true, ok.accepted)
        assertEquals(0.25f, ok.score)
    }

    @Test
    fun 退回MobileNet_使用固定門檻0點4() {
        assertEquals(true, decideFallback(0.4f).accepted)
        val low = decideFallback(0.39f)
        assertEquals(false, low.accepted)
        assertEquals(0.39f, low.score)
        val none = decideFallback(null)
        assertNull(none.accepted)
        assertEquals(RecheckReason.MODEL_MISSING, none.reason)
    }

    @Test
    fun 存檔規則_否決依設定_未判斷一律存檔() {
        val rejected = RecheckResult(false, 0f, null, 0.9f, RecheckReason.BACKGROUND)
        val dropped = saveDecision(rejected, keepRejected = false)
        assertFalse(dropped.save)
        assertFalse(dropped.aiAccepted)
        assertFalse(dropped.mlSkipped)
        assertTrue(saveDecision(rejected, keepRejected = true).save)

        for (reason in listOf(RecheckReason.QUEUE_FULL, RecheckReason.TIMEOUT, RecheckReason.MODEL_MISSING, RecheckReason.NO_STACK)) {
            val d = saveDecision(unjudged(reason), keepRejected = false)
            assertTrue("$reason 應存檔", d.save)
            assertTrue(d.aiAccepted)
            assertTrue(d.mlSkipped)
        }
        val ok = saveDecision(RecheckResult(true, 0.8f, "METEOR", 0.1f, null), keepRejected = false)
        assertTrue(ok.save && ok.aiAccepted && !ok.mlSkipped)
    }

    @Test
    fun 洪水被視為否決() {
        val d = saveDecision(floodRejected(), keepRejected = false)
        assertFalse(d.save)
        assertEquals("flood", RecheckReason.FLOOD.jsonName)
        assertTrue(RecheckReason.FLOOD.isRejection)
        assertFalse(RecheckReason.QUEUE_FULL.isRejection)
    }

    @Test
    fun 洪水防護_10秒內第7個才算洪水() {
        val g = FloodGuard()
        for (i in 0 until 6) assertFalse("第 ${i + 1} 個", g.onCandidate(i * 1000L))
        assertTrue(g.onCandidate(6000L))
    }

    @Test
    fun 洪水防護_視窗滑動後恢復() {
        val g = FloodGuard()
        for (i in 0 until 7) g.onCandidate(i * 100L)
        // 20 秒後前面的都已滑出視窗
        assertFalse(g.onCandidate(20_000L))
        g.reset()
        for (i in 0 until 6) assertFalse(g.onCandidate(30_000L + i))
    }

    @Test
    fun 洪水防護_剛好出視窗邊界() {
        val g = FloodGuard(windowMs = 10_000, maxCandidates = 2)
        g.onCandidate(0L)
        g.onCandidate(1L)
        // ts=10_000：0 在邊界上（10_000 - 10_000 = 0，不早於）仍計入 → 3 個 → 洪水
        assertTrue(g.onCandidate(10_000L))
        // ts=10_002：0 與 1 皆已滑出
        assertFalse(FloodGuard(10_000, 2).also { it.onCandidate(0L); it.onCandidate(1L) }.onCandidate(10_002L))
    }

    @Test
    fun 大框判斷_長邊超過畫面寬60百分比() {
        assertTrue(boxTooLarge(385f, 10f, 640))
        assertTrue(boxTooLarge(10f, 385f, 640))
        assertFalse(boxTooLarge(384f, 100f, 640))
    }

    @Test
    fun 片段中繼資料帶複查欄位() {
        val info = EventInfo(
            id = 1, startNs = 1_000_000_000L, endNs = 1_500_000_000L, segments = emptyList(),
            peakBrightness = 1f, mlScore = 0.93f, mlSkipped = false, accepted = true,
            recheckClass = "METEOR", pBackground = 0.1f, rejectReason = null,
        )
        val meta = buildClipMetadata(
            "a.mp4", 1000, 0L, 0L, listOf(info),
            com.gordonpow.meteorcam.encode.CameraMeta(1, 2, true, 1920, 1080, 30, 0), "x",
        )
        val ev = meta.events.single()
        assertEquals("METEOR", ev.recheckClass)
        assertEquals(0.1f, ev.pBackground)
        assertNull(ev.rejectReason)
    }
}
