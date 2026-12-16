package com.gordonpow.meteorcam.camera

import com.gordonpow.meteorcam.settings.AppSettings
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** 專業模式用的純函式（全部可在 JVM 單元測試）。 */
object CameraMath {

    /** 幀率與快門時間的容差：1%。 */
    private const val FPS_TOLERANCE = 1.01

    /** 影像亮度的 gamma 近似（亮度 ∝ 曝光^(1/GAMMA)）。 */
    const val LUMA_GAMMA = 2.2

    /** 背景中位數的目標亮度。 */
    const val TARGET_LUMA = 40.0

    private const val NIGHT_MIN_LUMA = 32.0
    private const val NIGHT_MAX_LUMA = 50.0
    private const val NIGHT_MAX_ITERATIONS = 8
    private const val NIGHT_MAX_SHUTTER_NS = 100_000_000L

    private val FPS_CANDIDATES = listOf(24, 30, 60)

    /**
     * 從固定幀率範圍（lower == upper 不一定要求，只要 upper == f）與各串流的最小影格時間，
     * 篩出可用的 FPS 選項。[encoderSupports] 為編碼器是否支援該幀率（預設一律支援）。
     * 空清單回傳 `[30]`。
     */
    fun fpsOptions(
        fixedRanges: List<Pair<Int, Int>>,
        minFrameDurationsNs: List<Long>,
        encoderSupports: (Int) -> Boolean = { true },
    ): List<Int> {
        val result = FPS_CANDIDATES.filter { f ->
            val frameNs = 1e9 / f
            fixedRanges.any { it.second == f } &&
                minFrameDurationsNs.all { it <= frameNs * FPS_TOLERANCE } &&
                encoderSupports(f)
        }
        return result.ifEmpty { listOf(30) }
    }

    /** [wanted] 在清單內就用它；否則用清單中 ≤ wanted 的最大值；再否則用最小值。 */
    fun defaultFps(options: List<Int>, wanted: Int): Int {
        if (options.isEmpty()) return wanted
        if (wanted in options) return wanted
        return options.filter { it <= wanted }.maxOrNull() ?: options.min()
    }

    /** 影格時間（奈秒）：`max(曝光, 1e9/fps)`。 */
    fun frameDurationNs(fps: Int, exposureNs: Long): Long =
        max(exposureNs, (1e9 / fps).roundToLong())

    /** 實際幀率。快門 AUTO，或曝光不超過 1/fps（含 1% 容差）時為 [fps]；否則 `1e9 / 影格時間`。 */
    fun effectiveFps(fps: Int, exposureNs: Long, shutterAuto: Boolean): Float {
        if (shutterAuto) return fps.toFloat()
        if (exposureNs <= 1e9 / fps * FPS_TOLERANCE) return fps.toFloat()
        return (1e9 / frameDurationNs(fps, exposureNs)).toFloat()
    }

    // ---- 快門與 ISO 級數 ----

    private val SHUTTER_DENOMINATORS = intArrayOf(
        8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250,
        200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4,
    )

    /** 1/8000 到 1/4 秒，以 1/3 級列出（奈秒，由小到大）。 */
    val SHUTTER_STOPS_NS: LongArray =
        LongArray(SHUTTER_DENOMINATORS.size) { (1e9 / SHUTTER_DENOMINATORS[it]).roundToLong() }

    /** 以手機範圍與 [AppSettings] 的上下限過濾快門級數；[range] 為 null 時只用設定上下限。 */
    fun shutterStops(range: LongRange?): List<Long> {
        var lo = AppSettings.MIN_EXPOSURE_NS
        var hi = AppSettings.MAX_EXPOSURE_NS
        if (range != null) {
            lo = max(lo, range.first)
            hi = min(hi, range.last)
        }
        return SHUTTER_STOPS_NS.filter { it in lo..hi }
    }

