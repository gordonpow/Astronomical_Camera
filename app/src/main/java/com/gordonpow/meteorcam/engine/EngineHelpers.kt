package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.detect.LineSegment
import com.gordonpow.meteorcam.detect.YOLO_CLASSES
import com.gordonpow.meteorcam.detect.YoloBox
import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipMetadata
import com.gordonpow.meteorcam.encode.EventMeta
import com.gordonpow.meteorcam.encode.SegmentMeta
import com.gordonpow.meteorcam.encode.effectiveBitrate
import com.gordonpow.meteorcam.encode.formatIsoTime
import kotlin.math.max

/** 候選事件在決定時的資訊（線段已換算成影片座標），供組裝 JSON 使用。 */
data class EventInfo(
    val id: Long,
    val startNs: Long,
    val endNs: Long,
    val segments: List<SegmentMeta>,
    val peakBrightness: Float,
    val mlScore: Float?,
    val mlSkipped: Boolean,
    val accepted: Boolean,
    /** YOLO 複查判出的類別名稱；沒有為 null。 */
    val recheckClass: String? = null,
    /** MobileNet 背景過濾的背景機率；沒有跑為 null。 */
    val pBackground: Float? = null,
    /** 否決或未判斷的原因（[RecheckReason] 的小寫名稱）；通過為 null。 */
    val rejectReason: String? = null,
)

/**
 * 候選事件的 AI 決定。
 * @property aiAccepted AI 是否判為流星（沒有分數時視為 true）。
 * @property save 是否保存片段（AI 接受，或設定為仍保存否決的片段）。
 * @property mlSkipped 沒有分數（沒有模型或推論失敗）。
 */
data class CandidateDecision(val aiAccepted: Boolean, val save: Boolean, val mlSkipped: Boolean)

/** 依流星分數 [score]（null 表示未判斷）、門檻與「否決仍保存」設定，決定候選事件的處置。 */
fun decideCandidate(score: Float?, threshold: Float, keepRejected: Boolean): CandidateDecision {
    val aiAccepted = score == null || score >= threshold
    return CandidateDecision(aiAccepted, aiAccepted || keepRejected, score == null)
}

/** MobileNet 背景過濾：背景機率達此值就否決（MetDetPy 的預設 gate 設定）。 */
const val GATE_BACKGROUND_THRESHOLD = 0.47f

/** YOLO 不可用、退回只用 MobileNet 時的流星機率門檻（不使用設定的 AI 門檻，那是 YOLO 分數的門檻）。 */
const val FALLBACK_METEOR_THRESHOLD = 0.4f

/** 未決事件等待複查結果的上限（毫秒）；超過就以 [RecheckReason.TIMEOUT] 視為未判斷。 */
const val RECHECK_TIMEOUT_MS = 60_000L

/** 複查佇列上限（不含正在處理的 1 個）。 */
const val RECHECK_QUEUE_CAPACITY = 16

/** 複查結果的否決或未判斷原因。名稱的小寫會寫進片段 JSON 的 `reject_reason`。 */
enum class RecheckReason {
    BACKGROUND, YOLO_NO_BOX, YOLO_OTHER_CLASS, LOW_SCORE, FLOOD,
    QUEUE_FULL, MODEL_MISSING, TIMEOUT, NO_STACK;

    /** 否決（有明確判斷）；其餘為未判斷。 */
    val isRejection: Boolean
        get() = when (this) {
            BACKGROUND, YOLO_NO_BOX, YOLO_OTHER_CLASS, LOW_SCORE, FLOOD -> true
            else -> false
        }

    val jsonName: String get() = name.lowercase()
}

/**
 * 複查結果。[accepted] 為 null 表示未判斷（沒有判斷出結果）。
 * @property score YOLO 分數；YOLO 跑過但沒有對應框為 0；沒跑 YOLO 的否決為 0；未判斷為 null。
 * @property cls YOLO 類別名稱；沒有為 null。
 * @property pBackground MobileNet 的背景機率；沒有為 null。
 */
data class RecheckResult(
    val accepted: Boolean?,
    val score: Float?,
    val cls: String?,
    val pBackground: Float?,
    val reason: RecheckReason?,
)

