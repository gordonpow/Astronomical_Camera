package com.gordonpow.meteorcam.encode

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 已存檔的片段。[jsonUri] 為 null 代表中繼資料寫入失敗（影片仍然有效）。 */
data class SavedClip(
    val videoUri: Uri,
    val jsonUri: Uri?,
    val fileName: String,
    val durationMs: Long,
)

/** 把編碼樣本用 MediaMuxer 寫成 MediaStore 的 MP4，並在 Documents 下寫對應 JSON。 */
class ClipWriter(context: Context) {
    private val resolver = context.applicationContext.contentResolver

    suspend fun write(
        samples: List<EncodedSample>,
        format: MediaFormat,
        orientationDegrees: Int,
        startEpochMillis: Long,
        buildMetadata: (fileName: String, durationMs: Long) -> ClipMetadata,
    ): Result<SavedClip> = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("沒有可寫入的樣本"))
        }
        val base = "meteor_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(startEpochMillis))
        val fileName = "$base.mp4"
        val firstPts = samples.first().ptsUs
        val durationMs = ((samples.last().ptsUs - firstPts) / 1000L).coerceAtLeast(0L)

        val videoUri = writeVideo(samples, format, orientationDegrees, startEpochMillis, fileName)
            .getOrElse { return@withContext Result.failure(it) }

        val jsonUri = try {
            writeJson(base, buildMetadata(fileName, durationMs).toJson())
        } catch (e: Exception) {
            Log.w(TAG, "寫入 JSON 失敗，保留影片：$fileName", e)
            null
        }
        Result.success(SavedClip(videoUri, jsonUri, fileName, durationMs))
    }

    private fun writeVideo(
        samples: List<EncodedSample>,
        format: MediaFormat,
        orientationDegrees: Int,
        startEpochMillis: Long,
        fileName: String,
    ): Result<Uri> {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MeteorCam")
            put(MediaStore.Video.Media.DATE_TAKEN, startEpochMillis)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        var uri: Uri? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return Result.failure(IllegalStateException("無法建立 MediaStore 項目"))
            resolver.openFileDescriptor(uri, "rw").use { pfd ->
                requireNotNull(pfd) { "無法開啟檔案描述元" }
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val m = muxer!!
                m.setOrientationHint(orientationDegrees)
                val track = m.addTrack(format)
                m.start()
                muxerStarted = true
                val info = MediaCodec.BufferInfo()
                val base = samples.first().ptsUs
                for (s in samples) {
                    info.set(
                        0,
                        s.data.size,
                        s.ptsUs - base,
                        if (s.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                    )
                    m.writeSampleData(track, ByteBuffer.wrap(s.data), info)
                }
                m.stop()
                muxerStarted = false
                m.release()
                muxer = null
            }
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return Result.success(uri)
        } catch (e: Exception) {
            Log.e(TAG, "寫入影片失敗：$fileName", e)
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            return Result.failure(e)
        }
    }

    private fun writeJson(base: String, text: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Files.FileColumns.DISPLAY_NAME, "$base.json")
            put(MediaStore.Files.FileColumns.MIME_TYPE, "application/json")
            put(MediaStore.Files.FileColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/MeteorCam")
        }
        val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return null
        try {
            resolver.openOutputStream(uri, "wt").use { out ->
                requireNotNull(out) { "無法開啟輸出串流" }
                out.write(text.toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri
    }

    private companion object {
        const val TAG = "ClipWriter"
    }
}
