package com.gordonpow.meteorcam.detect

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gordonpow.meteorcam.engine.RecheckReason
import com.gordonpow.meteorcam.engine.RecheckRunner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.MatOfByte
import org.opencv.imgcodecs.Imgcodecs

/**
 * YOLO 複查：載入模型，並用 1000027876 的 960 寬疊加圖（測試資源，由 recheck_port.py 匯出）驗證。
 * 需要真機或模擬器。
 */
@RunWith(AndroidJUnit4::class)
class YoloRecheckTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx = instrumentation.targetContext
    private lateinit var yolo: YoloRecheck
    private lateinit var classifier: MeteorClassifier

    private class Stack(val gray: ByteArray, val w: Int, val h: Int, val box: FloatArray)

    @Before
    fun setUp() {
        check(OpenCVLoader.initLocal()) { "OpenCV 載入失敗" }
        yolo = YoloRecheck(ctx)
        classifier = MeteorClassifier(ctx)
    }

    @After
    fun tearDown() {
        yolo.close()
        classifier.close()
    }

    private fun loadStack(): Stack {
        val assets = instrumentation.context.assets
        val png = assets.open("recheck_1000027876_stack.png").use { it.readBytes() }
        val mat = Imgcodecs.imdecode(MatOfByte(*png), Imgcodecs.IMREAD_GRAYSCALE)
        check(!mat.empty()) { "PNG 解碼失敗" }
        val bytes = ByteArray(mat.cols() * mat.rows())
        mat.get(0, 0, bytes)
        val info = Json.parseToJsonElement(
            assets.open("recheck_1000027876_box.json").bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).jsonObject
        val box = info["box"]!!.jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        val st = Stack(bytes, mat.cols(), mat.rows(), box)
        mat.release()
        return st
    }

    @Test
    fun loadsYoloModel() {
        assertTrue("應載入 YOLO 模型：${yolo.loadError}", yolo.isAvailable)
        assertNull(yolo.loadError)
    }

    @Test
    fun meteorStackIsDetectedAsMeteor() {
        val st = loadStack()
        val boxes = yolo.run(st.gray, st.w, st.h)
        assertNotNull(boxes)
        val m = matchCandidate(boxes!!, st.box[0], st.box[1], st.box[2], st.box[3])
        assertNotNull("應有與候選相交的 YOLO 框：$boxes", m)
        assertEquals("METEOR", YOLO_CLASSES[m!!.cls])
        assertTrue("分數應 ≥ 0.5：${m.score}", m.score >= 0.5f)
        assertTrue("推論毫秒數應被記錄", yolo.lastInferenceMs > 0)
    }

    @Test
    fun blackImageHasNoMeteor() {
        val boxes = yolo.run(ByteArray(960 * 540), 960, 540)
        assertNotNull(boxes)
        assertTrue("全黑圖不得有 METEOR：$boxes", boxes!!.none { it.cls == 0 })
    }

    @Test
    fun wrongLengthReturnsNull() {
        assertNull(yolo.run(ByteArray(10), 960, 540))
    }

    @Test
    fun portraitStackStillRuns() {
        // 轉置路徑：直式疊加圖不得丟例外
        assertNotNull(yolo.run(ByteArray(540 * 960), 540, 960))
    }

    @Test
    fun fullRecheckAcceptsMeteorAndRejectsBlack() {
        val st = loadStack()
        val scale = st.w / 640f
        val bbox = BoundingBox(st.box[0] / scale, st.box[1] / scale, st.box[2] / scale, st.box[3] / scale)
        val images = EventImages(
            1L, FloatArray(64 * 64), ByteArray(64 * 64), ByteArray(640 * 360), 640, 360, ByteArray(224 * 224),
            st.gray, st.w, st.h, scale,
        )
        val runner = RecheckRunner(classifier, yolo)
        val ok = runner.run(images, bbox, 0.25f)
        assertEquals("應判為流星：$ok", true, ok.accepted)
        assertEquals("METEOR", ok.cls)
        assertTrue(ok.score!! >= 0.5f)
        assertNotNull(ok.pBackground)

        val black = EventImages(
            2L, FloatArray(64 * 64), ByteArray(64 * 64), ByteArray(640 * 360), 640, 360, ByteArray(224 * 224),
            ByteArray(st.w * st.h), st.w, st.h, scale,
        )
        val rejected = runner.run(black, bbox, 0.25f)
        assertEquals("全黑圖不得接受：$rejected", false, rejected.accepted)

        val none = runner.run(EventImages(3L, FloatArray(64 * 64), ByteArray(64 * 64), ByteArray(0), 0, 0, ByteArray(224 * 224)), bbox, 0.25f)
        assertNull(none.accepted)
        assertEquals(RecheckReason.NO_STACK, none.reason)
    }
}
