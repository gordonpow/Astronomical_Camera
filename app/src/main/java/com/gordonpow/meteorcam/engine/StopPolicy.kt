package com.gordonpow.meteorcam.engine

import android.os.PowerManager
import com.gordonpow.meteorcam.settings.AppSettings

/** 自動停止偵測的理由。 */
enum class StopReason { LOW_BATTERY, OVERHEATED, LOW_STORAGE }

/** 自動停止的純函式判斷，供 Watchdog 使用。 */
object StopPolicy {
    /**
     * 檢查是否該停止偵測；多個理由同時成立時優先順序為
     * OVERHEATED、LOW_STORAGE、LOW_BATTERY。[batteryPercent] < 0 表示未知，忽略電量。
     *
     * [freeBytes] 是即時查詢的可用空間，分段檔（`filesDir/segments`）佔用的空間已經扣掉，
     * 所以「分段檔佔用的空間算進停止條件」不需要另外加總。
     */
    fun check(
        batteryPercent: Int,
        charging: Boolean,
        thermalStatus: Int,
        freeBytes: Long,
        settings: AppSettings,
    ): StopReason? = when {
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> StopReason.OVERHEATED
        freeBytes < settings.storageStopMb * 1024L * 1024L -> StopReason.LOW_STORAGE
        batteryPercent in 0 until settings.batteryStopPercent && !charging -> StopReason.LOW_BATTERY
        else -> null
    }
}
