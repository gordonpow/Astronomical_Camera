package com.gordonpow.meteorcam.encode

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * 一個已完成的分段檔。pts 為「絕對 pts」（相機時間軸，微秒）。
 * [formatGen] 是編碼器代數：備援編碼器會讓格式改變，不同代數的分段不可接在一起剪。
 */
data class Segment(
    val index: Int,
    val file: File,
    val firstPtsUs: Long,
    val lastPtsUs: Long,
    val formatGen: Int = 0,
)

/** 分段與 [range]（絕對 pts）時間上是否重疊。 */
internal fun Segment.overlaps(range: LongRange): Boolean =
    range.first <= lastPtsUs && range.last >= firstPtsUs

/**
 * 保留規則（純函式）：回傳該刪除的分段——index 小於 [keepIndex]，
 * 且與任何一個 [protectedRanges] 都不重疊者。
 */
fun segmentsToDelete(
    segments: List<Segment>,
    keepIndex: Int,
    protectedRanges: List<LongRange>,
): List<Segment> = segments.filter { seg ->
    seg.index < keepIndex && protectedRanges.none { seg.overlaps(it) }
}

/**
 * 挑出剪 `[startUs, endUs]` 要用的分段（純函式，依 index 排序）。
 *
 * 只取與範圍重疊的分段；第一段若沒有涵蓋 [startUs]（例如更舊的分段已被刪除）就從可用的第一段開始。
 * 之後只接受與第一段同 [Segment.formatGen] 且 index 連續者，遇到不同代數或缺口就截斷。
 */
fun selectSegments(segments: List<Segment>, startUs: Long, endUs: Long): List<Segment> {
    val overlapping = segments
        .filter { it.lastPtsUs >= startUs && it.firstPtsUs <= endUs }
        .sortedBy { it.index }
    if (overlapping.isEmpty()) return emptyList()
    val out = ArrayList<Segment>()
    out.add(overlapping.first())
    for (i in 1 until overlapping.size) {
        val prev = out.last()
        val seg = overlapping[i]
        if (seg.formatGen != prev.formatGen || seg.index != prev.index + 1) break
        out.add(seg)
    }
    return out
}

/**
 * 把編碼樣本持續寫成分段 MP4（`seg_00000.mp4`…）。
 *
 * - 第一個樣本必須是關鍵影格；在那之前的樣本丟棄。
 * - 目前分段長度達 [segmentUs] 後，在第一個關鍵影格切到下一段。
 * - 編碼器代數（[onSample] 的 `formatGen`）改變時，丟棄非關鍵影格直到新代數的第一個關鍵影格，並在那裡強制切段。
 * - 建立時會清空並重建 [dir]（異常結束殘留的檔案）；[release] 刪除整個資料夾。
 *
 * 非執行緒安全：只能在單一片段執行緒使用。
 */
