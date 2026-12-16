package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.detect.LineSegment
import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipMetadata
import com.gordonpow.meteorcam.encode.EventMeta
import com.gordonpow.meteorcam.encode.SegmentMeta
import com.gordonpow.meteorcam.encode.formatIsoTime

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
        )
    },
    camera = camera,
    appVersion = appVersion,
)
