package com.gordonpow.meteorcam.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class AppSettingsTest {
    @Test
    fun 預設值符合規格() {
        val s = AppSettings()
        assertEquals(false, s.shutterAuto)
        assertEquals(16_666_667L, s.exposureTimeNs)
        assertEquals(false, s.isoAuto)
        assertEquals(1600, s.iso)
        assertEquals(0f, s.evCompensation, 0f)
        assertEquals(true, s.wbAuto)
        assertEquals(4500, s.wbKelvin)
        assertEquals(0, s.wbPreset)
        assertEquals(false, s.focusAuto)
        assertEquals(0f, s.focusDiopters, 0f)
        assertEquals(60, s.fps)
        assertEquals(false, s.hdr)
        assertEquals(3, s.bufferSeconds)
        assertEquals(2, s.preSeconds)
        assertEquals(2, s.postSeconds)
        assertEquals(0.05f, s.minLineFraction, 0f)
        assertEquals(3000, s.maxEventMs)
        assertEquals(3, s.minFrames)
        assertEquals(0.4f, s.aiThreshold, 0f)
        assertEquals(true, s.keepRejectedClips)
        assertEquals(false, s.collectTrainingData)
        assertEquals(15, s.batteryStopPercent)
        assertEquals(1024, s.storageStopMb)
        assertEquals(8_000_000, s.bitrate)
        assertEquals(640, s.analysisWidth)
        assertEquals(false, s.developerMode)
        assertEquals(s, s.validated())
    }

    @Test
    fun 過小值被限制到下限() {
        val s = AppSettings(
            exposureTimeNs = 1, iso = -5, bufferSeconds = 0, preSeconds = -1, postSeconds = -1,
            minLineFraction = 0f, maxEventMs = 0, minFrames = 0, aiThreshold = -1f,
            batteryStopPercent = -1, storageStopMb = 0, bitrate = 0, analysisWidth = 0,
        ).validated()
        assertEquals(1_000_000L, s.exposureTimeNs)
        assertEquals(AppSettings.MIN_ISO, s.iso)
        assertEquals(1, s.bufferSeconds)
        assertEquals(0, s.preSeconds)
        assertEquals(0, s.postSeconds)
        assertEquals(0.01f, s.minLineFraction, 0f)
        assertEquals(500, s.maxEventMs)
        assertEquals(1, s.minFrames)
        assertEquals(0f, s.aiThreshold, 0f)
        assertEquals(0, s.batteryStopPercent)
        assertEquals(100, s.storageStopMb)
        assertEquals(2_000_000, s.bitrate)
        assertEquals(320, s.analysisWidth)
    }

    @Test
    fun 過大值被限制到上限() {
        val s = AppSettings(
            exposureTimeNs = Long.MAX_VALUE, iso = Int.MAX_VALUE, bufferSeconds = 99,
            preSeconds = 99, postSeconds = 99, minLineFraction = 5f, maxEventMs = 99_999,
            minFrames = 99, aiThreshold = 2f, batteryStopPercent = 99, storageStopMb = 99_999,
            bitrate = Int.MAX_VALUE, analysisWidth = 5000,
        ).validated()
        assertEquals(250_000_000L, s.exposureTimeNs)
        assertEquals(AppSettings.MAX_ISO, s.iso)
        assertEquals(10, s.bufferSeconds)
        assertEquals(10, s.preSeconds)
        assertEquals(10, s.postSeconds)
        assertEquals(0.3f, s.minLineFraction, 0f)
        assertEquals(10_000, s.maxEventMs)
        assertEquals(10, s.minFrames)
        assertEquals(1f, s.aiThreshold, 0f)
        assertEquals(50, s.batteryStopPercent)
        assertEquals(10_240, s.storageStopMb)
        assertEquals(20_000_000, s.bitrate)
        assertEquals(960, s.analysisWidth)
    }

    @Test
    fun preSeconds超過bufferSeconds會被限制() {
        val s = AppSettings(bufferSeconds = 4, preSeconds = 8).validated()
        assertEquals(4, s.preSeconds)
    }

    @Test
    fun analysisWidth吸附到最接近的選項() {
        assertEquals(480, AppSettings(analysisWidth = 410).validated().analysisWidth)
        assertEquals(640, AppSettings(analysisWidth = 600).validated().analysisWidth)
        assertEquals(960, AppSettings(analysisWidth = 820).validated().analysisWidth)
        assertEquals(320, AppSettings(analysisWidth = 100).validated().analysisWidth)
    }

    @Test
    fun ringRetentionSeconds取較大者() {
        assertEquals(4, AppSettings(bufferSeconds = 3, preSeconds = 2).ringRetentionSeconds)
        assertEquals(10, AppSettings(bufferSeconds = 10, preSeconds = 2).ringRetentionSeconds)
        assertEquals(12, AppSettings(bufferSeconds = 10, preSeconds = 10).ringRetentionSeconds)
    }

    @Test
    fun 專業模式新欄位被驗證() {
        val low = AppSettings(evCompensation = -9f, wbKelvin = 100, focusDiopters = -1f, fps = 1).validated()
        assertEquals(-3f, low.evCompensation, 0f)
        assertEquals(2500, low.wbKelvin)
        assertEquals(0f, low.focusDiopters, 0f)
        assertEquals(24, low.fps)
        val high = AppSettings(evCompensation = 9f, wbKelvin = 99_999, focusDiopters = 99f, fps = 120).validated()
        assertEquals(3f, high.evCompensation, 0f)
        assertEquals(10_000, high.wbKelvin)
        assertEquals(20f, high.focusDiopters, 0f)
        assertEquals(60, high.fps)
    }

    @Test
    fun ev取最近的三分之一() {
        assertEquals(1f / 3f, AppSettings(evCompensation = 0.4f).validated().evCompensation, 1e-6f)
        assertEquals(-2f / 3f, AppSettings(evCompensation = -0.7f).validated().evCompensation, 1e-6f)
    }

    @Test
    fun 色溫取最近的一百() {
        assertEquals(4600, AppSettings(wbKelvin = 4560).validated().wbKelvin)
        assertEquals(4500, AppSettings(wbKelvin = 4540).validated().wbKelvin)
    }

    @Test
    fun fps吸附到最近的選項() {
        assertEquals(30, AppSettings(fps = 29).validated().fps)
        assertEquals(24, AppSettings(fps = 25).validated().fps)
        assertEquals(60, AppSettings(fps = 50).validated().fps)
    }
}
