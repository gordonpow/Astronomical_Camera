package com.gordonpow.meteorcam.detect

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 偵測器設定。
 * @property analysisWidth 分析影像寬度（像素）。
 * @property minLineFraction 最短線長佔分析影像短邊的比例。
 * @property minThreshold 差分二值化門檻下限。
 * @property sigmaK 門檻 = mean + sigmaK × std。
 * @property globalChangeFraction 二值圖非零比例超過此值視為全域變化。
 * @property accumulateMs 差分累積時間（毫秒）；線段偵測用最近這段時間內各張差分的逐像素最大值。
 */
data class DetectorConfig(
    val analysisWidth: Int = 640,
    val minLineFraction: Float = 0.05f,
    val minThreshold: Double = 12.0,
    val sigmaK: Double = 4.0,
    val globalChangeFraction: Double = 0.02,
    val accumulateMs: Double = 120.0,
)

/**
 * 單一影格的偵測結果。
 *
 * 注意：[diff]、[gray] 與 [raw] 由 [FrameDetector] 持有並重複使用，只在下一次
 * [FrameDetector.process]（或 reset／release）之前有效；需要保留請自行複製。
 * 暖機中或全域變化時 [diff] 的內容無意義（全域變化時為該次的差分）。
 *
 * @property segments 分析影像座標的線段。
 * @property scaleToSource 分析影像座標乘上此值即為來源影像座標。
 * @property diff 差分影像（CV_8UC1，分析影像大小）。
 * @property gray 模糊後的目前影格（CV_8UC1，分析影像大小）。
 * @property raw 縮到分析寬度、未模糊的灰階目前影格（CV_8UC1，分析影像大小）；生命週期與 [gray] 相同，
 *   供 AI 分類使用（來源寬度 ≤ 分析寬度時就是來源影像本身）。
 * @property recheckGray 以 INTER_AREA 縮到寬 min(960, 來源寬)、未模糊的灰階目前影格（CV_8UC1），供 YOLO 複查疊加；
 *   生命週期同 [raw]（寬度與分析寬度相同時是 [raw] 本身，來源寬度不超過 960 時是來源影像本身）。
 *   全域變化與暖機時仍會產生，是否使用由累積器的呼叫端決定。
 */
class FrameResult(
    val timestampNs: Long,
    val segments: List<LineSegment>,
    val globalChange: Boolean,
    val warmingUp: Boolean,
    val diff: Mat,
    val gray: Mat,
    val raw: Mat,
    val scaleToSource: Float,
    val recheckGray: Mat? = null,
)

/**
 * 以 OpenCV 偵測單一影格中的新增亮線。非執行緒安全，只能在偵測執行緒使用。
 * 所有 Mat 預先配置並重複使用，只有影像大小改變時才重新配置。
 */
class FrameDetector(config: DetectorConfig = DetectorConfig()) {

    private var config = config

    private val maxHistory = 8

    private var srcW = 0
    private var srcH = 0
    private var anaW = 0
    private var anaH = 0

    private var srcBytes = ByteArray(0)
    private var blurBytes = ByteArray(0)
    private val src = Mat()
    private val small = Mat()
    private val recheckSmall = Mat()
    private val blur = Mat()
    private val ref = Mat()
    private val diff = Mat()
    private val bin = Mat()
    private val opened = Mat()
    private val lines = Mat()
    private val ring = Array(maxHistory) { Mat() }
    private val acc = Mat()
    private val diffRing = Array(maxHistory) { Mat() }
    private var diffNext = 0
    private var diffCount = 0
    private var ringNext = 0
    private var ringCount = 0

