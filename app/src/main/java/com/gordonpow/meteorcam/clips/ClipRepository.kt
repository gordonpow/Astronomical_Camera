package com.gordonpow.meteorcam.clips

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.gordonpow.meteorcam.encode.ClipMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** 片段列表項目。[metadata] 為 null 代表 JSON 不存在或無法解析。 */
data class ClipItem(
    val uri: Uri,
    val fileName: String,
    val dateTakenMillis: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val metadata: ClipMetadata?,
    val jsonUri: Uri?,
    val dateModifiedSeconds: Long = 0,
) {
    /** 縮圖快取鍵：檔案內容改變（修改時間或大小不同）就換鍵。 */
    val thumbnailKey: String get() = "$uri|$dateModifiedSeconds|$sizeBytes"
}

sealed interface DeleteResult {
    data class Deleted(val count: Int) : DeleteResult
    data class NeedsUserConsent(val intentSender: IntentSender) : DeleteResult
}

private val parseJson = Json { ignoreUnknownKeys = true }

/** 解析片段 JSON；空白、格式錯誤或欄位缺漏時回傳 null。 */
fun parseClipMetadata(text: String): ClipMetadata? =
    try {
        parseJson.decodeFromString(ClipMetadata.serializer(), text)
    } catch (e: Exception) {
        null
    }

/**
 * 縮圖取樣時間（微秒）：第一個事件的 `start_offset_ms + duration_ms / 2`；
 * 沒有事件時取影片中間。結果夾在 0..影片長度內；[durationMs] 不明（<= 0）時以 0 起算。
 */
internal fun thumbnailTimeUs(metadata: ClipMetadata?, durationMs: Long): Long {
    val first = metadata?.events?.firstOrNull()
    val ms = if (first != null) first.startOffsetMs + first.durationMs / 2 else durationMs / 2
    return ms.coerceIn(0L, durationMs.coerceAtLeast(0L)) * 1000L
}

