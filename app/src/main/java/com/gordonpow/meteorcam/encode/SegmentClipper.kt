package com.gordonpow.meteorcam.encode

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * 從分段檔剪出 `[startUs, endUs]`（絕對 pts）成一個片段，存進 `Movies/MeteorCam` 並寫 JSON。
 * 直接複製壓縮樣本（不重新編碼）；跨段時依序接起來，時間軸連續。
 */
class SegmentClipper(context: Context) {
    private val resolver = context.applicationContext.contentResolver

    suspend fun clip(
        segments: List<Segment>,
        startUs: Long,
        endUs: Long,
        orientationDegrees: Int,
        startEpochMillis: (firstPtsUs: Long) -> Long,
        buildMetadata: (fileName: String, durationMs: Long, firstPtsUs: Long) -> ClipMetadata,
    ): Result<SavedClip> = withContext(Dispatchers.IO) {
        val selected = selectSegments(segments, startUs, endUs)
        if (selected.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("沒有涵蓋範圍的分段"))
        }
        if (selected.first().firstPtsUs > startUs || selected.last().lastPtsUs < endUs) {
            Log.w(TAG, "分段無法完整涵蓋範圍，剪出可用的部分：$startUs..$endUs")
        }
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var uri: Uri? = null
        try {
            // 先開第一段並 seek，取得第一個樣本的絕對 pts（檔名與拍攝時間要用到）
            val first = selected.first()
            var ex = MediaExtractor().also { extractor = it }
            ex.setDataSource(first.file.path)
            val vTrack = findVideoTrack(ex)
            check(vTrack >= 0) { "分段沒有影片軌" }
            val format = ex.getTrackFormat(vTrack)
            ex.selectTrack(vTrack)
            ex.seekTo(maxOf(0L, startUs - first.firstPtsUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val firstSampleTime = ex.sampleTime
            check(firstSampleTime >= 0) { "無法定位分段" }
            val firstPtsUs = firstSampleTime + first.firstPtsUs

            val epoch = startEpochMillis(firstPtsUs)
            val base = "meteor_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(epoch))
            val expectedName = "$base.mp4"
            val inserted = MediaStoreVideo.insertPending(resolver, expectedName, epoch)
                ?: throw IllegalStateException("無法建立 MediaStore 項目")
            uri = inserted
            val actualName = MediaStoreVideo.queryDisplayName(resolver, inserted) ?: expectedName

            var lastOutUs = -1L
            var written = 0
            resolver.openFileDescriptor(inserted, "rw").use { pfd ->
                requireNotNull(pfd) { "無法開啟檔案描述元" }
                val m = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = m
                m.setOrientationHint(orientationDegrees)
                val outTrack = m.addTrack(format)
                m.start()
                muxerStarted = true

                var capacity = maxOf(
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                    1 shl 20,
                )
                var buf = ByteBuffer.allocateDirect(capacity)
                val bufInfo = MediaCodec.BufferInfo()
                var n = 0
                var reachedEnd = false
                for ((i, seg) in selected.withIndex()) {
                    if (i > 0) {
                        // 之後各段從開頭（關鍵影格）讀起
                        runCatching { ex.release() }
                        ex = MediaExtractor().also { extractor = it }
                        ex.setDataSource(seg.file.path)
                        val t = findVideoTrack(ex)
                        check(t >= 0) { "分段沒有影片軌" }
                        ex.selectTrack(t)
                    }
                    while (true) {
                        if (++n % 30 == 0) coroutineContext.ensureActive()
                        val sampleTime = ex.sampleTime
                        if (sampleTime < 0) break
                        val abs = sampleTime + seg.firstPtsUs
                        if (abs > endUs) {
                            reachedEnd = true
                            break
                        }
                        val size = ex.sampleSize
                        if (size > capacity) {
                            capacity = size.toInt()
                            buf = ByteBuffer.allocateDirect(capacity)
                        }
                        buf.clear()
                        val read = ex.readSampleData(buf, 0)
                        if (read < 0) break
                        var out = abs - firstPtsUs
                        if (out <= lastOutUs) out = lastOutUs + 1
                        val isSync = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        bufInfo.set(0, read, out, if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        m.writeSampleData(outTrack, buf, bufInfo)
                        lastOutUs = out
                        written++
                        ex.advance()
                    }
                    if (reachedEnd) break
                }
                check(written > 0) { "片段沒有影格" }
                m.stop()
                muxerStarted = false
                m.release()
                muxer = null
            }
            MediaStoreVideo.finish(resolver, inserted)
            uri = null // 已完成，之後不再清理

            val durationMs = (lastOutUs / 1000L).coerceAtLeast(0L)
            val jsonUri = try {
                writeClipJson(resolver, actualName.removeSuffix(".mp4"), buildMetadata(actualName, durationMs, firstPtsUs).toJson())
            } catch (e: Exception) {
                Log.w(TAG, "寫入 JSON 失敗，保留影片：$actualName", e)
                null
            }
            Result.success(SavedClip(inserted, jsonUri, actualName, durationMs))
        } catch (e: CancellationException) {
            cleanup(muxer, muxerStarted, uri)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "剪出片段失敗", e)
            cleanup(muxer, muxerStarted, uri)
            Result.failure(e)
        } finally {
            runCatching { extractor?.release() }
        }
    }

    private fun cleanup(muxer: MediaMuxer?, started: Boolean, uri: Uri?) {
        runCatching { if (started) muxer?.stop() }
        runCatching { muxer?.release() }
        uri?.let { MediaStoreVideo.discard(resolver, it) }
    }

    private fun findVideoTrack(ex: MediaExtractor): Int {
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) return i
        }
        return -1
    }

    private companion object {
        const val TAG = "SegmentClipper"
    }
}
