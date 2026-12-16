package com.gordonpow.meteorcam.detect

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.io.File

/** 分類器載入內建模型與基本行為。需要真機或模擬器。 */
@RunWith(AndroidJUnit4::class)
class MeteorClassifierTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var classifier: MeteorClassifier
    private val importedFile get() = File(ctx.filesDir, "models/meteor_classifier.tflite")

    @Before
    fun setUp() {
        check(OpenCVLoader.initLocal()) { "OpenCV 載入失敗" }
        // 確保測試用內建模型，不受使用者匯入的模型影響
        importedFile.delete()
        classifier = MeteorClassifier(ctx)
    }

    @After
    fun tearDown() {
        classifier.close()
    }

    @Test
    fun loadsBundledModel() {
        assertTrue("應載入內建模型：${classifier.loadError}", classifier.isAvailable)
        assertEquals(ModelSource.BUNDLED, classifier.modelSource)
        assertNull(classifier.loadError)
    }

    @Test
    fun wrongInputLengthReturnsNull() {
        assertNull(classifier.classify(ByteArray(10)))
    }

    @Test
    fun brightLineScoresHigherThanBlack() {
        val black = classifier.classify(ByteArray(224 * 224))
        val line = classifier.classify(syntheticLineRoi())
        assertNotNull(black)
        assertNotNull(line)
        assertTrue("分數應在 0..1：$black / $line", black!! in 0f..1f && line!! in 0f..1f)
        assertTrue("亮線 ROI（$line）應高於全黑 ROI（$black）", line!! > black)
    }

    @Test
    fun invalidImportedModelFallsBackToBundled() {
        importedFile.parentFile!!.mkdirs()
        importedFile.writeBytes(ByteArray(64) { it.toByte() })
        classifier.reload()
        assertTrue("應退回內建模型", classifier.isAvailable)
        assertEquals(ModelSource.BUNDLED, classifier.modelSource)
        assertNotNull("應保留匯入失敗的說明", classifier.loadError)
        importedFile.delete()
    }

    /** 黑底、一條斜亮線（兩端漸細）的 224x224 灰階 ROI。 */
    private fun syntheticLineRoi(): ByteArray {
        val m = Mat(224, 224, CvType.CV_8UC1, Scalar(0.0))
        try {
            Imgproc.line(m, Point(40.0, 150.0), Point(184.0, 74.0), Scalar(255.0), 3)
            Imgproc.GaussianBlur(m, m, org.opencv.core.Size(3.0, 3.0), 0.0)
            val bytes = ByteArray(224 * 224)
            m.get(0, 0, bytes)
            return bytes
        } finally {
            m.release()
        }
    }
}
