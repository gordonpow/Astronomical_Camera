package com.gordonpow.meteorcam.ui

import com.gordonpow.meteorcam.ui.screens.formatPlayerTime
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipPlayerTimeTest {
    @Test
    fun 格式為分與兩位數秒() {
        assertEquals("0:00", formatPlayerTime(0))
        assertEquals("0:09", formatPlayerTime(9_999))
        assertEquals("1:05", formatPlayerTime(65_000))
        assertEquals("12:00", formatPlayerTime(720_000))
    }

    @Test
    fun 負值視為零() {
        assertEquals("0:00", formatPlayerTime(-500))
    }
}
