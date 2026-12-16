package com.gordonpow.meteorcam.encode

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Serializable
data class SegmentMeta(
    @SerialName("x1") val x1: Float,
    @SerialName("y1") val y1: Float,
    @SerialName("x2") val x2: Float,
    @SerialName("y2") val y2: Float,
)

@Serializable
data class EventMeta(
    @SerialName("start_offset_ms") val startOffsetMs: Long,
    @SerialName("duration_ms") val durationMs: Long,
    @SerialName("segments") val segments: List<SegmentMeta>,
    @SerialName("peak_brightness") val peakBrightness: Float,
    @SerialName("ml_score") val mlScore: Float?,
    @SerialName("ml_skipped") val mlSkipped: Boolean,
    @SerialName("accepted") val accepted: Boolean,
    /** YOLO 複查判出的類別名稱；沒有為 null（舊片段沒有此欄位）。 */
    @SerialName("recheck_class") val recheckClass: String? = null,
    /** MobileNet 背景過濾的背景機率；沒有為 null。 */
    @SerialName("p_background") val pBackground: Float? = null,
    /** 否決或未判斷的原因：background、yolo_no_box、yolo_other_class、low_score、flood、queue_full、model_missing、timeout、no_stack；通過為 null。 */
    @SerialName("reject_reason") val rejectReason: String? = null,
)

@Serializable
data class CameraMeta(
    @SerialName("exposure_ns") val exposureNs: Long,
    @SerialName("iso") val iso: Int,
    @SerialName("manual") val manual: Boolean,
    @SerialName("width") val width: Int,
    @SerialName("height") val height: Int,
    @SerialName("fps") val fps: Int,
    @SerialName("orientation_degrees") val orientationDegrees: Int,
)

@Serializable
data class SourceMeta(
    /** 來源影片顯示名稱。 */
    @SerialName("file") val file: String,
    /** 片段第一個樣本在來源影片中的時間（毫秒）。 */
    @SerialName("clip_start_ms") val clipStartMs: Long,
)

@Serializable
data class ClipMetadata(
    @SerialName("file") val file: String,
    @SerialName("start_time") val startTime: String,
    @SerialName("duration_ms") val durationMs: Long,
    @SerialName("events") val events: List<EventMeta>,
    @SerialName("camera") val camera: CameraMeta,
    @SerialName("app_version") val appVersion: String,
    /** 匯入影片剪出的片段才有；即時拍攝為 null。 */
    @SerialName("source") val source: SourceMeta? = null,
)

private val metadataJson = Json {
    prettyPrint = true
    explicitNulls = true
    encodeDefaults = true
}

/** 轉成排版過的 JSON；null 欄位（例如 ml_score）也會輸出。 */
fun ClipMetadata.toJson(): String = metadataJson.encodeToString(this)

private val isoFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")

/** 毫秒時間戳轉 ISO 8601 字串（含時區位移），例如 2026-12-15T22:31:05.123+08:00。 */
fun formatIsoTime(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    isoFormatter.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
