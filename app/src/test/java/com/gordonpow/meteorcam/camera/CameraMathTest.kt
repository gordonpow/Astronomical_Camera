package com.gordonpow.meteorcam.camera

import com.gordonpow.meteorcam.camera.CameraMath.NightOptResult
import com.gordonpow.meteorcam.camera.CameraMath.NightOptState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.pow

class CameraMathTest {

    // ---- FPS ----

    @Test
    fun fpsOptions_篩選支援的幀率() {
        val ranges = listOf(15 to 30, 30 to 30, 60 to 60, 24 to 24)
        val durations = listOf(16_666_666L, 8_333_333L)
        assertEquals(listOf(24, 30, 60), CameraMath.fpsOptions(ranges, durations))
    }

    @Test
    fun fpsOptions_串流太慢時排除60() {
        val ranges = listOf(30 to 30, 60 to 60)
        assertEquals(listOf(30), CameraMath.fpsOptions(ranges, listOf(33_333_333L, 16_666_666L, 33_333_333L)))
    }

    @Test
    fun fpsOptions_有一點容差() {
        // 16.8 ms 在 16.67 ms × 1.01 內
        assertEquals(listOf(60), CameraMath.fpsOptions(listOf(60 to 60), listOf(16_800_000L)))
    }

    @Test
    fun fpsOptions_編碼器不支援就排除() {
        val ranges = listOf(30 to 30, 60 to 60)
        assertEquals(listOf(30), CameraMath.fpsOptions(ranges, emptyList()) { it <= 30 })
    }

    @Test
    fun fpsOptions_空清單回傳30() {
        assertEquals(listOf(30), CameraMath.fpsOptions(emptyList(), emptyList()))
        assertEquals(listOf(30), CameraMath.fpsOptions(listOf(15 to 15), emptyList()))
    }

    @Test
    fun defaultFps_規則() {
        assertEquals(60, CameraMath.defaultFps(listOf(24, 30, 60), 60))
        assertEquals(30, CameraMath.defaultFps(listOf(24, 30), 60))
        assertEquals(30, CameraMath.defaultFps(listOf(30), 60))
        assertEquals(30, CameraMath.defaultFps(listOf(30, 60), 30))
        assertEquals(30, CameraMath.defaultFps(listOf(30, 60), 24))
    }

    @Test
    fun frameDurationNs_與effectiveFps() {
        assertEquals(16_666_667L, CameraMath.frameDurationNs(60, 8_000_000L))
        assertEquals(100_000_000L, CameraMath.frameDurationNs(60, 100_000_000L))
        assertEquals(60f, CameraMath.effectiveFps(60, 16_666_667L, false), 0f)
        assertEquals(60f, CameraMath.effectiveFps(60, 16_800_000L, false), 0f)
        assertEquals(10f, CameraMath.effectiveFps(60, 100_000_000L, false), 0.01f)
        assertEquals(60f, CameraMath.effectiveFps(60, 100_000_000L, true), 0f)
        assertEquals(4f, CameraMath.effectiveFps(30, 250_000_000L, false), 0.01f)
    }

    // ---- 級數 ----

    @Test
    fun shutterStops_以設定與手機範圍過濾() {
        val all = CameraMath.shutterStops(null)
        assertEquals(1_000_000L, all.first())
        assertEquals(250_000_000L, all.last())
        val ranged = CameraMath.shutterStops(2_000_000L..100_000_000L)
        assertTrue(ranged.all { it in 2_000_000L..100_000_000L })
        assertEquals(34, CameraMath.SHUTTER_STOPS_NS.size)
        assertEquals(125_000L, CameraMath.SHUTTER_STOPS_NS.first())
        assertEquals(250_000_000L, CameraMath.SHUTTER_STOPS_NS.last())
        assertEquals(ranged.sorted(), ranged)
    }

    @Test
    fun isoStops_以手機範圍過濾() {
        val s = CameraMath.isoStops(100..3200)
        assertEquals(100, s.first())
        assertEquals(3200, s.last())
        assertEquals(28, CameraMath.isoStops(null).size)
    }