    val ISO_STOPS: IntArray = intArrayOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500,
        3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600,
    )

    /** 依手機範圍（與設定上下限）過濾 ISO 級數。 */
    fun isoStops(range: IntRange?): List<Int> {
        var lo = AppSettings.MIN_ISO
        var hi = AppSettings.MAX_ISO
        if (range != null) {
            lo = max(lo, range.first)
            hi = min(hi, range.last)
        }
        return ISO_STOPS.filter { it in lo..hi }
    }

    /** 在對數空間找最接近 [value] 的索引；清單為空回傳 -1。 */
    fun nearestIndex(stops: List<Number>, value: Number): Int {
        if (stops.isEmpty()) return -1
        val v = max(value.toDouble(), 1e-9)
        var best = 0
        var bestDist = Double.MAX_VALUE
        for ((i, s) in stops.withIndex()) {
            val d = abs(ln(max(s.toDouble(), 1e-9) / v))
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }

    // ---- 顯示文字 ----

    /** ≥ 1 秒顯示 `"1s"`（整秒以上顯示 `"Ns"`）；否則顯示 `"1/N"`，N 吸附到最近的快門級數分母。 */
    fun shutterLabel(ns: Long): String {
        if (ns >= 1_000_000_000L) {
            val sec = ns / 1e9
            return if (abs(sec - sec.roundToInt()) < 0.05) "${sec.roundToInt()}s"
            else String.format(Locale.US, "%.1fs", sec)
        }
        val d = 1e9 / max(ns, 1L)
        val n = if (d >= SHUTTER_DENOMINATORS.last() && d <= SHUTTER_DENOMINATORS.first()) {
            SHUTTER_DENOMINATORS[nearestIndex(SHUTTER_DENOMINATORS.toList(), d)]
        } else {
            max(1, d.roundToInt())
        }
        return "1/$n"
    }

    /** 曝光補償文字：`"+1.3"`、`"0.0"`、`"-0.7"`。 */
    fun evLabel(ev: Float): String {
        if (abs(ev) < 0.05f) return "0.0"
        return String.format(Locale.US, "%+.1f", ev)
    }

    /** 對焦距離文字：0 為 `"∞"`，否則 `"%.2f m"`（1/屈光度）。 */
    fun focusLabel(diopters: Float): String =
        if (diopters <= 0f) "∞" else String.format(Locale.US, "%.2f m", 1f / diopters)

    // ---- 白平衡 ----

    /**
     * 色溫轉 RGGB 增益（R, Geven, Godd, B）。以 Tanner Helland 黑體近似算 RGB，
     * 增益 = `G/R, 1, 1, G/B`，夾在 0.5～4。
     */
    fun kelvinToGains(kelvin: Int): FloatArray {
        val t = kelvin.coerceIn(1000, 40_000) / 100.0
        val r = if (t <= 66) 255.0 else (329.698727446 * (t - 60).pow(-0.1332047592)).coerceIn(0.0, 255.0)
        val g = if (t <= 66) {
            (99.4708025861 * ln(t) - 161.1195681661).coerceIn(0.0, 255.0)
        } else {
            (288.1221695283 * (t - 60).pow(-0.0755148492)).coerceIn(0.0, 255.0)
        }
        val b = when {
            t >= 66 -> 255.0
            t <= 19 -> 0.0
            else -> (138.5177312231 * ln(t - 10) - 305.0447927307).coerceIn(0.0, 255.0)
        }
        var gr = (g / max(r, 1.0)).toFloat().coerceIn(0.5f, 4f)
        // 近似公式在 6600K 附近有小段不連續（G 突然降低），高於 6600K 時 R 增益不低於 1 以維持單調
        if (t > 66) gr = max(gr, 1f)
        val gb = (g / max(b, 1.0)).toFloat().coerceIn(0.5f, 4f)
        return floatArrayOf(gr, 1f, 1f, gb)
    }

    // ---- 軟體自動曝光 ----

    /**
     * 軟體自動曝光（只有快門或 ISO 其中一項為 AUTO 時使用）。
     *
     * [luma] 是畫面亮度中位數。目標 = `40 × 2^(evComp/2.2)`（夾在 8～200），
     * 誤差 EV = `2.2 × log2(目標 / luma)`；`|誤差| < 1/6` 回傳 null。
     * 步長夾在 ±[maxStepEv]；優先調 ISO，超出範圍的部分再調快門（上限 [maxShutterNs]）。
     * 結果與目前相同時回傳 null。
     */
    fun softwareAeStep(
        luma: Double,
        evComp: Float,
        shutterAuto: Boolean,
        isoAuto: Boolean,
        exposureNs: Long,
        iso: Int,
        shutterRange: LongRange,
        isoRange: IntRange,
        maxShutterNs: Long,
        maxStepEv: Double,
    ): Pair<Long, Int>? {
        val err = aeErrorEv(luma, evComp)
        if (abs(err) < 1.0 / 6.0) return null
        return applyEvStep(
            err.coerceIn(-maxStepEv, maxStepEv),
            shutterAuto, isoAuto, exposureNs, iso, shutterRange, isoRange, maxShutterNs,
        )
    }

    /** 偵測中的慢速自動曝光：`|誤差| ≤ 0.5 EV` 回傳 null，否則固定調整 1/3 EV。 */
    fun slowAeStep(
        luma: Double,
        evComp: Float,
        shutterAuto: Boolean,
        isoAuto: Boolean,
        exposureNs: Long,
        iso: Int,
        shutterRange: LongRange,
        isoRange: IntRange,
        maxShutterNs: Long,
    ): Pair<Long, Int>? {
        val err = aeErrorEv(luma, evComp)
        if (abs(err) <= 0.5) return null
        val step = if (err > 0) 1.0 / 3.0 else -1.0 / 3.0
        return applyEvStep(
            step, shutterAuto, isoAuto, exposureNs, iso, shutterRange, isoRange, maxShutterNs,
        )
    }

    private fun aeErrorEv(luma: Double, evComp: Float): Double {
        val target = (TARGET_LUMA * 2.0.pow(evComp / LUMA_GAMMA)).coerceIn(8.0, 200.0)
        return LUMA_GAMMA * ln(target / max(luma, 1.0)) / ln(2.0)
    }

    private fun applyEvStep(
        stepEv: Double,
        shutterAuto: Boolean,
        isoAuto: Boolean,
        exposureNs: Long,
        iso: Int,
        shutterRange: LongRange,
        isoRange: IntRange,
        maxShutterNs: Long,
    ): Pair<Long, Int>? {
        var newIso = iso
        var newExp = exposureNs
        var remaining = stepEv
        if (isoAuto) {
            val target = (iso * 2.0.pow(remaining)).roundToInt().coerceIn(isoRange.first, isoRange.last)
            newIso = target
            remaining -= ln(target.toDouble() / iso) / ln(2.0)
        }
        if (shutterAuto && abs(remaining) > 1e-6) {
            val hi = max(shutterRange.first, min(shutterRange.last, maxShutterNs))
            newExp = (exposureNs * 2.0.pow(remaining)).roundToLong().coerceIn(shutterRange.first, hi)
        }
        return if (newExp == exposureNs && newIso == iso) null else newExp to newIso
    }

    // ---- 夜空最佳化 ----

    data class NightOptState(val exposureNs: Long, val iso: Int, val iteration: Int)

    sealed interface NightOptResult {
        data class Continue(val state: NightOptState) : NightOptResult
        data class Done(val exposureNs: Long, val iso: Int) : NightOptResult
    }

    /**
     * 夜空最佳化的下一步。背景中位數目標 40，可接受 32～50。
     * 先調 ISO（倍率 `(40/median)^2.2`，夾在 1/4～4，吸附到 ISO 級數）；
     * ISO 到上限仍太暗時快門 ×1.5（上限 `min(100 ms, 手機上限)`）；
     * ISO 到下限仍太亮時快門 ÷1.5（先退回 [shutterMaxForFps]，再退到手機下限）。
     * 第 8 次迭代或參數不再變化時回傳 [NightOptResult.Done]。
     */
    fun nightOptimizeStep(
        state: NightOptState,
        medianLuma: Double,
        shutterMaxForFps: Long,
        isoRange: IntRange,
        shutterRange: LongRange,
    ): NightOptResult {
        val done = NightOptResult.Done(state.exposureNs, state.iso)
        if (medianLuma in NIGHT_MIN_LUMA..NIGHT_MAX_LUMA) return done
        if (state.iteration >= NIGHT_MAX_ITERATIONS) return done

        val dark = medianLuma < NIGHT_MIN_LUMA
        val mult = (TARGET_LUMA / max(medianLuma, 1.0)).pow(LUMA_GAMMA).coerceIn(0.25, 4.0)
        val stops = isoStops(isoRange).ifEmpty { listOf(isoRange.first) }
        var newIso = state.iso
        var newExp = state.exposureNs

        fun stepIso(): Int {
            val raw = (state.iso * mult).roundToInt().coerceIn(isoRange.first, isoRange.last)
            var snapped = stops[nearestIndex(stops, raw)]
            if (dark && snapped <= state.iso) snapped = stops.firstOrNull { it > state.iso } ?: state.iso
            if (!dark && snapped >= state.iso) snapped = stops.lastOrNull { it < state.iso } ?: state.iso
            return snapped.coerceIn(isoRange.first, isoRange.last)
        }

        if (dark) {
            val iso2 = stepIso()
            if (iso2 > state.iso) {
                newIso = iso2
            } else {
                val hi = max(shutterRange.first, min(NIGHT_MAX_SHUTTER_NS, shutterRange.last))
                newExp = (state.exposureNs * 1.5).roundToLong().coerceIn(shutterRange.first, hi)
            }
        } else {
            if (state.exposureNs > shutterMaxForFps) {
                newExp = (state.exposureNs / 1.5).roundToLong()
                    .coerceAtLeast(shutterMaxForFps)
                    .coerceIn(shutterRange.first, shutterRange.last)
            } else {
                val iso2 = stepIso()
                if (iso2 < state.iso) {
                    newIso = iso2
                } else {
                    newExp = (state.exposureNs / 1.5).roundToLong()
                        .coerceIn(shutterRange.first, shutterRange.last)
                }
            }
        }
        if (newExp == state.exposureNs && newIso == state.iso) return done
        return NightOptResult.Continue(NightOptState(newExp, newIso, state.iteration + 1))
    }

    // ---- 亮度量測 ----

    /** 灰階影像亮度中位數（256 格直方圖）。空陣列回傳 0。 */
    fun medianLuma(gray: ByteArray, length: Int = gray.size): Double {
        if (length <= 0) return 0.0
        val hist = IntArray(256)
        for (i in 0 until length) hist[gray[i].toInt() and 0xFF]++
        val half = (length + 1) / 2
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= half) return v.toDouble()
        }
        return 255.0
    }

    /**
     * P010 的 Y 平面（每像素 2 bytes，little-endian，有效值在高 10 位元）轉 8 位元亮度：
     * 取每像素的高位元組（offset `2x+1`）。[dst] 需至少 `width × height` bytes。
     */
    fun p010ToY8(src: ByteBuffer, rowStride: Int, width: Int, height: Int, dst: ByteArray) {
        var o = 0
        for (y in 0 until height) {
            val base = y * rowStride + 1
            for (x in 0 until width) {
                dst[o++] = src.get(base + 2 * x)
            }
        }
    }
}