    private val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(2.0, 2.0))
    private val meanMat = MatOfDouble()
    private val stdMat = MatOfDouble()
    private var released = false

    /** 最短線長（分析影像像素）= minLineFraction × 分析影像短邊，供 TrackerConfig 使用。 */
    val minLineLengthPx: Float
        get() {
            val h = if (anaH > 0) anaH else config.analysisWidth * 9 / 16
            val w = if (anaW > 0) anaW else config.analysisWidth
            return config.minLineFraction * min(w, h)
        }

    fun updateConfig(config: DetectorConfig) {
        if (config.analysisWidth != this.config.analysisWidth) reset()
        this.config = config
    }

    /** 清空參考影格歷史（重新暖機）。 */
    fun reset() {
        ringCount = 0
        ringNext = 0
        diffCount = 0
        diffNext = 0
    }

    /** 釋放所有原生記憶體；之後不可再使用。 */
    fun release() {
        if (released) return
        released = true
        src.release(); small.release(); recheckSmall.release(); blur.release(); ref.release(); diff.release()
        bin.release(); opened.release(); lines.release(); kernel.release()
        meanMat.release(); stdMat.release()
        for (m in ring) m.release()
        acc.release()
        for (m in diffRing) m.release()
    }

    fun process(
        timestampNs: Long,
        y: ByteBuffer,
        rowStride: Int,
        width: Int,
        height: Int,
        frameIntervalMs: Double,
    ): FrameResult {
        check(!released) { "FrameDetector 已釋放" }
        ensureBuffers(width, height)
        copyY(y, rowStride, width, height)
        src.put(0, 0, srcBytes)

        val scale = width.toFloat() / anaW
        val cur: Mat = if (anaW == width && anaH == height) src else {
            Imgproc.resize(src, small, Size(anaW.toDouble(), anaH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            small
        }
        val recheck = recheckFor(cur)
        // 步驟 1：3x3 高斯模糊
        Imgproc.GaussianBlur(cur, blur, Size(3.0, 3.0), 0.0)

        // 步驟 2：前 K 張的逐像素最大值
        val k = historyK(frameIntervalMs)
        if (ringCount < k) {
            pushHistory()
            return FrameResult(timestampNs, emptyList(), false, true, diff, blur, cur, scale, recheck)
        }
        ref.setTo(org.opencv.core.Scalar(0.0))
        for (i in 0 until k) {
            val idx = (ringNext - 1 - i + maxHistory * 2) % maxHistory
            Core.max(ref, ring[idx], ref)
        }

        // 步驟 3：飽和減法，只留變亮
        Core.subtract(blur, ref, diff)

        // 步驟 4：全域變化，用固定門檻 minThreshold 判斷。
        // 不能用自適應門檻：大面積變亮會把 mean + sigmaK × std 一起拉高，
        // 結果幾乎沒有像素過門檻，全域變化就判斷不出來。
        Imgproc.threshold(diff, bin, config.minThreshold, 255.0, Imgproc.THRESH_BINARY)
        Imgproc.morphologyEx(bin, opened, Imgproc.MORPH_OPEN, kernel)
        val fraction = Core.countNonZero(opened).toDouble() / (anaW.toDouble() * anaH)
        if (fraction > config.globalChangeFraction) {
            reset()
            return FrameResult(timestampNs, emptyList(), true, false, diff, blur, cur, scale, recheck)
        }

        // 步驟 4.5：差分累積。真實流星每張畫面移動的距離常短於最短線長，
        // 單張差分只有一小段，抓不到線段；把最近 M 張差分取逐像素最大值，
        // 就能連成足夠長的軌跡。差分環預先配置，不在每張畫面配置 Mat。
        diff.copyTo(diffRing[diffNext])
        diffNext = (diffNext + 1) % maxHistory
        if (diffCount < maxHistory) diffCount++
        val m = min(accumulateFrames(frameIntervalMs), diffCount)
        diff.copyTo(acc)
        for (i in 1 until m) {
            val idx = (diffNext - 1 - i + maxHistory * 2) % maxHistory
            Core.max(acc, diffRing[idx], acc)
        }

        // 步驟 5：自適應門檻與開運算，供線段偵測使用（在累積差分上做）
        Core.meanStdDev(acc, meanMat, stdMat)
        val thr = max(config.minThreshold, meanMat.get(0, 0)[0] + config.sigmaK * stdMat.get(0, 0)[0])
        Imgproc.threshold(acc, bin, thr, 255.0, Imgproc.THRESH_BINARY)
        Imgproc.morphologyEx(bin, opened, Imgproc.MORPH_OPEN, kernel)

        // 步驟 6：機率式霍夫線段
        // 單段線段只要求軌跡門檻的一半、票數 8：短而快的流星在 120 ms 累積窗內只有 12～17 px，
        // 原本 15 票加上完整門檻會全部漏掉（2026-12-16 使用者 4K 實拍影片）；整段軌跡長度仍由追蹤器把關。
        Imgproc.HoughLinesP(opened, lines, 1.0, Math.PI / 180.0, HOUGH_VOTES, (minLineLengthPx * SEGMENT_LENGTH_FACTOR).toDouble(), 4.0)
        val raw = ArrayList<FloatArray>()
        if (lines.rows() > 0) {
            val data = IntArray(lines.rows() * 4)
            lines.get(0, 0, data)
            for (i in 0 until lines.rows()) {
                raw.add(floatArrayOf(
                    data[i * 4].toFloat(), data[i * 4 + 1].toFloat(),
                    data[i * 4 + 2].toFloat(), data[i * 4 + 3].toFloat(),
                ))
            }
        }
        // 步驟 7：合併
        val merged = mergeSegments(raw)

        // 步驟 8：沿線最大亮度
        val segments = ArrayList<LineSegment>(merged.size)
        if (merged.isNotEmpty()) {
            blur.get(0, 0, blurBytes)
            for (m in merged) {
                segments.add(LineSegment(m[0], m[1], m[2], m[3], peakAlong(m)))
            }
        }

        pushHistory()
        // 步驟 9
        return FrameResult(timestampNs, segments, false, false, diff, blur, cur, scale, recheck)
    }

    /** 複查用的灰階：寬 min(960, 來源寬)，不模糊；寬度已相同時不重複縮放。 */
    private fun recheckFor(cur: Mat): Mat {
        val rw = min(RECHECK_WIDTH, srcW)
        if (rw == anaW) return cur
        if (rw == srcW) return src
        val rh = max(1, Math.round(srcH.toFloat() * rw / srcW))
        Imgproc.resize(src, recheckSmall, Size(rw.toDouble(), rh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        return recheckSmall
    }

    private fun historyK(frameIntervalMs: Double): Int {
        val interval = if (frameIntervalMs > 0.0) frameIntervalMs else 33.33
        return ceil(500.0 / interval).toInt().coerceIn(3, maxHistory)
    }

    private fun accumulateFrames(frameIntervalMs: Double): Int {
        val interval = if (frameIntervalMs > 0.0) frameIntervalMs else 33.33
        return Math.round(config.accumulateMs / interval).toInt().coerceIn(1, maxHistory)
    }

    private fun pushHistory() {
        blur.copyTo(ring[ringNext])
        ringNext = (ringNext + 1) % maxHistory
        if (ringCount < maxHistory) ringCount++
    }

    private fun ensureBuffers(width: Int, height: Int) {
        val aw = min(config.analysisWidth, width)
        val ah = max(1, Math.round(height.toFloat() * aw / width))
        if (width == srcW && height == srcH && aw == anaW && ah == anaH) return
        srcW = width; srcH = height; anaW = aw; anaH = ah
        srcBytes = ByteArray(width * height)
        blurBytes = ByteArray(anaW * anaH)
        src.create(srcH, srcW, CvType.CV_8UC1)
        small.create(anaH, anaW, CvType.CV_8UC1)
        blur.create(anaH, anaW, CvType.CV_8UC1)
        ref.create(anaH, anaW, CvType.CV_8UC1)
        diff.create(anaH, anaW, CvType.CV_8UC1)
        diff.setTo(org.opencv.core.Scalar(0.0))
        bin.create(anaH, anaW, CvType.CV_8UC1)
        opened.create(anaH, anaW, CvType.CV_8UC1)
        for (m in ring) m.create(anaH, anaW, CvType.CV_8UC1)
        acc.create(anaH, anaW, CvType.CV_8UC1)
        for (m in diffRing) m.create(anaH, anaW, CvType.CV_8UC1)
        reset()
    }

    /** 依 rowStride 把 Y 平面複製成連續位元組；不改動傳入緩衝的 position。 */
    private fun copyY(y: ByteBuffer, rowStride: Int, width: Int, height: Int) {
        val buf = y.duplicate()
        val base = buf.position()
        if (rowStride == width) {
            buf.get(srcBytes, 0, width * height)
            return
        }
        for (row in 0 until height) {
            buf.position(base + row * rowStride)
            buf.get(srcBytes, row * width, width)
        }
    }

    private fun mergeSegments(input: List<FloatArray>): List<FloatArray> {
        val list = ArrayList(input)
        var changed = true
        while (changed && list.size > 1) {
            changed = false
            loop@ for (i in 0 until list.size) {
                for (j in i + 1 until list.size) {
                    val a = list[i]
                    val b = list[j]
                    if (!canMerge(a, b)) continue
                    list[i] = union(a, b)
                    list.removeAt(j)
                    changed = true
                    break@loop
                }
            }
        }
        return list
    }

    private fun angleOf(s: FloatArray): Float = LineSegment.normalizeAngleDeg(
        Math.toDegrees(Math.atan2((s[3] - s[1]).toDouble(), (s[2] - s[0]).toDouble())).toFloat()
    )

    private fun canMerge(a: FloatArray, b: FloatArray): Boolean {
        if (LineSegment.angleDiffDeg(angleOf(a), angleOf(b)) > 10f) return false
        var best = Float.MAX_VALUE
        for (pa in 0..1) for (pb in 0..1) {
            best = min(best, hypot(a[pa * 2] - b[pb * 2], a[pa * 2 + 1] - b[pb * 2 + 1]))
        }
        return best <= 8f
    }

    /** 四個端點中距離最遠的兩點。 */
    private fun union(a: FloatArray, b: FloatArray): FloatArray {
        val pts = arrayOf(
            floatArrayOf(a[0], a[1]), floatArrayOf(a[2], a[3]),
            floatArrayOf(b[0], b[1]), floatArrayOf(b[2], b[3]),
        )
        var bestD = -1f
        var out = a
        for (i in 0 until 4) for (j in i + 1 until 4) {
            val d = hypot(pts[i][0] - pts[j][0], pts[i][1] - pts[j][1])
            if (d > bestD) {
                bestD = d
                out = floatArrayOf(pts[i][0], pts[i][1], pts[j][0], pts[j][1])
            }
        }
        return out
    }

    /** 沿線逐像素取模糊後目前影格的最大值（blurBytes 已填入）。 */
    private fun peakAlong(s: FloatArray): Int {
        val len = hypot(s[2] - s[0], s[3] - s[1])
        val n = max(1, ceil(len).toInt())
        var peak = 0
        for (i in 0..n) {
            val t = i.toFloat() / n
            val x = Math.round(s[0] + (s[2] - s[0]) * t).coerceIn(0, anaW - 1)
            val yy = Math.round(s[1] + (s[3] - s[1]) * t).coerceIn(0, anaH - 1)
            val v = blurBytes[yy * anaW + x].toInt() and 0xFF
            if (v > peak) peak = v
        }
        return peak
    }
}

/** YOLO 複查疊加圖的寬度上限（像素）。 */
private const val RECHECK_WIDTH = 960

/** 霍夫線段最少票數。 */
private const val HOUGH_VOTES = 8

/** 單段線段最短長度相對於軌跡門檻（minLineLengthPx）的比例。 */
private const val SEGMENT_LENGTH_FACTOR = 0.5f
