package com.gordonpow.meteorcam.training

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val CSV_HEADER = "id,label,ml_score,accepted,timestamp"

/** 組出 labels.csv 內容（欄位值不含逗號，不需引號跳脫）。 */
fun buildLabelsCsv(samples: List<SampleMeta>): String {
    val sb = StringBuilder(CSV_HEADER).append('\n')
    for (m in samples) {
        sb.append(m.id).append(',')
            .append(m.label.csv).append(',')
            .append(m.mlScore?.toString() ?: "").append(',')
            .append(m.accepted).append(',')
            .append(m.timestamp).append('\n')
    }
    return sb.toString()
}

object TrainingExporter {
    /** 匯出 zip 到 [target]；回傳匯出的樣本數。 */
    suspend fun export(
        store: TrainingSampleStore,
        target: Uri,
        context: Context,
        includeUnlabeled: Boolean = true,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val samples = store.list().filter { includeUnlabeled || it.meta.label != SampleLabel.UNLABELED }
            val out = context.contentResolver.openOutputStream(target)
                ?: error("無法開啟輸出位置")
            ZipOutputStream(out.buffered()).use { zip ->
                for (s in samples) {
                    addFile(zip, "samples/${s.meta.id}/input.png", s.inputFile)
                    s.roiFile?.let { addFile(zip, "samples/${s.meta.id}/roi.png", it) }
                    addFile(zip, "samples/${s.meta.id}/stack.jpg", s.stackFile)
                }
                zip.putNextEntry(ZipEntry("labels.csv"))
                zip.write(buildLabelsCsv(samples.map { it.meta }).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            samples.size
        }
    }

    private fun addFile(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }
}
