package com.gordonpow.meteorcam.detect

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class FrameDetectorTest {

    private val w = 1280
    private val h = 720
    private val stride = w + 16
    private val intervalMs = 33.3
    private val rnd = Random(42)
    private val starX = IntArray(200) { 2 + rnd.nextInt(w - 4) }
    private val starY = IntArray(200) { 2 + rnd.nextInt(h - 4) }
    private val starV = IntArray(200) { 180 + rnd.nextInt(76) }
    private lateinit var detector: FrameDetector

    @Before
    fun setUp() {
        assertTrue(OpenCVLoader.initLocal())
        detector = FrameDetector()
    }

    @After
    fun tearDown() {
        detector.release()
    }

    /** 背景 5 + 隨機星點（每影格閃爍 ±20）。 */
    private fun skyFrame(bright: Int = 0, drawLine: ((Mat) -> Unit)? = null): ByteBuffer {
        val m = Mat(h, w, CvType.CV_8UC1, Scalar(5.0))
        for (i in starX.indices) {
            val v = (starV[i] + rnd.nextInt(41) - 20).coerceIn(0, 255).toDouble()
            Imgproc.rectangle(m, Point(starX[i].toDouble(), starY[i].toDouble()),
                Point(starX[i] + 1.0, starY[i] + 1.0), Scalar(v), -1)
        }
        drawLine?.invoke(m)
        if (bright != 0) Core_add(m, bright)
        val bytes = ByteArray(w * h)
        m.get(0, 0, bytes)
        m.release()
        val buf = ByteBuffer.allocateDirect(stride * h)
        for (r in 0 until h) {
            buf.position(r * stride)
            buf.put(bytes, r * w, w)
        }
        buf.rewind()
        return buf
    }

    private fun Core_add(m: Mat, v: Int) {
        org.opencv.core.Core.add(m, Scalar(v.toDouble()), m)
    }

    private fun feed(buf: ByteBuffer, ts: Long) = detector.process(ts, buf, stride, w, h, intervalMs)

    @Test
    fun stars_only_no_segments_then_line_then_global_change() {
        var ts = 0L
        repeat(20) {
            val r = feed(skyFrame(), ts)
            ts += 33_333_333L
            if (!r.warmingUp) assertTrue("星點閃爍不應有線段", r.segments.isEmpty())
        }

        val angle = 30.0
        val dx = cos(Math.toRadians(angle))
        val dy = sin(Math.toRadians(angle))
        val found = ArrayList<LineSegment>()
        for (f in 0 until 5) {
            val sx = 300.0 + f * 100 * dx
            val sy = 200.0 + f * 100 * dy
            val r = feed(skyFrame { m ->
                Imgproc.line(m, Point(sx, sy), Point(sx + 300 * dx, sy + 300 * dy), Scalar(255.0), 3)
            }, ts)
            ts += 33_333_333L
            found.addAll(r.segments)
        }
        assertTrue("應偵測到線段", found.isNotEmpty())
        assertTrue(
            "角度應在 5 度內",
            found.any { LineSegment.angleDiffDeg(it.angleDeg, angle.toFloat()) <= 5f },
        )

        val g = feed(skyFrame(bright = 80), ts)
        assertTrue(g.globalChange)
        assertTrue(g.segments.isEmpty())
    }

    @Test
    fun short_per_frame_streak_accumulates_into_segments() {
        var ts = 0L
        repeat(20) { feed(skyFrame(), ts); ts += 33_333_333L }
        val angle = 30.0
        val dx = cos(Math.toRadians(angle))
        val dy = sin(Math.toRadians(angle))
        var framesWithSegments = 0
        val found = ArrayList<LineSegment>()
        for (f in 0 until 8) {
            // 每張只畫約 20 來源像素（分析座標約 10 px，短於最短線長），逐張前進 20 像素
            val sx = 300.0 + f * 20 * dx
            val sy = 200.0 + f * 20 * dy
            val r = feed(skyFrame { m ->
                Imgproc.line(m, Point(sx, sy), Point(sx + 20 * dx, sy + 20 * dy), Scalar(255.0), 3)
            }, ts)
            ts += 33_333_333L
            if (r.segments.isNotEmpty()) framesWithSegments++
            found.addAll(r.segments)
        }
        assertTrue("至少 3 張畫面應輸出線段，實際 $framesWithSegments", framesWithSegments >= 3)
        // 2026-12-16 Hough 單段門檻降為軌跡門檻一半後，3 px 粗線的端點也會產生偏角短碎片；
        // 這些碎片由追蹤器的軌跡長度門檻濾掉，所以只檢查達到軌跡門檻長度的線段。
        val long = found.filter { it.length >= detector.minLineLengthPx }
        assertTrue("應有達到軌跡門檻長度的線段", long.isNotEmpty())
        assertTrue(
            "角度應與 30 度相差 10 度內",
            long.all { LineSegment.angleDiffDeg(it.angleDeg, angle.toFloat()) <= 10f },
        )
    }

    @Test
    fun accumulator_builds_ml_input() {
        val acc = EventAccumulator()
        val angle = 30.0
        val dx = cos(Math.toRadians(angle))
        val dy = sin(Math.toRadians(angle))
        var ts = 0L
        repeat(12) {
            val r = feed(skyFrame(), ts); ts += 33_333_333L
            acc.onFrame(r.diff, r.raw, emptyList())
        }
        val r = feed(skyFrame { m ->
            Imgproc.line(m, Point(300.0, 200.0), Point(300 + 300 * dx, 200 + 300 * dy), Scalar(255.0), 3)
        }, ts)
        assertTrue(r.segments.isNotEmpty())
        val s = r.segments[0]
        val bbox = BoundingBox(
            minOf(s.x1, s.x2), minOf(s.y1, s.y2), maxOf(s.x1, s.x2), maxOf(s.y1, s.y2),
        )
        val ev = CandidateEvent(
            1L, ts, ts + 66_000_000L, listOf(TimedSegment(ts, s)), 2, s.peakBrightness, bbox,
        )
        assertTrue(acc.onFrame(r.diff, r.raw, listOf(TrackerOutput.Started(1L, ts))).isEmpty())
        ts += 33_333_333L
        val r2 = feed(skyFrame(), ts)
        val images = acc.onFrame(r2.diff, r2.raw, listOf(TrackerOutput.Candidate(ev)))
        assertEquals(1, images.size)
        val img = images[0]
        assertEquals(4096, img.mlInput.size)
        assertTrue(img.mlInput.all { it in 0f..1f })
        assertTrue("max 應 > 0.5", img.mlInput.max() > 0.5f)
        assertEquals(img.stackWidth * img.stackHeight, img.stackGray.size)
        assertEquals(224 * 224, img.roiGray.size)
        // 原始疊加圖含有亮線，裁出的 ROI 不應全黑
        assertTrue("roiGray 應含亮線", img.roiGray.any { (it.toInt() and 0xFF) > 128 })
        acc.releaseAll()
    }
}