    @Test
    fun nearestIndex_找最近() {
        val stops = CameraMath.isoStops(null)
        assertEquals(stops.indexOf(1600), CameraMath.nearestIndex(stops, 1700))
        assertEquals(0, CameraMath.nearestIndex(stops, 1))
        assertEquals(stops.lastIndex, CameraMath.nearestIndex(stops, 99999))
        assertEquals(-1, CameraMath.nearestIndex(emptyList<Int>(), 5))
        val sh = CameraMath.shutterStops(null)
        assertEquals(sh.indexOf(16_666_667L), CameraMath.nearestIndex(sh, 16_666_667L))
    }

    // ---- 文字 ----

    @Test
    fun shutterLabel() {
        assertEquals("1/60", CameraMath.shutterLabel(16_666_667L))
        assertEquals("1/15", CameraMath.shutterLabel(66_666_667L))
        assertEquals("1/4", CameraMath.shutterLabel(250_000_000L))
        assertEquals("1/1000", CameraMath.shutterLabel(1_000_000L))
        assertEquals("1s", CameraMath.shutterLabel(1_000_000_000L))
        assertEquals("1/30", CameraMath.shutterLabel(33_333_333L))
        assertEquals("1/13", CameraMath.shutterLabel(77_000_000L))
    }

    @Test
    fun evLabel() {
        assertEquals("+1.3", CameraMath.evLabel(4f / 3f))
        assertEquals("0.0", CameraMath.evLabel(0f))
        assertEquals("-0.7", CameraMath.evLabel(-2f / 3f))
        assertEquals("+3.0", CameraMath.evLabel(3f))
    }

    @Test
    fun focusLabel() {
        assertEquals("∞", CameraMath.focusLabel(0f))
        assertEquals("0.50 m", CameraMath.focusLabel(2f))
        assertEquals("0.10 m", CameraMath.focusLabel(10f))
    }

    // ---- 白平衡 ----

    @Test
    fun kelvinToGains_六千五百K接近一() {
        val g = CameraMath.kelvinToGains(6500)
        assertEquals(4, g.size)
        assertEquals(1f, g[0], 0.05f)
        assertEquals(1f, g[1], 0f)
        assertEquals(1f, g[2], 0f)
        assertEquals(1f, g[3], 0.05f)
    }

    @Test
    fun kelvinToGains_單調且夾在範圍() {
        var prevR = 0f
        var prevB = Float.MAX_VALUE
        for (k in 2500..10_000 step 100) {
            val g = CameraMath.kelvinToGains(k)
            assertTrue(g.all { it in 0.5f..4f })
            assertTrue("R 增益應隨色溫遞增 k=$k", g[0] >= prevR - 1e-4f)
            assertTrue("B 增益應隨色溫遞減 k=$k", g[3] <= prevB + 1e-4f)
            prevR = g[0]
            prevB = g[3]
        }
        // 低色溫需要多補藍
        assertTrue(CameraMath.kelvinToGains(2500)[3] > 1.5f)
        assertTrue(CameraMath.kelvinToGains(10_000)[0] > 1f)
    }

    // ---- 軟體自動曝光 ----

    private val shutterRange = 1_000_000L..250_000_000L
    private val isoRange = 50..3200

    private fun ae(
        luma: Double, ev: Float = 0f, shutterAuto: Boolean = false, isoAuto: Boolean = true,
        exp: Long = 16_666_667L, iso: Int = 800, maxStep: Double = 1.0, maxShutter: Long = 16_666_667L,
    ) = CameraMath.softwareAeStep(luma, ev, shutterAuto, isoAuto, exp, iso, shutterRange, isoRange, maxShutter, maxStep)

    @Test
    fun softwareAe_太暗時提高ISO() {
        val r = ae(luma = 10.0)
        assertNotNull(r)
        assertTrue(r!!.second > 800)
        assertEquals(16_666_667L, r.first)
    }

