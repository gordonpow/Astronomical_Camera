package com.gordonpow.meteorcam.encode

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

/** 在 `Movies/MeteorCam` 建立、完成與清理 MediaStore 影片項目的共用步驟。 */
internal object MediaStoreVideo {
    /** 插入一個 `IS_PENDING=1` 的影片項目；失敗回傳 null。 */
    fun insertPending(resolver: ContentResolver, displayName: String, dateTakenMillis: Long): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MeteorCam")
            put(MediaStore.Video.Media.DATE_TAKEN, dateTakenMillis)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    /** 查回 MediaStore 實際使用的檔名（可能被改名）；查不到回傳 null。 */
    fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** 寫完後把 `IS_PENDING` 改回 0。 */
    fun finish(resolver: ContentResolver, uri: Uri) {
        resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
    }

    /** 失敗或取消時刪除項目，忽略刪除時的錯誤。 */
    fun discard(resolver: ContentResolver, uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
    }
}