class ClipRepository(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    suspend fun list(): List<ClipItem> = withContext(Dispatchers.IO) {
        val jsons = queryJsonUris()
        val items = mutableListOf<ClipItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
        )
        try {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Movies/MeteorCam%"),
                "${MediaStore.Video.Media.DATE_TAKEN} DESC",
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val iTaken = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_TAKEN)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val iModified = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                while (c.moveToNext()) {
                    val name = c.getString(iName) ?: continue
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(iId))
                    val taken = if (c.isNull(iTaken) || c.getLong(iTaken) == 0L) {
                        c.getLong(iAdded) * 1000L
                    } else {
                        c.getLong(iTaken)
                    }
                    val jsonUri = jsons[name.substringBeforeLast('.') + ".json"]
                    items += ClipItem(
                        uri = uri,
                        fileName = name,
                        dateTakenMillis = taken,
                        durationMs = c.getLong(iDur),
                        sizeBytes = c.getLong(iSize),
                        metadata = jsonUri?.let { readMetadata(it) },
                        jsonUri = jsonUri,
                        dateModifiedSeconds = c.getLong(iModified),
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "查詢片段失敗", e)
        }
        items.sortedByDescending { it.dateTakenMillis }
    }

    /** 查出 Documents/MeteorCam 下本 APP 可見的 JSON，鍵為檔名。 */
    private fun queryJsonUris(): Map<String, Uri> {
        val result = mutableMapOf<String, Uri>()
        val filesUri = MediaStore.Files.getContentUri("external")
        try {
            resolver.query(
                filesUri,
                arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME),
                "${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("Documents/MeteorCam%", "%.json"),
                null,
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val name = c.getString(iName) ?: continue
                    result[name] = ContentUris.withAppendedId(filesUri, c.getLong(iId))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "查詢 JSON 失敗", e)
        }
        return result
    }

    private fun readMetadata(uri: Uri): ClipMetadata? =
        try {
            resolver.openInputStream(uri)?.use { parseClipMetadata(it.readBytes().toString(Charsets.UTF_8)) }
        } catch (e: Exception) {
            Log.w(TAG, "讀取 JSON 失敗：$uri", e)
            null
        }

    /**
     * 產生片段縮圖（需在 IO 執行緒呼叫）：優先取第一個事件的畫面，失敗才退回系統縮圖。
     * 結果縮小到寬高都不超過 [size]（保持比例）。
     */
    fun loadThumbnail(item: ClipItem, size: Size): Bitmap? =
        frameThumbnail(item, size) ?: loadSystemThumbnail(item.uri, size)

    private fun frameThumbnail(item: ClipItem, size: Size): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(appContext, item.uri)
            val timeUs = thumbnailTimeUs(item.metadata, item.durationMs)
            val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val scale = minOf(size.width.toFloat() / frame.width, size.height.toFloat() / frame.height, 1f)
            val result = if (scale >= 1f) {
                frame
            } else {
                val w = (frame.width * scale).toInt().coerceAtLeast(1)
                val h = (frame.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(frame, w, h, true).also { if (it !== frame) frame.recycle() }
            }
            // 解碼器有時回傳全黑畫面，視為失敗，讓外層退回系統縮圖
            if (isNearlyBlack(sampleLuma(result))) {
                result.recycle()
                null
            } else {
                result
            }
        } catch (e: Exception) {
            Log.w(TAG, "取得影格縮圖失敗：${item.uri}", e)
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 在 16×16 格點取樣，回傳各點的像素值（ARGB）。 */
    private fun sampleLuma(bmp: Bitmap): IntArray {
        val n = 16
        val out = IntArray(n * n)
        for (j in 0 until n) for (i in 0 until n) {
            val x = ((i + 0.5f) * bmp.width / n).toInt().coerceIn(0, bmp.width - 1)
            val y = ((j + 0.5f) * bmp.height / n).toInt().coerceIn(0, bmp.height - 1)
            out[j * n + i] = bmp.getPixel(x, y)
        }
        return out
    }

    private fun loadSystemThumbnail(uri: Uri, size: Size): Bitmap? =
        try {
            resolver.loadThumbnail(uri, size, null)
        } catch (e: Exception) {
            Log.w(TAG, "載入縮圖失敗：$uri", e)
            null
        }

    suspend fun delete(items: List<ClipItem>): DeleteResult = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext DeleteResult.Deleted(0)
        var count = 0
        val needConsent = mutableListOf<Uri>()
        for (item in items) {
            try {
                if (resolver.delete(item.uri, null, null) > 0) count++
                item.jsonUri?.let { runCatching { resolver.delete(it, null, null) } }
            } catch (e: RecoverableSecurityException) {
                // API 29 逐項處理，需使用者同意時立即回傳
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    return@withContext DeleteResult.NeedsUserConsent(e.userAction.actionIntent.intentSender)
                }
                needConsent += listOfNotNull(item.uri, item.jsonUri)
            } catch (e: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    needConsent += listOfNotNull(item.uri, item.jsonUri)
                } else {
                    Log.w(TAG, "刪除失敗：${item.fileName}", e)
                }
            } catch (e: Exception) {
                Log.w(TAG, "刪除失敗：${item.fileName}", e)
            }
        }
        if (needConsent.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val pi = MediaStore.createDeleteRequest(resolver, needConsent)
            return@withContext DeleteResult.NeedsUserConsent(pi.intentSender)
        }
        DeleteResult.Deleted(count)
    }

    /** API 29 使用者同意刪除影片後，補刪對應的 JSON。 */
    suspend fun deleteJsonFor(item: ClipItem) {
        val uri = item.jsonUri ?: return
        withContext(Dispatchers.IO) {
            try {
                resolver.delete(uri, null, null)
            } catch (e: Exception) {
                Log.w(TAG, "刪除 JSON 失敗：${item.fileName}", e)
            }
        }
    }

    private companion object {
        const val TAG = "ClipRepository"
    }
}

/** 取樣像素（ARGB）的平均亮度小於 [threshold] 視為幾乎全黑；空陣列視為全黑。 */
internal fun isNearlyBlack(pixels: IntArray, threshold: Double = 3.0): Boolean {
    if (pixels.isEmpty()) return true
    var sum = 0.0
    for (p in pixels) {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        sum += 0.299 * r + 0.587 * g + 0.114 * b
    }
    return sum / pixels.size < threshold
}