    @Test
    fun softwareAe_太亮時降低ISO() {
        val r = ae(luma = 120.0)
        assertTrue(r!!.second < 800)
    }

    @Test
    fun softwareAe_步長有上限() {
        val r = ae(luma = 1.0, maxStep = 1.0)
        assertEquals(1600, r!!.second)
        val r2 = ae(luma = 1.0, maxStep = 0.5)
        assertEquals((800 * 2.0.pow(0.5)).toInt(), r2!!.second)
    }

    @Test
    fun softwareAe_接近目標時不動() {
        assertNull(ae(luma = 40.0))
        assertNull(ae(luma = 41.0))
    }

    @Test
    fun softwareAe_ev補償改變目標() {
        // EV +2.2 → 目標 80
        assertNull(ae(luma = 80.0, ev = 2.2f))
        assertNotNull(ae(luma = 40.0, ev = 2.2f))
    }

    @Test
    fun softwareAe_ISO到上限後調快門() {
        val r = ae(luma = 10.0, shutterAuto = true, isoAuto = true, iso = 3200, maxShutter = 100_000_000L)
        assertEquals(3200, r!!.second)
        assertTrue(r.first > 16_666_667L)
        assertTrue(r.first <= 100_000_000L)
    }

    @Test
    fun softwareAe_快門不超過上限() {
        val r = ae(luma = 1.0, shutterAuto = true, isoAuto = false, exp = 16_000_000L, maxShutter = 16_666_667L)
        assertEquals(16_666_667L, r!!.first)
        assertNull(ae(luma = 1.0, shutterAuto = true, isoAuto = false, exp = 16_666_667L, maxShutter = 16_666_667L))
    }

    @Test
    fun softwareAe_兩項都不自動回傳null() {
        assertNull(ae(luma = 5.0, shutterAuto = false, isoAuto = false))
    }

    @Test
    fun slowAe_門檻與固定步長() {
        fun slow(luma: Double) = CameraMath.slowAeStep(
            luma, 0f, false, true, 16_666_667L, 800, shutterRange, isoRange, 16_666_667L,
        )
        // 40 → 誤差 0；0.5 EV 誤差對應亮度比 2^(0.5/2.2) = 1.17
        assertNull(slow(40.0))
        assertNull(slow(40.0 / 1.16))
        val up = slow(20.0)
        assertEquals(Math.round(800 * 2.0.pow(1.0 / 3.0)).toInt(), up!!.second)
        val down = slow(80.0)
        assertEquals(Math.round(800 * 2.0.pow(-1.0 / 3.0)).toInt(), down!!.second)
    }

    // ---- 夜空最佳化 ----

    private fun simulate(k: Double, startIso: Int = 800, fps: Int = 60, gamma: Boolean = true): Pair<Long, Int> {
        var st = NightOptState((1e9 / fps).toLong(), startIso, 0)
        repeat(20) {
            val exposureFactor = st.iso * st.exposureNs / 1e6
            val median = if (gamma) (k * exposureFactor).pow(1 / 2.2) else k * exposureFactor
            when (val r = CameraMath.nightOptimizeStep(
                st, median.coerceIn(0.0, 255.0), (1e9 / fps).toLong(), 50..3200, 1_000_000L..250_000_000L,
            )) {
                is NightOptResult.Done -> return r.exposureNs to r.iso
                is NightOptResult.Continue -> st = r.state
            }
        }
        throw AssertionError("沒有收斂")
    }

    private fun medianOf(k: Double, e: Long, iso: Int) = (k * iso * e / 1e6).pow(1 / 2.2)

    @Test
    fun nightOptimize_已在範圍內直接完成() {
        val r = CameraMath.nightOptimizeStep(
            NightOptState(16_666_667L, 800, 0), 40.0, 16_666_667L, 50..3200, shutterRange,
        )
        assertEquals(NightOptResult.Done(16_666_667L, 800), r)
    }

