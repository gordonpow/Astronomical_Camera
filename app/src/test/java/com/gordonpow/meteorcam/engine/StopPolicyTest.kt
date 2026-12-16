package com.gordonpow.meteorcam.engine

import android.os.PowerManager
import com.gordonpow.meteorcam.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StopPolicyTest {
    private val s = AppSettings(batteryStopPercent = 15, storageStopMb = 1024)
    private val mb = 1024L * 1024L
    private val okFree = 5000 * mb
    private val ok = PowerManager.THERMAL_STATUS_NONE

    @Test
    fun 一切正常不停止() {
        assertNull(StopPolicy.check(80, false, ok, okFree, s))
    }

    @Test
    fun 電量過低() {
        assertEquals(StopReason.LOW_BATTERY, StopPolicy.check(14, false, ok, okFree, s))
    }

    @Test
    fun 充電中不因電量停止() {
        assertNull(StopPolicy.check(5, true, ok, okFree, s))
    }

    @Test
    fun 電量未知則忽略() {
        assertNull(StopPolicy.check(-1, false, ok, okFree, s))
    }

    @Test
    fun 過熱() {
        assertEquals(
            StopReason.OVERHEATED,
            StopPolicy.check(80, false, PowerManager.THERMAL_STATUS_SEVERE, okFree, s),
        )
        assertEquals(
            StopReason.OVERHEATED,
            StopPolicy.check(80, false, PowerManager.THERMAL_STATUS_SHUTDOWN, okFree, s),
        )
        assertNull(StopPolicy.check(80, false, PowerManager.THERMAL_STATUS_MODERATE, okFree, s))
    }

    @Test
    fun 空間不足() {
        assertEquals(StopReason.LOW_STORAGE, StopPolicy.check(80, false, ok, 1023 * mb, s))
    }

    @Test
    fun 剛好等於門檻不停止() {
        assertNull(StopPolicy.check(15, false, ok, 1024 * mb, s))
        assertEquals(StopReason.LOW_STORAGE, StopPolicy.check(80, false, ok, 1024 * mb - 1, s))
        assertEquals(StopReason.LOW_BATTERY, StopPolicy.check(14, false, ok, okFree, s))
    }

    @Test
    fun 多個理由時依優先順序() {
        val sev = PowerManager.THERMAL_STATUS_SEVERE
        assertEquals(StopReason.OVERHEATED, StopPolicy.check(1, false, sev, 0, s))
        assertEquals(StopReason.LOW_STORAGE, StopPolicy.check(1, false, ok, 0, s))
    }
}
