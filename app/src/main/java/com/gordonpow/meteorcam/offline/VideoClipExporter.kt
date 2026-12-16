package com.gordonpow.meteorcam.offline

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipMetadata
import com.gordonpow.meteorcam.encode.EventMeta
import com.gordonpow.meteorcam.encode.SourceMeta
import com.gordonpow.meteorcam.encode.formatIsoTime
import com.gordonpow.meteorcam.encode.toJson
import com.gordonpow.meteorcam.encode.writeClipJson
import com.gordonpow.meteorcam.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 片段範圍（微秒），夾在 [0, durationUs]；[durationUs] <= 0 視為未知，只夾下界。 */
fun clipRange(eventStartUs: Long, eventEndUs: Long, preSeconds: Int, postSeconds: Int, durationUs: Long): LongRange {
    val start = max(0L, eventStartUs - preSeconds * 1_000_000L)
    var end = eventEndUs + postSeconds * 1_000_000L
    if (durationUs > 0) end = min(end, durationUs)
    if (end < start) end = start
    return start..end
}

/** 匯入片段的主檔名（不含副檔名）。 */
fun importedClipBaseName(sourceDisplayName: String, eventStartUs: Long): String {
    val dot = sourceDisplayName.lastIndexOf('.')
    val stem = if (dot >= 0) sourceDisplayName.substring(0, dot) else sourceDisplayName
    var name = stem.replace(Regex("[^A-Za-z0-9_-]"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')
    if (name.length > 40) name = name.substring(0, 40).trim('_')
    if (name.isEmpty()) name = "video"
    return "meteor_${name}_${String.format(Locale.US, "%08d", eventStartUs / 1000)}ms"
}

/** 解析 [MediaMetadataRetriever.METADATA_KEY_DATE]（例如 "20261215T213000.000Z"）；失敗回傳 null。 */
fun parseVideoDate(text: String?): Long? {
    if (text.isNullOrBlank()) return null
    for (pattern in listOf("yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss'Z'")) {
        try {
            val f = SimpleDateFormat(pattern, Locale.US)
            f.timeZone = TimeZone.getTimeZone("UTC")
            f.isLenient = false
            val ms = f.parse(text.trim())?.time ?: continue
            // 有些手機寫 1904（QuickTime 時間起點）
            return if (ms < MIN_VALID_DATE_MS) null else ms
        } catch (e: Exception) {
            // 試下一種格式
        }
    }
    return null
}

private const val MIN_VALID_DATE_MS = 31_536_000_000L // 1971-01-01 UTC

/** 匯出結果。[audioDropped] 為 true 代表原始聲音無法放進 MP4，輸出為無聲片段。 */
data class ExportOutcome(val fileName: String, val videoUri: Uri, val jsonUri: Uri?, val audioDropped: Boolean)

private class ExportFailure(message: String) : Exception(message)

/** 直接剪原始影片（不重新編碼）成 MP4，存進 MediaStore `Movies/MeteorCam` 並寫 JSON。 */
class VideoClipExporter(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    suspend fun export(
        source: Uri,
        sourceName: String,
        event: OfflineEvent,
        report: OfflineReport,
        settings: AppSettings,
        appVersion: String,
    ): Result<ExportOutcome> = withContext(Dispatchers.IO) {
        val s = settings.validated()
        val eventStartUs = (event.startSec * 1e6).toLong()
        val eventEndUs = (event.endSec * 1e6).toLong()
        val range = clipRange(eventStartUs, eventEndUs, s.preSeconds, s.postSeconds, report.durationUs)

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var uri: Uri? = null
        try {
            try {
                extractor.setDataSource(app, source, null)
            } catch (e: Exception) {
                throw ExportFailure("無法讀取來源影片")
            }
            var vTrack = -1
            var aTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (vTrack < 0 && mime.startsWith("video/")) vTrack = i
                else if (aTrack < 0 && mime.startsWith("audio/")) aTrack = i
            }
            if (vTrack < 0) throw ExportFailure("找不到影片軌")
            val vFormat = extractor.getTrackFormat(vTrack)

            // 先只選影片軌，定位到範圍起點之前最近的關鍵影格
            extractor.selectTrack(vTrack)
            extractor.seekTo(range.first, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val syncUs = extractor.sampleTime
            if (syncUs < 0) throw ExportFailure("無法定位影片")
            if (aTrack >= 0) {
                extractor.selectTrack(aTrack)
                extractor.seekTo(syncUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val videoDate = parseVideoDate(readVideoDate(source))
            val dateTaken = (videoDate ?: System.currentTimeMillis()) + syncUs / 1000L
            val expectedName = importedClipBaseName(sourceName, eventStartUs) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, expectedName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MeteorCam")
                put(MediaStore.Video.Media.DATE_TAKEN, dateTaken)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val inserted = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw ExportFailure("無法建立 MediaStore 項目")
            uri = inserted
            val actualName = queryDisplayName(inserted) ?: expectedName

            var audioDropped = false
            var lastVideoPtsUs = 0L
            var videoCount = 0
            resolver.openFileDescriptor(inserted, "rw").use { pfd ->
                requireNotNull(pfd) { "無法開啟檔案描述元" }
                val m = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = m
                m.setOrientationHint(report.rotationDegrees)
                val outV = try {
                    m.addTrack(vFormat)
                } catch (e: Exception) {
                    throw ExportFailure("此影片格式無法剪成 MP4")
                }
                var outA = -1
                var aSelected = aTrack >= 0
                if (aTrack >= 0) {
                    try {
                        outA = m.addTrack(extractor.getTrackFormat(aTrack))
                    } catch (e: Exception) {
                        audioDropped = true
                        aSelected = false
                        extractor.unselectTrack(aTrack)
                    }
                }
                m.start()
                muxerStarted = true

                var capacity = max(
                    if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                    1 shl 20,
                )
                var buf = ByteBuffer.allocateDirect(capacity)
                val info = MediaCodec.BufferInfo()
                val softEnd = range.last + SOFT_EXTEND_US
                val hardEnd = range.last + HARD_EXTEND_US
                var n = 0
                while (true) {
                    if (++n % 30 == 0) coroutineContext.ensureActive()
                    val idx = extractor.sampleTrackIndex
                    if (idx < 0) break
                    val size = extractor.sampleSize
                    if (size > capacity) {
                        capacity = size.toInt()
                        buf = ByteBuffer.allocateDirect(capacity)
                    }
                    val t = extractor.sampleTime
                    val flags = extractor.sampleFlags
                    val isSync = flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                    if (idx == vTrack) {
                        if (t > hardEnd) break
                        if (t > range.last && isSync) break
                        if (t < syncUs || t > softEnd) {
                            extractor.advance()
                            continue
                        }
                        buf.clear()
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) break
                        info.set(0, read, t - syncUs, if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        m.writeSampleData(outV, buf, info)
                        videoCount++
                        if (t - syncUs > lastVideoPtsUs) lastVideoPtsUs = t - syncUs
                    } else if (idx == aTrack && aSelected) {
                        if (t < syncUs || t > softEnd) {
                            extractor.advance()
                            continue
                        }
                        buf.clear()
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) break
                        info.set(0, read, t - syncUs, 0)
                        m.writeSampleData(outA, buf, info)
                    }
                    extractor.advance()
                }
                if (videoCount == 0) throw ExportFailure("片段沒有影格")
                m.stop()
                muxerStarted = false
                m.release()
                muxer = null
            }
            resolver.update(
                inserted,
                ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                null, null,
            )
            uri = null // 已完成，之後不再清理

            val base = actualName.removeSuffix(".mp4")
            val metadata = ClipMetadata(
                file = actualName,
                startTime = formatIsoTime(dateTaken),
                durationMs = lastVideoPtsUs / 1000L,
                events = listOf(
                    EventMeta(
                        startOffsetMs = ((eventStartUs - syncUs) / 1000L).coerceAtLeast(0L),
                        durationMs = event.durationMs,
                        segments = event.segments,
                        peakBrightness = event.peakBrightness,
                        mlScore = event.mlScore,
                        mlSkipped = event.mlSkipped,
                        accepted = event.accepted == true,
                    ),
                ),
                camera = CameraMeta(
                    exposureNs = 0, iso = 0, manual = false,
                    width = report.videoWidth, height = report.videoHeight,
                    fps = report.videoFps.roundToInt(),
                    orientationDegrees = report.rotationDegrees,
                ),
                appVersion = appVersion,
                source = SourceMeta(sourceName, syncUs / 1000L),
            )
            val jsonUri = try {
                writeClipJson(resolver, base, metadata.toJson())
            } catch (e: Exception) {
                Log.w(TAG, "寫入 JSON 失敗，保留影片：$actualName", e)
                null
            }
            Result.success(ExportOutcome(actualName, inserted, jsonUri, audioDropped))
        } catch (e: CancellationException) {
            cleanup(muxer, muxerStarted, uri)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "匯出片段失敗", e)
            cleanup(muxer, muxerStarted, uri)
            Result.failure(if (e is ExportFailure) e else ExportFailure("匯出失敗：${e.message ?: e.javaClass.simpleName}"))
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun cleanup(muxer: MediaMuxer?, started: Boolean, uri: Uri?) {
        runCatching { if (started) muxer?.stop() }
        runCatching { muxer?.release() }
        uri?.let { runCatching { resolver.delete(it, null, null) } }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    private fun readVideoDate(source: Uri): String? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(app, source)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    private companion object {
        const val TAG = "VideoClipExporter"
        const val SOFT_EXTEND_US = 3_000_000L
        const val HARD_EXTEND_US = 10_000_000L
    }
}
