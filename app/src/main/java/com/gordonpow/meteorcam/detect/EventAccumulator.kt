package com.gordonpow.meteorcam.detect

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 事件結束時產出的影像。
 * @property mlInput 64x64 row-major、值域 [0,1]。
 * @property mlInputGray 同一張圖的 0..255 位元組。
 * @property stackGray 整張差分最大值投影（stackWidth x stackHeight，row-major）。
 * @property roiGray 模型輸入：依事件外框從原始灰階疊加圖裁出並縮成 224x224（row-major）。
 */
class EventImages(
    val eventId: Long,
    val mlInput: FloatArray,
    val mlInputGray: ByteArray,
    val stackGray: ByteArray,
    val stackWidth: Int,
    val stackHeight: Int,
    val roiGray: ByteArray,
)

/** 進行中事件的兩張疊加圖：差分最大值（[diff]）與未模糊原始灰階最大值（[raw]）。 */
private class OpenEvent(val diff: Mat, val raw: Mat) {
    fun release() {
        diff.release()
        raw.release()
    }
}

/**
 * 為每個進行中的事件累積差分影像與原始灰階影像的逐像素最大值。非執行緒安全。
 *
 * 呼叫順序：每個影格先由 [EventTracker.process] 取得 outputs，再用「同一份」outputs
 * 與該影格的 diff、raw 呼叫 [onFrame]。所有 Mat 在事件終結或 [releaseAll] 時釋放。
 *
 * 前段緩衝：最近數張原始影格（預先配置、重複使用），讓新事件的原始疊加圖包含
 * 事件被偵測到之前已出現的亮點（約 0.25 秒）。
 */
class EventAccumulator(
    private val mlInputSize: Int = 64,
    private val margin: Int = 16,
) {
    private val open = HashMap<Long, OpenEvent>()

    private val rawRing = Array(RING_CAPACITY) { Mat() }
    private var ringNext = 0
    private var ringCount = 0
    private var ringW = 0
    private var ringH = 0

    /**
     * 處理一個影格。
     * @param diff 該影格的差分影像（CV_8UC1）。
     * @param raw 該影格縮到分析寬度、未模糊的灰階（CV_8UC1）；全域變化、暖機或結尾時傳 null
     *   （不疊加、不進前段緩衝，並清空緩衝）。呼叫後不保留參考，內容會被複製。
     * @param frameIntervalMs 影格間隔（毫秒），用於決定前段緩衝張數。
     * @return 此影格結束的候選事件影像。
     */
    fun onFrame(
        diff: Mat,
        raw: Mat?,
        outputs: List<TrackerOutput>,
        frameIntervalMs: Double = 33.33,
    ): List<EventImages> {
        if (raw == null || raw.empty()) {
            clearRing()
        } else {
            pushRing(raw)
        }
        for (o in outputs) {
            if (o is TrackerOutput.Started) {
                open.remove(o.id)?.release()
                open[o.id] = OpenEvent(
                    Mat.zeros(diff.rows(), diff.cols(), CvType.CV_8UC1),
                    startRaw(diff, frameIntervalMs),
                )
            }
        }
        for (ev in open.values) {
            if (ev.diff.rows() == diff.rows() && ev.diff.cols() == diff.cols()) Core.max(ev.diff, diff, ev.diff)
            if (raw != null && !raw.empty() && ev.raw.rows() == raw.rows() && ev.raw.cols() == raw.cols()) {
                Core.max(ev.raw, raw, ev.raw)
            }
        }
        val result = ArrayList<EventImages>()
        for (o in outputs) {
            when (o) {
                is TrackerOutput.Rejected -> open.remove(o.id)?.release()
                is TrackerOutput.Candidate -> {
                    val ev = open.remove(o.event.id) ?: continue
                    try {
                        result.add(build(ev, o.event))
                    } finally {
                        ev.release()
                    }
                }
                else -> Unit
            }
        }
        return result
    }

    /** 釋放所有進行中的累積 Mat 與前段緩衝。 */
    fun releaseAll() {
        for (m in open.values) m.release()
        open.clear()
        for (m in rawRing) m.release()
        ringCount = 0
        ringNext = 0
        ringW = 0
        ringH = 0
    }

    private fun clearRing() {
        ringCount = 0
        ringNext = 0
    }

    private fun pushRing(raw: Mat) {
        if (raw.cols() != ringW || raw.rows() != ringH) {
            ringW = raw.cols()
            ringH = raw.rows()
            for (m in rawRing) m.create(ringH, ringW, CvType.CV_8UC1)
            clearRing()
        }
        raw.copyTo(rawRing[ringNext])
        ringNext = (ringNext + 1) % RING_CAPACITY
        if (ringCount < RING_CAPACITY) ringCount++
    }

    /** 新事件的初始原始疊加圖：前段緩衝最近 N 張（含目前影格）的逐像素最大值。 */
    private fun startRaw(diff: Mat, frameIntervalMs: Double): Mat {
        if (ringCount == 0) return Mat.zeros(diff.rows(), diff.cols(), CvType.CV_8UC1)
        val interval = if (frameIntervalMs > 0.0) frameIntervalMs else 33.33
        val n = min(ceil(PRE_BUFFER_MS / interval).toInt().coerceIn(1, RING_CAPACITY), ringCount)
        val out = Mat()
        rawRing[(ringNext - 1 + RING_CAPACITY) % RING_CAPACITY].copyTo(out)
        for (i in 1 until n) {
            Core.max(out, rawRing[(ringNext - 1 - i + RING_CAPACITY * 2) % RING_CAPACITY], out)
        }
        return out
    }

    private fun build(ev: OpenEvent, event: CandidateEvent): EventImages {
        val acc = ev.diff
        val w = acc.cols()
        val h = acc.rows()
        val left = max(0, floor(event.bbox.left - margin).toInt())
        val top = max(0, floor(event.bbox.top - margin).toInt())
        val right = min(w, floor(event.bbox.right + margin).toInt() + 1)
        val bottom = min(h, floor(event.bbox.bottom + margin).toInt() + 1)
        val rect = Rect(
            min(left, w - 1), min(top, h - 1),
            max(1, right - left).coerceAtMost(w - min(left, w - 1)),
            max(1, bottom - top).coerceAtMost(h - min(top, h - 1)),
        )
        val sub = acc.submat(rect)
        val dst = Mat()
        val gray = ByteArray(mlInputSize * mlInputSize)
        try {
            Imgproc.resize(sub, dst, Size(mlInputSize.toDouble(), mlInputSize.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            dst.get(0, 0, gray)
        } finally {
            sub.release()
            dst.release()
        }
        val floats = FloatArray(gray.size) { (gray[it].toInt() and 0xFF) / 255f }
        val stack = ByteArray(w * h)
        acc.get(0, 0, stack)
        val roi = RoiCropper.cropAndResize(ev.raw, event.bbox)
        return EventImages(event.id, floats, gray, stack, w, h, roi)
    }

    private companion object {
        const val RING_CAPACITY = 8
        const val PRE_BUFFER_MS = 250.0
    }
}
