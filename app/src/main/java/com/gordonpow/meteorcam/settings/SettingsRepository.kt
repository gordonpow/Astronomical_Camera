package com.gordonpow.meteorcam.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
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
        // 遷移：舊版只有 manualExposure；新鍵不存在時，快門與 ISO 的自動 = !manualExposure
        val legacyAuto = this[MANUAL_EXPOSURE]?.let { !it }
        // 一次性遷移：旗標不存在時，儲存值等於舊預設視為未自訂，改用新預設；
        // 旗標寫入（任何一次儲存設定）後，使用者可以自行設回舊預設值
        val migrated = this[SETTINGS_MIGRATED_V2] == true
        // 2026-12-16 使用者要求相機參數預設全自動：旗標 V3 不存在時，快門、ISO、白平衡、對焦一律改為 AUTO（只做一次）
        val autoMigrated = this[SETTINGS_MIGRATED_V3] == true
        return AppSettings(
            shutterAuto = if (!autoMigrated) true else this[SHUTTER_AUTO] ?: legacyAuto ?: d.shutterAuto,
            exposureTimeNs = this[EXPOSURE_NS] ?: d.exposureTimeNs,
            isoAuto = if (!autoMigrated) true else this[ISO_AUTO] ?: legacyAuto ?: d.isoAuto,
            iso = this[ISO] ?: d.iso,
            evCompensation = this[EV_COMPENSATION] ?: d.evCompensation,
            wbAuto = if (!autoMigrated) true else this[WB_AUTO] ?: d.wbAuto,
            wbKelvin = this[WB_KELVIN] ?: d.wbKelvin,
            wbPreset = this[WB_PRESET] ?: d.wbPreset,
            focusAuto = if (!autoMigrated) true else this[FOCUS_AUTO] ?: d.focusAuto,
            focusDiopters = this[FOCUS_DIOPTERS] ?: d.focusDiopters,
            fps = this[FPS] ?: d.fps,
            hdr = this[HDR] ?: d.hdr,
            segmentMinutes = this[SEGMENT_MINUTES] ?: d.segmentMinutes,
            preSeconds = this[PRE_SECONDS] ?: d.preSeconds,
            postSeconds = this[POST_SECONDS] ?: d.postSeconds,
            // 舊版預設 0.05 會漏掉短流星：尚未遷移且儲存值等於舊預設時，改用新預設
            minLineFraction = this[MIN_LINE_FRACTION]
                ?.takeIf { migrated || it != AppSettings.OLD_DEFAULT_MIN_LINE_FRACTION } ?: d.minLineFraction,
            maxEventMs = this[MAX_EVENT_MS] ?: d.maxEventMs,
            minFrames = this[MIN_FRAMES] ?: d.minFrames,
            // 舊預設 0.4 是 MobileNet 單獨判斷時的門檻；YOLO 複查的預設為 0.25
            aiThreshold = this[AI_THRESHOLD]
                ?.takeIf { migrated || it != AppSettings.OLD_DEFAULT_AI_THRESHOLD } ?: d.aiThreshold,
            keepRejectedClips = this[KEEP_REJECTED] ?: d.keepRejectedClips,
            collectTrainingData = this[COLLECT_TRAINING] ?: d.collectTrainingData,
            batteryStopPercent = this[BATTERY_STOP] ?: d.batteryStopPercent,
            storageStopMb = this[STORAGE_STOP_MB] ?: d.storageStopMb,
            bitrate = this[BITRATE] ?: d.bitrate,
            analysisWidth = this[ANALYSIS_WIDTH] ?: d.analysisWidth,
            developerMode = this[DEVELOPER_MODE] ?: d.developerMode,
            autoUpdateCheck = this[AUTO_UPDATE_CHECK] ?: d.autoUpdateCheck,
            skippedVersion = this[SKIPPED_VERSION] ?: d.skippedVersion,
        )
    }

    private fun androidx.datastore.preferences.core.MutablePreferences.write(s: AppSettings) {
        this[SETTINGS_MIGRATED_V2] = true
        this[SETTINGS_MIGRATED_V3] = true
        this[SHUTTER_AUTO] = s.shutterAuto
        this[EXPOSURE_NS] = s.exposureTimeNs
        this[ISO_AUTO] = s.isoAuto
        this[ISO] = s.iso
        this[EV_COMPENSATION] = s.evCompensation
        this[WB_AUTO] = s.wbAuto
        this[WB_KELVIN] = s.wbKelvin
        this[WB_PRESET] = s.wbPreset
        this[FOCUS_AUTO] = s.focusAuto
        this[FOCUS_DIOPTERS] = s.focusDiopters
        this[FPS] = s.fps
        this[HDR] = s.hdr
        this[SEGMENT_MINUTES] = s.segmentMinutes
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
        this[AUTO_UPDATE_CHECK] = s.autoUpdateCheck
        this[SKIPPED_VERSION] = s.skippedVersion
    }

    private companion object {
        // 舊鍵，只用於遷移讀取，不再寫入
        val MANUAL_EXPOSURE = booleanPreferencesKey("manualExposure")
        val SHUTTER_AUTO = booleanPreferencesKey("shutterAuto")
        val ISO_AUTO = booleanPreferencesKey("isoAuto")
        val EV_COMPENSATION = floatPreferencesKey("evCompensation")
        val WB_AUTO = booleanPreferencesKey("wbAuto")
        val WB_KELVIN = intPreferencesKey("wbKelvin")
        val WB_PRESET = intPreferencesKey("wbPreset")
        val FOCUS_AUTO = booleanPreferencesKey("focusAuto")
        val FOCUS_DIOPTERS = floatPreferencesKey("focusDiopters")
        val FPS = intPreferencesKey("fps")
        val HDR = booleanPreferencesKey("hdr")
        val EXPOSURE_NS = longPreferencesKey("exposureTimeNs")
        val ISO = intPreferencesKey("iso")
        // 舊的 "bufferSeconds"（環形緩衝秒數）已移除，讀到也忽略
        val SEGMENT_MINUTES = intPreferencesKey("segmentMinutes")
        val PRE_SECONDS = intPreferencesKey("preSeconds")
        val POST_SECONDS = intPreferencesKey("postSeconds")
        val MIN_LINE_FRACTION = floatPreferencesKey("minLineFraction")
        val SETTINGS_MIGRATED_V2 = booleanPreferencesKey("settingsMigratedV2")
        val SETTINGS_MIGRATED_V3 = booleanPreferencesKey("settingsMigratedV3")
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
        val AUTO_UPDATE_CHECK = booleanPreferencesKey("autoUpdateCheck")
        val SKIPPED_VERSION = stringPreferencesKey("skippedVersion")
        val DETECTION_RUNNING = booleanPreferencesKey("detectionRunning")
    }
}
