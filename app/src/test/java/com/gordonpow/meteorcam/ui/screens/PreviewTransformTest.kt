package com.gordonpow.meteorcam.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewTransformTest {

    /** 套用 3×3 矩陣到點 (x, y)。 */
    private fun FloatArray.map(x: Float, y: Float): Pair<Float, Float> =
        (this[0] * x + this[1] * y + this[2]) to (this[3] * x + this[4] * y + this[5])

    /** 緩衝像素 (bx, by) 在 TextureView 預設（拉伸填滿）下的視圖座標，再套用矩陣。 */
    private fun FloatArray.bufferPoint(
        bx: Float, by: Float, viewW: Float, viewH: Float, bufW: Float, bufH: Float,
    ) = map(bx * viewW / bufW, by * viewH / bufH)

    private fun assertPoint(expected: Pair<Float, Float>, actual: Pair<Float, Float>) {
        assertEquals(expected.first, actual.first, 0.01f)
        assertEquals(expected.second, actual.second, 0.01f)
    }

    @Test
    fun 無旋轉且比例相同時為單位矩陣() {
        val m = previewTransform(1600f, 900f, 1920f, 1080f, 0)
        val expected = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        for (i in 0 until 9) assertEquals(expected[i], m[i], 1e-4f)
    }

    @Test
    fun 無旋轉時等比例置中() {
        // 視圖 1000x1000，緩衝 1920x1080：寬填滿，高為 562.5，上下各留 218.75
        val m = previewTransform(1000f, 1000f, 1920f, 1080f, 0)
        assertPoint(500f to 218.75f + 0f, m.bufferPoint(960f, 0f, 1000f, 1000f, 1920f, 1080f))
        assertPoint(0f to 218.75f, m.bufferPoint(0f, 0f, 1000f, 1000f, 1920f, 1080f))
        assertPoint(1000f to 781.25f, m.bufferPoint(1920f, 1080f, 1000f, 1000f, 1920f, 1080f))
    }

    @Test
    fun 旋轉90度時寬高對調並置中() {
        // 直向視圖 1080x1920，緩衝 1920x1080 順時針轉 90 度後剛好填滿
        val m = previewTransform(1080f, 1920f, 1920f, 1080f, 90)
        // 緩衝左上角轉到右上角；右下角轉到左下角
        assertPoint(1080f to 0f, m.bufferPoint(0f, 0f, 1080f, 1920f, 1920f, 1080f))
        assertPoint(0f to 1920f, m.bufferPoint(1920f, 1080f, 1080f, 1920f, 1920f, 1080f))
        // 中心不動
        assertPoint(540f to 960f, m.bufferPoint(960f, 540f, 1080f, 1920f, 1920f, 1080f))
    }

    @Test
    fun 旋轉270度時左上角轉到左下角() {
        val m = previewTransform(1080f, 1920f, 1920f, 1080f, 270)
        assertPoint(0f to 1920f, m.bufferPoint(0f, 0f, 1080f, 1920f, 1920f, 1080f))
        assertPoint(1080f to 0f, m.bufferPoint(1920f, 1080f, 1080f, 1920f, 1920f, 1080f))
    }

    @Test
    fun 旋轉180度時對角互換() {
        val m = previewTransform(1920f, 1080f, 1920f, 1080f, 180)
        assertPoint(1920f to 1080f, m.bufferPoint(0f, 0f, 1920f, 1080f, 1920f, 1080f))
        assertPoint(0f to 0f, m.bufferPoint(1920f, 1080f, 1920f, 1080f, 1920f, 1080f))
    }

    @Test
    fun 旋轉90度且視圖較寬時縮小置中() {
        // 視圖 1600x900，緩衝轉 90 度後為 1080x1920，縮放 = 900/1920
        val s = 900f / 1920f
        val m = previewTransform(1600f, 900f, 1920f, 1080f, 90)
        val w = 1080f * s
        assertPoint((800f + w / 2f) to 0f, m.bufferPoint(0f, 0f, 1600f, 900f, 1920f, 1080f))
        assertPoint((800f - w / 2f) to 900f, m.bufferPoint(1920f, 1080f, 1600f, 900f, 1920f, 1080f))
    }

    @Test
    fun 無效尺寸時回傳單位矩陣() {
        val m = previewTransform(0f, 900f, 1920f, 1080f, 90)
        assertEquals(1f, m[0], 0f)
        assertEquals(0f, m[2], 0f)
    }
}
