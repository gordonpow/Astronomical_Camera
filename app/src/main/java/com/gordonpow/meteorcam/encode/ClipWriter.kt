package com.gordonpow.meteorcam.encode

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log

/** 已存檔的片段。[jsonUri] 為 null 代表中繼資料寫入失敗（影片仍然有效）。 */
data class SavedClip(
    val videoUri: Uri,
    val jsonUri: Uri?,
    val fileName: String,
    val durationMs: Long,
)

private const val JSON_TAG = "ClipWriter"

/**
 * 在 `Documents/MeteorCam` 寫入 `$base.json`。寫入前先刪除同名舊檔（刪不掉就忽略），
 * 避免 MediaStore 自動改名而與影片主檔名對不上；插入後若實際檔名不同會記 log。
 */
internal fun writeClipJson(resolver: ContentResolver, base: String, text: String): Uri? {
    val name = "$base.json"
    val relPath = "${Environment.DIRECTORY_DOCUMENTS}/MeteorCam"
    runCatching {
        resolver.delete(
            MediaStore.Files.getContentUri("external"),
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ? AND ${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(name, "$relPath%"),
        )
    }
    val values = ContentValues().apply {
        put(MediaStore.Files.FileColumns.DISPLAY_NAME, name)
        put(MediaStore.Files.FileColumns.MIME_TYPE, "application/json")
        put(MediaStore.Files.FileColumns.RELATIVE_PATH, relPath)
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
    runCatching {
        resolver.query(uri, arrayOf(MediaStore.Files.FileColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && c.getString(0) != name) {
                Log.w(JSON_TAG, "JSON 檔名被改為 ${c.getString(0)}，預期 $name")
            }
        }
    }
    return uri
}
