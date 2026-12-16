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
    val frameIntervalMs: Double = 33.33,
    val abnormalLastRun: Boolean = false,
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