/**
 * YOLO 複查決策（MobileNet 背景過濾 → YOLO 類別與分數）。
 * - [pBackground] 不為 null 且達 [gateThre]：否決 BACKGROUND（分數 0，不跑 YOLO）。
 * - [yoloAvailable] 為 false：回傳 accepted = null，由呼叫端退回 [decideFallback]。
 * - 沒有對應框：YOLO_NO_BOX（分數 0）；類別不是 METEOR：YOLO_OTHER_CLASS；分數低於 [threshold]：LOW_SCORE。
 */
fun decideRecheck(
    pBackground: Float?,
    match: YoloBox?,
    yoloAvailable: Boolean,
    threshold: Float,
    gateThre: Float = GATE_BACKGROUND_THRESHOLD,
): RecheckResult {
    if (pBackground != null && pBackground >= gateThre) {
        return RecheckResult(false, 0f, null, pBackground, RecheckReason.BACKGROUND)
    }
    if (!yoloAvailable) return RecheckResult(null, null, null, pBackground, null)
    if (match == null) return RecheckResult(false, 0f, null, pBackground, RecheckReason.YOLO_NO_BOX)
    val name = YOLO_CLASSES.getOrNull(match.cls)
    return when {
        match.cls != 0 -> RecheckResult(false, match.score, name, pBackground, RecheckReason.YOLO_OTHER_CLASS)
        match.score < threshold -> RecheckResult(false, match.score, name, pBackground, RecheckReason.LOW_SCORE)
        else -> RecheckResult(true, match.score, name, pBackground, null)
    }
}

/**
 * YOLO 不可用時退回只用 MobileNet：[pMeteor]（流星機率）為 null 代表兩個模型都沒有（MODEL_MISSING，未判斷），
 * 否則 `pMeteor >= FALLBACK_METEOR_THRESHOLD` 判為流星。
 */
fun decideFallback(pMeteor: Float?, pBackground: Float? = null): RecheckResult =
    if (pMeteor == null) {
        RecheckResult(null, null, null, pBackground, RecheckReason.MODEL_MISSING)
    } else if (pMeteor >= FALLBACK_METEOR_THRESHOLD) {
        RecheckResult(true, pMeteor, null, pBackground, null)
    } else {
        RecheckResult(false, pMeteor, null, pBackground, RecheckReason.LOW_SCORE)
    }

/** 沒有判斷出結果（QUEUE_FULL、TIMEOUT、NO_STACK 等）的複查結果。 */
fun unjudged(reason: RecheckReason, pBackground: Float? = null) =
    RecheckResult(null, null, null, pBackground, reason)

/** 以洪水防護直接否決的複查結果。 */
fun floodRejected() = RecheckResult(false, 0f, null, null, RecheckReason.FLOOD)

/**
 * 依複查結果與「否決仍保存」設定決定處置：
 * - 否決：`aiAccepted = false`，`save = keepRejected`。
 * - 未判斷（accepted 為 null）：一律存檔，寫成 `accepted = true`、`mlSkipped = true`，避免遺失可能的流星。
 * - 通過：存檔。
 */
fun saveDecision(result: RecheckResult, keepRejected: Boolean): CandidateDecision = when (result.accepted) {
    true -> CandidateDecision(aiAccepted = true, save = true, mlSkipped = false)
    false -> CandidateDecision(aiAccepted = false, save = keepRejected, mlSkipped = false)
    null -> CandidateDecision(aiAccepted = true, save = true, mlSkipped = true)
}

/**
 * 候選洪水防護：[windowMs] 內的候選數超過 [maxCandidates] 就視為洪水（鏡頭移動或雲）。
 * 時間基準為事件的 startNs 換成毫秒（即時為相機時間軸，離線為影片 pts）。非執行緒安全。
 */
class FloodGuard(private val windowMs: Long = 10_000, private val maxCandidates: Int = 6) {
    private val times = ArrayDeque<Long>()

    /** 登記一個候選；回傳 true 代表洪水（此候選應略過 AI）。 */
    fun onCandidate(tsMs: Long): Boolean {
        times.addLast(tsMs)
        while (times.isNotEmpty() && times.first() < tsMs - windowMs) times.removeFirst()
        return times.size > maxCandidates
    }

    fun reset() = times.clear()
}

/** 候選外框長邊超過畫面寬的 60%，視為鏡頭移動或雲。[frameW] 與外框同一座標尺度。 */
fun boxTooLarge(boxW: Float, boxH: Float, frameW: Int): Boolean = max(boxW, boxH) > 0.6f * frameW

