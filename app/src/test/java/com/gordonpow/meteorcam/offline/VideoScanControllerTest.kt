package com.gordonpow.meteorcam.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoScanControllerTest {
    private fun ev(accepted: Boolean?, score: Float?) = OfflineEvent(
        id = 1, startSec = 0.0, durationMs = 100, frameCount = 3,
        mlScore = score, accepted = accepted, rejectReason = null,
    )

    @Test
    fun AI判為流星預設勾選() = assertTrue(defaultChecked(ev(true, 0.9f)))

    @Test
    fun 未判斷預設勾選() = assertTrue(defaultChecked(ev(true, null)))

    @Test
    fun AI否決不勾選() = assertFalse(defaultChecked(ev(false, 0.1f)))

    @Test
    fun 追蹤器否決不勾選() = assertFalse(defaultChecked(ev(null, null)))

    @Test
    fun 只列出AI判為流星的事件() {
        val listed = listedEvents(listOf(ev(true, 0.9f), ev(false, 0.1f), ev(null, null), ev(true, null)))
        assertEquals(listOf(true, true), listed.map { it.accepted })
        assertEquals(listOf(0.9f, null), listed.map { it.mlScore })
    }
}
