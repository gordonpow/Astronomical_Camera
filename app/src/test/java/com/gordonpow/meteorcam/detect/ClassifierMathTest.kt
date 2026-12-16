package com.gordonpow.meteorcam.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassifierMathTest {

    @Test
    fun fillInput_normalizesAndCopiesToThreeChannels() {
        val gray = ByteArray(224 * 224)
        gray[0] = 0
        gray[1] = 255.toByte()
        gray[2] = 128.toByte()
        val out = FloatArray(224 * 224 * 3)
        ClassifierMath.fillInput(gray, out)
        // 像素 0：x = 0
        assertEquals((0f - 0.485f) / 0.229f, out[0], 1e-5f)
        assertEquals((0f - 0.456f) / 0.224f, out[1], 1e-5f)
        assertEquals((0f - 0.406f) / 0.225f, out[2], 1e-5f)
        // 像素 1：x = 1（位元組 255 不可被當成負數）
        assertEquals((1f - 0.485f) / 0.229f, out[3], 1e-5f)
        assertEquals((1f - 0.456f) / 0.224f, out[4], 1e-5f)
        assertEquals((1f - 0.406f) / 0.225f, out[5], 1e-5f)
        // 像素 2：x = 128/255
        assertEquals((128f / 255f - 0.485f) / 0.229f, out[6], 1e-5f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun fillInput_rejectsWrongLength() {
        ClassifierMath.fillInput(ByteArray(10), FloatArray(30))
    }

    @Test
    fun softmax_sumsToOneAndKeepsOrder() {
        val p = ClassifierMath.softmax(floatArrayOf(1f, 2f, 3f))
        assertEquals(1f, p.sum(), 1e-5f)
        assertTrue(p[2] > p[1] && p[1] > p[0])
        assertEquals(0.09003057f, p[0], 1e-5f)
    }

    @Test
    fun softmax_isStableForLargeLogits() {
        val p = ClassifierMath.softmax(floatArrayOf(1000f, 1000f, -1000f))
        assertEquals(0.5f, p[0], 1e-5f)
        assertEquals(0.5f, p[1], 1e-5f)
        assertEquals(0f, p[2], 1e-5f)
    }

    @Test
    fun meteorScore_isClassZeroProbability() {
        val logits = FloatArray(9)
        logits[0] = Math.log(9.0).toFloat() // 其餘 8 類為 0 -> e^x = 1
        // p0 = 9 / (9 + 8)
        assertEquals(9f / 17f, ClassifierMath.meteorScore(logits)!!, 1e-5f)
    }

    @Test
    fun meteorScore_nullOnNanOrTooShort() {
        assertNull(ClassifierMath.meteorScore(floatArrayOf(Float.NaN, 0f, 0f)))
        assertNull(ClassifierMath.meteorScore(floatArrayOf(1f)))
    }
}
