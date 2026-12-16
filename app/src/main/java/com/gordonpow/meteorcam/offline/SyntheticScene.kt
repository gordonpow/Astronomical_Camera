package com.gordonpow.meteorcam.offline

import java.util.Random
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 合成測試影片的場景（純 Kotlin，不使用 android 類別），輸出 8 位元亮度（Y）平面。
 *
 * 內容（30 fps、共 300 格）：
 * - 背景 8 加小幅雜訊（±2）。
 * - 150 顆 2x2 星點，亮度 150–255，每格隨機閃爍 ±15。
 * - 流星：第 90–99 格（3.0–3.3 秒），3 px 粗、亮度 250 的亮線，線頭每格移動約 40 px，
 *   可見線段為線頭往回 120 px 到線頭。
 * - 慢速物體：第 180–269 格（6–9 秒），3x3 亮點，每格移動 2 px。
 *
 * 預期偵測結果：恰好 1 個候選事件（流星）；慢速亮點持續超過 3 秒，不是候選事件。
 * 同一個 seed 與 frameIndex 永遠產生相同的影像（雜訊以 seed 與格號各自取亂數）。
 */
class SyntheticScene(val width: Int = 1280, val height: Int = 720, private val seed: Long = 42) {

    private val starX = IntArray(STAR_COUNT)
    private val starY = IntArray(STAR_COUNT)
    private val starBase = IntArray(STAR_COUNT)

    init {
        val rnd = Random(seed)
        for (i in 0 until STAR_COUNT) {
            starX[i] = rnd.nextInt(width - 2)
            starY[i] = rnd.nextInt(height - 2)
            starBase[i] = 150 + rnd.nextInt(106)
        }
    }

    /** 把第 [frameIndex] 格的 Y 平面寫入 [out]（列優先，stride = width，長度至少 width*height）。 */
    fun renderY(frameIndex: Int, out: ByteArray) {
        require(out.size >= width * height) { "輸出緩衝太小" }
        val rnd = Random(seed * 1_000_003L + frameIndex)
        for (i in 0 until width * height) {
            out[i] = (BACKGROUND + rnd.nextInt(3) + rnd.nextInt(3) - 2).toByte()
        }
        for (i in 0 until STAR_COUNT) {
            val v = (starBase[i] + rnd.nextInt(31) - 15).coerceIn(0, 255)
            fill(out, starX[i], starY[i], 2, 2, v)
        }
        if (frameIndex in METEOR_START until METEOR_START + METEOR_FRAMES) {
            val head = (frameIndex - METEOR_START) * METEOR_SPEED
            var t = 0.0
            while (t <= METEOR_LENGTH) {
                val d = head - t
                val x = METEOR_X0 + d * COS_M
                val y = METEOR_Y0 + d * SIN_M
                fill(out, x.roundToInt() - 1, y.roundToInt() - 1, 3, 3, METEOR_VALUE)
                t += 0.5
            }
        }
        if (frameIndex in DOT_START until DOT_START + DOT_FRAMES) {
            val d = (frameIndex - DOT_START) * DOT_SPEED
            fill(out, (DOT_X0 + d * COS_D).roundToInt() - 1, (DOT_Y0 + d * SIN_D).roundToInt() - 1, 3, 3, DOT_VALUE)
        }
    }

    private fun fill(out: ByteArray, x0: Int, y0: Int, w: Int, h: Int, v: Int) {
        for (y in y0 until y0 + h) {
            if (y < 0 || y >= height) continue
            for (x in x0 until x0 + w) {
                if (x < 0 || x >= width) continue
                out[y * width + x] = v.toByte()
            }
        }
    }

    companion object {
        const val FPS = 30
        const val TOTAL_FRAMES = 300
        const val STAR_COUNT = 150
        const val BACKGROUND = 8
        const val METEOR_START = 90
        const val METEOR_FRAMES = 10
        const val METEOR_SPEED = 40.0
        const val METEOR_LENGTH = 120.0
        const val METEOR_VALUE = 250
        const val DOT_START = 180
        const val DOT_FRAMES = 90
        const val DOT_SPEED = 2.0
        const val DOT_VALUE = 255
        private const val METEOR_X0 = 250.0
        private const val METEOR_Y0 = 150.0
        private const val DOT_X0 = 900.0
        private const val DOT_Y0 = 450.0
        private val COS_M = cos(Math.toRadians(25.0))
        private val SIN_M = sin(Math.toRadians(25.0))
        private val COS_D = cos(Math.toRadians(30.0))
        private val SIN_D = sin(Math.toRadians(30.0))
    }
}