class SegmentRecorder(
    private val dir: File,
    private val segmentUs: Long,
    private val orientationDegrees: Int,
    private val formatProvider: () -> MediaFormat?,
) {
    private val done = ArrayList<Segment>()

    /** 已完成的分段，依 index 排序。 */
    val completed: List<Segment> get() = done

    /** 寫檔發生錯誤的次數（該段已丟棄）。 */
    var errorCount: Int = 0
        private set

    private var muxer: MediaMuxer? = null
    private var track = -1
    private var curFile: File? = null
    private var curIndex = 0
    private var curFirstPts = 0L
    private var curLastPts = 0L
    private var curGen = 0
    private var nextIndex = 0
    private var closed = false
    private val info = MediaCodec.BufferInfo()

    init {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    /** 目前錄製中分段的第一個 pts；沒有錄製中的分段為 null。 */
    val recordingFirstPtsUs: Long? get() = if (muxer != null) curFirstPts else null

    /** 寫入一個樣本；若這個樣本造成上一段完成，回傳該分段。 */
    fun onSample(s: EncodedSample, formatGen: Int): Segment? {
        if (closed) return null
        if (muxer == null) {
            if (!s.isKeyFrame) return null
            startSegment(s, formatGen)
            return null
        }
        // 舊編碼器（已被備援取代）的殘留樣本
        if (formatGen < curGen) return null
        var finished: Segment? = null
        if (formatGen != curGen) {
            if (!s.isKeyFrame) return null
            finished = endSegment()
            startSegment(s, formatGen)
            return finished
        }
        if (s.isKeyFrame && s.ptsUs - curFirstPts >= segmentUs) {
            finished = endSegment()
            startSegment(s, formatGen)
            return finished
        }
        write(s)
        return finished
    }

    /** 結束錄製中的分段並關閉錄製器；之後的樣本一律丟棄。 */
    fun finish(): Segment? {
        if (closed) return null
        val seg = endSegment()
        closed = true
        return seg
    }

    /** 依 [segmentsToDelete] 的規則刪除舊分段。 */
    fun deleteOlderThan(keepIndex: Int, protectedRanges: List<LongRange>) {
        for (seg in segmentsToDelete(done, keepIndex, protectedRanges)) remove(seg)
    }

    /** 已完成分段超過 [max] 個時，刪除最舊的（受保護分段的上限）；回傳刪除個數。 */
    fun trimOldest(max: Int): Int {
        var n = 0
        while (done.size > max) {
            remove(done.first())
            n++
        }
        return n
    }

    /** 放棄錄製中的分段並刪除整個資料夾。 */
    fun release() {
        closed = true
        abortCurrent()
        done.clear()
        dir.deleteRecursively()
    }

    private fun remove(seg: Segment) {
        done.remove(seg)
        runCatching { seg.file.delete() }
    }

    private fun startSegment(s: EncodedSample, formatGen: Int) {
        val format = formatProvider() ?: return
        val file = File(dir, String.format(java.util.Locale.US, "seg_%05d.mp4", nextIndex))
        var m: MediaMuxer? = null
        try {
            dir.mkdirs()
            m = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientationDegrees)
            track = m.addTrack(format)
            m.start()
        } catch (e: Exception) {
            Log.e(TAG, "建立分段失敗：${file.name}", e)
            runCatching { m?.release() }
            runCatching { file.delete() }
            errorCount++
            nextIndex++
            return
        }
        muxer = m
        curFile = file
        curIndex = nextIndex++
        curFirstPts = s.ptsUs
        curLastPts = s.ptsUs
        curGen = formatGen
        write(s)
    }

    private fun write(s: EncodedSample) {
        val m = muxer ?: return
        try {
            info.set(
                0,
                s.data.size,
                s.ptsUs - curFirstPts,
                if (s.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
            m.writeSampleData(track, ByteBuffer.wrap(s.data), info)
            curLastPts = s.ptsUs
        } catch (e: Exception) {
            Log.e(TAG, "寫入分段失敗：${curFile?.name}", e)
            abortCurrent()
            errorCount++
        }
    }

    private fun endSegment(): Segment? {
        val m = muxer ?: return null
        val file = curFile ?: return null
        muxer = null
        curFile = null
        return try {
            m.stop()
            m.release()
            Segment(curIndex, file, curFirstPts, curLastPts, curGen).also { done.add(it) }
        } catch (e: Exception) {
            Log.e(TAG, "結束分段失敗：${file.name}", e)
            runCatching { m.release() }
            runCatching { file.delete() }
            errorCount++
            null
        }
    }

    private fun abortCurrent() {
        val m = muxer
        val file = curFile
        muxer = null
        curFile = null
        runCatching { m?.release() }
        runCatching { file?.delete() }
    }

    companion object {
        private const val TAG = "SegmentRecorder"

        /** 刪除 [root] 底下除了 [keepName] 以外的 session 資料夾（上次異常結束的殘留）。 */
        fun cleanStale(root: File, keepName: String?) {
            root.listFiles()?.forEach { if (it.name != keepName) runCatching { it.deleteRecursively() } }
        }
    }
}
