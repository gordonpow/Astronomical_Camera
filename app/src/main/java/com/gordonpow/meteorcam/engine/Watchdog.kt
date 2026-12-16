package com.gordonpow.meteorcam.engine

import android.content.Context
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import com.gordonpow.meteorcam.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 偵測期間每 30 秒取樣電量、充電、熱狀態與可用空間，交給 [StopPolicy] 判斷；
 * 有理由就停止偵測。同時呼叫 [onTick] 續約 WakeLock。由前景服務啟動。
 */
class Watchdog(
    context: Context,
    private val engine: MeteorEngine,
    private val settingsRepository: SettingsRepository,
    private val scope: CoroutineScope,
    private val onTick: () -> Unit,
) {
    private val app = context.applicationContext
    private var job: Job? = null

    fun start() {
        if (job != null) return
        job = scope.launch {
            while (isActive) {
                delay(INTERVAL_MS)
                try {
                    tick()
                } catch (e: Exception) {
                    Log.w(TAG, "Watchdog 取樣失敗", e)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun tick() {
        onTick()
        val mode = engine.status.value.mode
        if (mode != EngineMode.DETECTING && mode != EngineMode.RECONNECTING) return
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val capacity = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val battery = if (capacity == Int.MIN_VALUE) -1 else capacity
        @Suppress("DEPRECATION")
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        val reason = StopPolicy.check(
            batteryPercent = battery,
            charging = bm.isCharging,
            thermalStatus = pm.currentThermalStatus,
            freeBytes = free,
            settings = settingsRepository.settings.first(),
        )
        if (reason != null) engine.stopDetection(stopReasonText(reason))
    }

    private companion object {
        const val TAG = "Watchdog"
        const val INTERVAL_MS = 30_000L
    }
}