/** 分析影像座標換算成影片座標的倍率。 */
fun analysisToVideoScale(encoderWidth: Int, analysisWidth: Int): Float =
    if (analysisWidth > 0) encoderWidth.toFloat() / analysisWidth else 1f

/** 線段座標乘上 [factor]，換成影片座標。 */
fun scaleSegments(segments: List<LineSegment>, factor: Float): List<SegmentMeta> =
    segments.map { SegmentMeta(it.x1 * factor, it.y1 * factor, it.x2 * factor, it.y2 * factor) }

/**
 * 相機時間戳（奈秒）對應的牆鐘毫秒。
 * 時間戳來源為 REALTIME：`now − (elapsedRealtime − ts)`；否則以收到影格當下的時間近似。
 */
fun wallClockMillis(
    timestampNs: Long,
    nowWallMillis: Long,
    nowElapsedRealtimeNs: Long,
    timestampRealtime: Boolean,
): Long =
    if (timestampRealtime) nowWallMillis - (nowElapsedRealtimeNs - timestampNs) / 1_000_000L
    else nowWallMillis

/** 牆鐘與相機時間戳的差（毫秒）：`wall = offset + ts / 1e6`。 */
fun wallClockOffsetMs(
    timestampNs: Long,
    nowWallMillis: Long,
    nowElapsedRealtimeNs: Long,
    timestampRealtime: Boolean,
): Long = wallClockMillis(timestampNs, nowWallMillis, nowElapsedRealtimeNs, timestampRealtime) -
    timestampNs / 1_000_000L

/** 以 [offsetMs] 把樣本 pts（微秒）換成牆鐘毫秒。 */
fun wallMillisFromPtsUs(offsetMs: Long, ptsUs: Long): Long = offsetMs + ptsUs / 1000L

/** 常駐通知內文。 */
fun detectionNotificationText(clipsSaved: Int, candidates: Int): String =
    "已保存 $clipsSaved 個片段・候選 $candidates 個"

/** 自動停止理由的繁體中文說明。 */
fun stopReasonText(reason: StopReason): String = when (reason) {
    StopReason.LOW_BATTERY -> "電量過低"
    StopReason.OVERHEATED -> "手機過熱"
    StopReason.LOW_STORAGE -> "儲存空間不足"
}

/** 是否為自動停止（非使用者主動停止）。 */
fun isAutomaticStop(reason: String?): Boolean =
    reason != null && reason != MeteorEngine.REASON_USER

/** 組出片段的 JSON 中繼資料；事件偏移相對於片段第一個樣本的 pts。 */
fun buildClipMetadata(
    fileName: String,
    durationMs: Long,
    startEpochMillis: Long,
    firstPtsUs: Long,
    events: List<EventInfo>,
    camera: CameraMeta,
    appVersion: String,
): ClipMetadata = ClipMetadata(
    file = fileName,
    startTime = formatIsoTime(startEpochMillis),
    durationMs = durationMs,
    events = events.map {
        EventMeta(
            startOffsetMs = ((it.startNs / 1000L - firstPtsUs) / 1000L).coerceAtLeast(0L),
            durationMs = (it.endNs - it.startNs) / 1_000_000L,
            segments = it.segments,
            peakBrightness = it.peakBrightness,
            mlScore = it.mlScore,
            mlSkipped = it.mlSkipped,
            accepted = it.accepted,
            recheckClass = it.recheckClass,
            pBackground = it.pBackground,
            rejectReason = it.rejectReason,
        )
    },
    camera = camera,
    appVersion = appVersion,
)

/** 開始偵測前預留的分段空間（段數）：3 段已完成、1 段錄製中，再加上待剪片段暫時多留的分段。 */
const val SEGMENT_RESERVE_COUNT = 6

/** 預留給分段檔的位元組數：有效位元率（HDR 乘上係數）× 每段秒數 ÷ 8 × [SEGMENT_RESERVE_COUNT]。 */
fun segmentReserveBytes(bitrate: Int, hdr: Boolean, segmentMinutes: Int): Long =
    effectiveBitrate(bitrate, hdr).toLong() * segmentMinutes * 60L / 8L * SEGMENT_RESERVE_COUNT

/** 空間不足時顯示的訊息；至少需要 [neededBytes]，以 MB 無條件進位。 */
fun insufficientStorageMessage(neededBytes: Long): String =
    "儲存空間不足，至少需要 ${(neededBytes + 1_048_575L) / 1_048_576L} MB"
