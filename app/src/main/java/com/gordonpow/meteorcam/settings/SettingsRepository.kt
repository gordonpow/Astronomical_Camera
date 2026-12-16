package com.gordonpow.meteorcam.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** 以 DataStore Preferences 讀寫 [AppSettings] 與「偵測進行中」旗標。 */
class SettingsRepository(private val store: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.settingsDataStore)

    /** 永遠是已驗證的設定。 */
    val settings: Flow<AppSettings> = store.data.map { it.toSettings().validated() }

    /** 偵測是否進行中；用於偵測非正常結束的提示。 */
    val detectionRunning: Flow<Boolean> = store.data.map { it[DETECTION_RUNNING] ?: false }

    /** 以 [transform] 修改設定；儲存前先驗證。 */
    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            val next = transform(prefs.toSettings().validated()).validated()
            prefs.write(next)
        }
    }

    suspend fun setDetectionRunning(running: Boolean) {
        store.edit { it[DETECTION_RUNNING] = running }
    }

    private fun Preferences.toSettings(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            manualExposure = this[MANUAL_EXPOSURE] ?: d.manualExposure,
            exposureTimeNs = this[EXPOSURE_NS] ?: d.exposureTimeNs,
            iso = this[ISO] ?: d.iso,
            bufferSeconds = this[BUFFER_SECONDS] ?: d.bufferSeconds,
            preSeconds = this[PRE_SECONDS] ?: d.preSeconds,
            postSeconds = this[POST_SECONDS] ?: d.postSeconds,
            minLineFraction = this[MIN_LINE_FRACTION] ?: d.minLineFraction,
            maxEventMs = this[MAX_EVENT_MS] ?: d.maxEventMs,
            minFrames = this[MIN_FRAMES] ?: d.minFrames,
            aiThreshold = this[AI_THRESHOLD] ?: d.aiThreshold,
            keepRejectedClips = this[KEEP_REJECTED] ?: d.keepRejectedClips,
            collectTrainingData = this[COLLECT_TRAINING] ?: d.collectTrainingData,
            batteryStopPercent = this[BATTERY_STOP] ?: d.batteryStopPercent,
            storageStopMb = this[STORAGE_STOP_MB] ?: d.storageStopMb,
            bitrate = this[BITRATE] ?: d.bitrate,
            analysisWidth = this[ANALYSIS_WIDTH] ?: d.analysisWidth,
            developerMode = this[DEVELOPER_MODE] ?: d.developerMode,
        )
    }

    private fun androidx.datastore.preferences.core.MutablePreferences.write(s: AppSettings) {
        this[MANUAL_EXPOSURE] = s.manualExposure
        this[EXPOSURE_NS] = s.exposureTimeNs
        this[ISO] = s.iso
        this[BUFFER_SECONDS] = s.bufferSeconds
        this[PRE_SECONDS] = s.preSeconds
        this[POST_SECONDS] = s.postSeconds
        this[MIN_LINE_FRACTION] = s.minLineFraction
        this[MAX_EVENT_MS] = s.maxEventMs
        this[MIN_FRAMES] = s.minFrames
        this[AI_THRESHOLD] = s.aiThreshold
        this[KEEP_REJECTED] = s.keepRejectedClips
        this[COLLECT_TRAINING] = s.collectTrainingData
        this[BATTERY_STOP] = s.batteryStopPercent
        this[STORAGE_STOP_MB] = s.storageStopMb
        this[BITRATE] = s.bitrate
        this[ANALYSIS_WIDTH] = s.analysisWidth
        this[DEVELOPER_MODE] = s.developerMode
    }

    private companion object {
        val MANUAL_EXPOSURE = booleanPreferencesKey("manualExposure")
        val EXPOSURE_NS = longPreferencesKey("exposureTimeNs")
        val ISO = intPreferencesKey("iso")
        val BUFFER_SECONDS = intPreferencesKey("bufferSeconds")
        val PRE_SECONDS = intPreferencesKey("preSeconds")
        val POST_SECONDS = intPreferencesKey("postSeconds")
        val MIN_LINE_FRACTION = floatPreferencesKey("minLineFraction")
        val MAX_EVENT_MS = intPreferencesKey("maxEventMs")
        val MIN_FRAMES = intPreferencesKey("minFrames")
        // 舊的 "mlThreshold" 是給另一種模型用的，不沿用
        val AI_THRESHOLD = floatPreferencesKey("aiThreshold")
        val KEEP_REJECTED = booleanPreferencesKey("keepRejectedClips")
        val COLLECT_TRAINING = booleanPreferencesKey("collectTrainingData")
        val BATTERY_STOP = intPreferencesKey("batteryStopPercent")
        val STORAGE_STOP_MB = intPreferencesKey("storageStopMb")
        val BITRATE = intPreferencesKey("bitrate")
        val ANALYSIS_WIDTH = intPreferencesKey("analysisWidth")
        val DEVELOPER_MODE = booleanPreferencesKey("developerMode")
        val DETECTION_RUNNING = booleanPreferencesKey("detectionRunning")
    }
}