    @Test
    fun nightOptimize_暗天空提高ISO收斂() {
        val k = 255.0.pow(2.2) / (3200.0 * 16_666_667L / 1e6) / 64  // ISO 800 時偏暗
        val (e, iso) = simulate(k)
        assertTrue(medianOf(k, e, iso) in 32.0..50.0)
    }

    @Test
    fun nightOptimize_ISO到上限後延長快門() {
        val (e, iso) = simulate(k = 1e-4 / 16.0)
        assertEquals(3200, iso)
        assertTrue(e > 16_666_667L)
        assertTrue(e <= 100_000_000L)
    }

    @Test
    fun nightOptimize_太亮時降低ISO() {
        val k = 255.0.pow(2.2) / (800.0 * 16_666_667L / 1e6) * 0.7
        val (e, iso) = simulate(k, startIso = 1600)
        assertTrue(iso < 1600 || e < 16_666_667L)
    }

    @Test
    fun nightOptimize_最多八次() {
        var st = NightOptState(16_666_667L, 800, 8)
        val r = CameraMath.nightOptimizeStep(st, 5.0, 16_666_667L, 50..3200, shutterRange)
        assertTrue(r is NightOptResult.Done)
        // 永遠太暗的情境：一定會在有限步內結束
        st = NightOptState(16_666_667L, 800, 0)
        var steps = 0
        while (true) {
            val rr = CameraMath.nightOptimizeStep(st, 1.0, 16_666_667L, 50..3200, shutterRange)
            if (rr is NightOptResult.Done) break
            st = (rr as NightOptResult.Continue).state
            steps++
            assertTrue(steps <= 9)
        }
    }

    @Test
    fun nightOptimize_小幅偏暗也會走到下一級ISO() {
        val r = CameraMath.nightOptimizeStep(
            NightOptState(16_666_667L, 800, 0), 31.0, 16_666_667L, 50..3200, shutterRange,
        )
        assertTrue(r is NightOptResult.Continue)
        assertEquals(1250, (r as NightOptResult.Continue).state.iso)
    }

    // ---- 亮度 ----

    @Test
    fun medianLuma() {
        assertEquals(0.0, CameraMath.medianLuma(ByteArray(0)), 0.0)
        assertEquals(50.0, CameraMath.medianLuma(ByteArray(10) { 50 }), 0.0)
        val data = ByteArray(101) { it.toByte() }
        assertEquals(50.0, CameraMath.medianLuma(data), 0.0)
        // 無號處理：200 > 127
        assertEquals(200.0, CameraMath.medianLuma(ByteArray(5) { 200.toByte() }), 0.0)
        // 少數亮點不影響中位數
        val sky = ByteArray(1000) { 20 }
        for (i in 0 until 50) sky[i] = 255.toByte()
        assertEquals(20.0, CameraMath.medianLuma(sky), 0.0)
    }

    @Test
    fun p010ToY8_取高位元組並處理rowStride() {
        val width = 3
        val height = 2
        val rowStride = 10 // 6 bytes 資料 + 4 padding
        val buf = ByteBuffer.allocate(rowStride * height)
        // 10 位元值 0x3FF 放在高 10 位元 → 16 位元 0xFFC0，little-endian: C0 FF
        val values = intArrayOf(0x0000, 0x8000, 0xFFC0, 0x4000, 0xC000, 0x1000)
        for (y in 0 until height) for (x in 0 until width) {
            val v = values[y * width + x]
            buf.put(y * rowStride + 2 * x, (v and 0xFF).toByte())
            buf.put(y * rowStride + 2 * x + 1, (v shr 8).toByte())
        }
        val dst = ByteArray(width * height)
        CameraMath.p010ToY8(buf, rowStride, width, height, dst)
        val expected = intArrayOf(0x00, 0x80, 0xFF, 0x40, 0xC0, 0x10)
        for (i in expected.indices) assertEquals(expected[i], dst[i].toInt() and 0xFF)
    }
}
