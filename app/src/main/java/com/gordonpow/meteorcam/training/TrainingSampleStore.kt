package com.gordonpow.meteorcam.training

import android.content.Context
import com.gordonpow.meteorcam.detect.CandidateEvent
import com.gordonpow.meteorcam.detect.EventImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 訓練樣本標籤；[csv] 為匯出 labels.csv 的字串。 */
enum class SampleLabel(val csv: String) {
    METEOR("meteor"),
    NOT_METEOR("not_meteor"),
    UNLABELED("unlabeled"),
}

/** 存成 meta.json 的樣本中繼資料。 */
@Serializable
data class SampleMeta(
    val id: String,
    /** ISO 8601（含時區）。 */
    val timestamp: String,
    val epochMillis: Long,
    val mlScore: Float?,
    val accepted: Boolean,
    val label: SampleLabel,
    val durationMs: Long,
    val frameCount: Int,
)

/** 一筆已存的訓練樣本。 */
data class TrainingSample(
    val meta: SampleMeta,
    val stackFile: File,
    val inputFile: File,
    /** 模型輸入圖（224x224 灰階 PNG）；舊樣本沒有，為 null。 */
    val roiFile: File? = null,
)

/**
 * 訓練樣本儲存：`filesDir/training/<id>/{input.png, roi.png, stack.jpg, meta.json}`（roi.png 為選用，舊樣本沒有）。
 * 寫入先進暫存資料夾再改名，避免當機留下不完整樣本。
 */
class TrainingSampleStore(context: Context) {
    private val root = File(context.filesDir, "training")
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    suspend fun save(
        images: EventImages,
        event: CandidateEvent,
        epochMillis: Long,
        mlScore: Float?,
        accepted: Boolean,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val zoned = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
            val id = ID_FORMAT.format(zoned) + "_" + event.id
            val meta = SampleMeta(
                id = id,
                timestamp = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zoned),
                epochMillis = epochMillis,
                mlScore = mlScore,
                accepted = accepted,
                label = SampleLabel.UNLABELED,
                durationMs = event.durationMs,
                frameCount = event.frameCount,
            )
            mutex.withLock {
                root.mkdirs()
                val tmp = File(root, "$TMP_PREFIX$id")
                tmp.deleteRecursively()
                check(tmp.mkdirs()) { "無法建立暫存資料夾" }
                try {
                    val inputSize = MODEL_SIZE
                    require(images.mlInputGray.size == inputSize * inputSize) { "ML 輸入圖大小不符" }
                    File(tmp, INPUT_NAME).writeBytes(
                        encode(".png", images.mlInputGray, inputSize, inputSize, null),
                    )
                    require(images.roiGray.size == ROI_SIZE * ROI_SIZE) { "ROI 圖大小不符" }
                    File(tmp, ROI_NAME).writeBytes(
                        encode(".png", images.roiGray, ROI_SIZE, ROI_SIZE, null),
                    )
                    File(tmp, STACK_NAME).writeBytes(
                        encode(
                            ".jpg",
                            images.stackGray,
                            images.stackWidth,
                            images.stackHeight,
                            intArrayOf(Imgcodecs.IMWRITE_JPEG_QUALITY, JPEG_QUALITY),
                        ),
                    )
                    File(tmp, META_NAME).writeText(json.encodeToString(SampleMeta.serializer(), meta))
                    val dest = File(root, id)
                    dest.deleteRecursively()
                    check(tmp.renameTo(dest)) { "無法改名樣本資料夾" }
                } catch (t: Throwable) {
                    tmp.deleteRecursively()
                    throw t
                }
            }
            id
        }
    }

    suspend fun list(): List<TrainingSample> = withContext(Dispatchers.IO) {
        mutex.withLock { listLocked() }
    }

    suspend fun setLabel(id: String, label: SampleLabel) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val dir = sampleDir(id) ?: return@withLock
                val metaFile = File(dir, META_NAME)
                val meta = readMeta(metaFile) ?: return@withLock
                val tmp = File(dir, "$META_NAME.tmp")
                tmp.writeText(json.encodeToString(SampleMeta.serializer(), meta.copy(label = label)))
                if (!tmp.renameTo(metaFile)) {
                    metaFile.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }
    }

    suspend fun delete(id: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock { sampleDir(id)?.deleteRecursively() }
        }
    }

    suspend fun deleteAll() {
        withContext(Dispatchers.IO) {
            mutex.withLock { root.deleteRecursively() }
        }
    }

    suspend fun counts(): Map<SampleLabel, Int> {
        val all = list()
        return SampleLabel.entries.associateWith { l -> all.count { it.meta.label == l } }
    }

    private fun listLocked(): List<TrainingSample> {
        val dirs = root.listFiles { f -> f.isDirectory && !f.name.startsWith(TMP_PREFIX) } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val meta = readMeta(File(dir, META_NAME)) ?: return@mapNotNull null
            val stack = File(dir, STACK_NAME)
            val input = File(dir, INPUT_NAME)
            if (!stack.isFile || !input.isFile) return@mapNotNull null
            TrainingSample(meta, stack, input, File(dir, ROI_NAME).takeIf { it.isFile })
        }.sortedByDescending { it.meta.epochMillis }
    }

    private fun readMeta(file: File): SampleMeta? = runCatching {
        json.decodeFromString(SampleMeta.serializer(), file.readText())
    }.getOrNull()

    /** 防止 id 含路徑字元跳出根目錄。 */
    private fun sampleDir(id: String): File? {
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        val dir = File(root, id)
        return if (dir.isDirectory) dir else null
    }

    /** 灰階位元組編碼為 PNG／JPEG（單通道）。 */
    private fun encode(ext: String, gray: ByteArray, w: Int, h: Int, params: IntArray?): ByteArray {
        require(gray.size == w * h) { "灰階資料大小不符" }
        val mat = Mat(h, w, CvType.CV_8UC1)
        val out = MatOfByte()
        val p = params?.let { MatOfInt(*it) }
        try {
            mat.put(0, 0, gray)
            val ok = if (p != null) Imgcodecs.imencode(ext, mat, out, p) else Imgcodecs.imencode(ext, mat, out)
            check(ok) { "影像編碼失敗" }
            return out.toArray()
        } finally {
            mat.release()
            out.release()
            p?.release()
        }
    }

    private companion object {
        const val INPUT_NAME = "input.png"
        const val ROI_NAME = "roi.png"
        const val ROI_SIZE = 224
        const val STACK_NAME = "stack.jpg"
        const val META_NAME = "meta.json"
        const val TMP_PREFIX = ".tmp_"
        const val MODEL_SIZE = 64
        const val JPEG_QUALITY = 85
        val ID_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
    }
}
