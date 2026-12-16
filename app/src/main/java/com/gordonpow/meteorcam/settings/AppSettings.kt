package com.gordonpow.meteorcam.settings

import kotlin.math.abs
import kotlin.math.max

/**
 * 應用程式設定（不可變）。所有欄位的預設值與範圍見 [Companion]。
 * 使用前請呼叫 [validated] 把數值限制在合法範圍內。
 */
data class AppSettings(
    val manualExposure: Boolean = true,
    val exposureTimeNs: Long = DEFAULT_EXPOSURE_NS,
    val iso: Int = 1600,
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
        const val DEFAULT_EXPOSURE_NS = 33_333_333L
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
