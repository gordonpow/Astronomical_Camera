package com.gordonpow.meteorcam.engine

import android.graphics.Bitmap
import com.gordonpow.meteorcam.detect.LineSegment
import com.gordonpow.meteorcam.detect.ModelSource

/** 引擎運作模式。 */
enum class EngineMode { IDLE, PREVIEW, DETECTING, RECONNECTING, ERROR }

/**
 * 引擎狀態快照（計數類欄位約每 0.5 秒更新一次）。
 * [lastStopReason]、[errorMessage] 皆為繁體中文。
 */
data class EngineStatus(
    val mode: EngineMode = EngineMode.IDLE,
    val processingFps: Float = 0f,
    val framesAnalyzed: Long = 0,
    val framesDropped: Long = 0,
    val candidates: Int = 0,
    val clipsSaved: Int = 0,
    val lastStopReason: String? = null,
    val errorMessage: String? = null,
    val manualSupported: Boolean = false,
    val modelAvailable: Boolean = false,
    val modelSource: ModelSource = ModelSource.NONE,
    /** 模型載入或驗證失敗的說明（退回內建模型時仍保留）；沒有問題為 null。 */
    val modelError: String? = null,
    /** YOLO 複查模型已載入；沒有時退回只用 MobileNet。 */
    val yoloAvailable: Boolean = false,
    /** YOLO 模型載入失敗的說明；沒有問題為 null。 */
    val yoloError: String? = null,
    /** 最近一次 YOLO 推論耗時（毫秒）；尚未推論為 0。 */
    val lastYoloMs: Long = 0L,
    /** 候選太多（可能鏡頭移動或雲），近期已略過 AI。 */
    val floodActive: Boolean = false,
    val frameIntervalMs: Double = 33.33,
    val abnormalLastRun: Boolean = false,
    /** 目前工作階段含彩色預覽串流。 */
    val colorPreview: Boolean = false,
    /** 目前以 HDR（HEVC 10 位元 HLG）錄影。 */
    val hdrActive: Boolean = false,
    /** HDR 相關說明（例如已改用 SDR）；沒有為 null。 */
    val hdrMessage: String? = null,
    /** 實際幀率（快門比 1/FPS 長時小於設定的 FPS）。 */
    val effectiveFps: Float = 60f,
    /** 相機實測幀率（由 [frameIntervalMs] 換算）。 */
    val cameraFps: Float = 0f,
    /** 快門為 AUTO 時的實際曝光時間（奈秒）；否則為 null。 */
    val autoExposureNs: Long? = null,
    /** ISO 為 AUTO 時的實際 ISO；否則為 null。 */
    val autoIso: Int? = null,
)

/** 線段疊圖：線段座標為分析影像座標（[analysisWidth]×[analysisHeight]）。彩色預覽時使用。 */
class OverlayFrame(
    val segments: List<LineSegment>,
    val analysisWidth: Int,
    val analysisHeight: Int,
)

/**
 * 夜空一鍵最佳化的介面狀態。
 * @property progress 0..1。
 * @property result 完成時的（曝光時間奈秒, ISO）。
 */
data class NightOptUi(
    val running: Boolean,
    val progress: Float,
    val message: String?,
    val result: Pair<Long, Int>? = null,
)

/**
 * 預覽影格：灰階 [bitmap]（分析影像大小）與同一影格的線段（分析影像座標）。
 * [bitmap] 由引擎雙緩衝輪流重用，UI 只能唯讀，且不可呼叫 recycle。
 */
class PreviewFrame(
    val bitmap: Bitmap,
    val segments: List<LineSegment>,
    val analysisWidth: Int,
    val analysisHeight: Int,
)
