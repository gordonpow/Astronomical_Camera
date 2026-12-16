package com.gordonpow.meteorcam.settings

import kotlin.math.abs
import kotlin.math.max

/**
 * 應用程式設定（不可變）。所有欄位的預設值與範圍見 [Companion]。
 * 使用前請呼叫 [validated] 把數值限制在合法範圍內。
 */
data class AppSettings(
    val shutterAuto: Boolean = false,
    val exposureTimeNs: Long = DEFAULT_EXPOSURE_NS,
    val isoAuto: Boolean = false,
    val iso: Int = 1600,
    /** 曝光補償（EV），只在快門或 ISO 至少一項為自動時有作用。 */
    val evCompensation: Float = 0f,
    val wbAuto: Boolean = true,
    val wbKelvin: Int = 4500,
    /** 0 = 不用預設（用色溫）；否則為 `CONTROL_AWB_MODE_*` 值。 */
    val wbPreset: Int = 0,
    val focusAuto: Boolean = false,
    /** 對焦距離（屈光度）；0 為無限遠。 */
    val focusDiopters: Float = 0f,
    val fps: Int = 60,
    val hdr: Boolean = false,
    val bufferSeconds: Int = 3,
    val preSeconds: Int = 2,
    val postSeconds: Int = 2,
    val minLineFraction: Float = 0.05f,
    val maxEventMs: Int = 3000,
    val minFrames: Int = 3,
    /** AI 判為流星的分數門檻（暫定值，需用實拍夜空校正）。 */
    val aiThreshold: Float = 0.4f,
    /** AI 否決的片段是否仍保存（標記為否決）；關閉時直接丟棄。 */
    val keepRejectedClips: Boolean = true,
    val collectTrainingData: Boolean = false,
    val batteryStopPercent: Int = 15,
    val storageStopMb: Int = 1024,
    val bitrate: Int = 8_000_000,
    val analysisWidth: Int = 640,
    val developerMode: Boolean = false,
    /** 前景時自動檢查更新（預設開啟）。 */
    val autoUpdateCheck: Boolean = true,
    /** 使用者選擇略過的版本（已去掉開頭的 v）；空字串表示沒有。 */
    val skippedVersion: String = "",
) {
    /** 環形緩衝實際保留秒數：`max(bufferSeconds, preSeconds + 2)`。 */
    val ringRetentionSeconds: Int
        get() = max(bufferSeconds, preSeconds + 2)

    /** 回傳所有數值都限制在合法範圍內的副本。 */
    fun validated(): AppSettings {
        val buffer = bufferSeconds.coerceIn(BUFFER_SECONDS_RANGE)
        return copy(
            exposureTimeNs = exposureTimeNs.coerceIn(MIN_EXPOSURE_NS, MAX_EXPOSURE_NS),
            iso = iso.coerceIn(MIN_ISO, MAX_ISO),
            evCompensation = (Math.round(evCompensation.coerceIn(-MAX_EV, MAX_EV) * 3f) / 3f)
                .coerceIn(-MAX_EV, MAX_EV),
            wbKelvin = (Math.round(wbKelvin.coerceIn(MIN_KELVIN, MAX_KELVIN) / 100f) * 100)
                .coerceIn(MIN_KELVIN, MAX_KELVIN),
            focusDiopters = focusDiopters.coerceIn(0f, MAX_FOCUS_DIOPTERS),
            fps = FPS_CHOICES.minByOrNull { abs(it - fps) } ?: DEFAULT_FPS,
            bufferSeconds = buffer,
            preSeconds = preSeconds.coerceIn(0, buffer),
            postSeconds = postSeconds.coerceIn(POST_SECONDS_RANGE),
            minLineFraction = minLineFraction.coerceIn(MIN_LINE_FRACTION_MIN, MIN_LINE_FRACTION_MAX),
            maxEventMs = maxEventMs.coerceIn(MAX_EVENT_MS_RANGE),
            minFrames = minFrames.coerceIn(MIN_FRAMES_RANGE),
            aiThreshold = aiThreshold.coerceIn(0f, 1f),
            batteryStopPercent = batteryStopPercent.coerceIn(BATTERY_STOP_RANGE),
            storageStopMb = storageStopMb.coerceIn(STORAGE_STOP_MB_RANGE),
            bitrate = bitrate.coerceIn(MIN_BITRATE, MAX_BITRATE),
            analysisWidth = ANALYSIS_WIDTHS.minByOrNull { abs(it - analysisWidth) } ?: 640,
        )
    }

    /** 範圍常數，供介面建立滑桿使用。 */
    companion object {
        const val DEFAULT_EXPOSURE_NS = 16_666_667L
        const val MAX_EV = 3f
        const val MIN_KELVIN = 2500
        const val MAX_KELVIN = 10_000
        const val MAX_FOCUS_DIOPTERS = 20f
        const val DEFAULT_FPS = 60
        val FPS_CHOICES = listOf(24, 30, 60)
        const val MIN_EXPOSURE_NS = 1_000_000L
        const val MAX_EXPOSURE_NS = 250_000_000L
        const val MIN_ISO = 50
        const val MAX_ISO = 25_600
        val BUFFER_SECONDS_RANGE = 1..10
        val POST_SECONDS_RANGE = 0..10
        const val MIN_LINE_FRACTION_MIN = 0.01f
        const val MIN_LINE_FRACTION_MAX = 0.3f
        val MAX_EVENT_MS_RANGE = 500..10_000
        val MIN_FRAMES_RANGE = 1..10
        val BATTERY_STOP_RANGE = 0..50
        val STORAGE_STOP_MB_RANGE = 100..10_240
        const val MIN_BITRATE = 2_000_000
        const val MAX_BITRATE = 20_000_000
        val ANALYSIS_WIDTHS = listOf(320, 480, 640, 960)
    }
}
