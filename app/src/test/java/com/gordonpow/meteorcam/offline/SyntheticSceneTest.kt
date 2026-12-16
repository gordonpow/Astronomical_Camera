package com.gordonpow.meteorcam.offline

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticSceneTest {
    private val w = 1280
    private val h = 720

    private fun render(scene: SyntheticScene, f: Int) = ByteArray(w * h).also { scene.renderY(f, it) }

    @Test
    fun 相同種子結果相同() {
        val a = render(SyntheticScene(w, h, 7), 95)
        val b = render(SyntheticScene(w, h, 7), 95)
        assertArrayEquals(a, b)
        val c = render(SyntheticScene(w, h, 8), 95)
        assertFalse(a.contentEquals(c))
    }

    @Test
    fun 流星與慢點只出現在指定影格() {
        val scene = SyntheticScene(w, h, 42)
        val base = render(scene, 0)
        for (f in 0 until SyntheticScene.TOTAL_FRAMES step 1) {
            val cur = render(scene, f)
            // 星點兩者皆亮，所以只數「第 0 格暗、本格 >= 240」的像素
            var bright = 0
            for (i in cur.indices) {
                if ((cur[i].toInt() and 0xFF) >= 240 && (base[i].toInt() and 0xFF) < 30) bright++
            }
            val inMeteor = f in 90..99
            val inDot = f in 180..269
            if (inMeteor || inDot) {
                assertTrue("第 $f 格應有亮點", bright > 0)
            } else {
                assertEquals("第 $f 格不應有亮點", 0, bright)
            }
            if (inMeteor) assertTrue("流星線應超過 100 像素", bright > 100)
            if (inDot) assertTrue("慢點應有 9 像素", bright in 1..9)
        }
    }

    @Test
    fun 值域在0到255且背景暗() {
        val scene = SyntheticScene(w, h, 42)
        val frame = render(scene, 3)
        var dark = 0
        for (b in frame) {
            val v = b.toInt() and 0xFF
            assertTrue(v in 0..255)
            if (v <= 12) dark++
        }
        assertTrue(dark > w * h * 9 / 10)
    }
}
