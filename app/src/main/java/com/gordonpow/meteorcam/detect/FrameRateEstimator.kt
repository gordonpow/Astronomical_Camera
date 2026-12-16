package com.gordonpow.meteorcam.detect

/**
 * 以時間戳（奈秒）估計影格間隔：取最近 30 個正值差的中位數。
 * 少於 2 個樣本時回傳預設 33.33 ms。非執行緒安全。
 */
class FrameRateEstimator {
    private val deltasMs = ArrayDeque<Double>()
    private var lastNs: Long? = null

    fun addTimestamp(timestampNs: Long) {
        val prev = lastNs
        lastNs = timestampNs
        if (prev == null) return
        val delta = timestampNs - prev
        if (delta > 0) {
            deltasMs.addLast(delta / 1_000_000.0)
            while (deltasMs.size > WINDOW) deltasMs.removeFirst()
        }
    }

    val frameIntervalMs: Double
        get() {
            if (deltasMs.isEmpty()) return DEFAULT_INTERVAL_MS
            val sorted = deltasMs.sorted()
            val n = sorted.size
            return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
        }

    companion object {
        const val DEFAULT_INTERVAL_MS = 33.33
        private const val WINDOW = 30
    }
}
