package com.gordonpow.meteorcam.encode

/**
 * 已編碼樣本的環形緩衝。
 *
 * 保留最近 [retentionUs] 微秒的樣本，但一定保留「`newestPts - retentionUs` 之前（含）
 * 最近一個關鍵幀」以後的所有樣本，讓快照永遠能從關鍵幀開始。
 *
 * 非執行緒安全：只能在單一片段執行緒使用。
 */
class EncodedRingBuffer(retentionUs: Long) {
    private var retentionUs: Long = retentionUs
    private val samples = ArrayList<EncodedSample>()

    val size: Int get() = samples.size

    /** pts 必須單調遞增。 */
    fun add(sample: EncodedSample) {
        samples.add(sample)
        trim()
    }

    fun setRetention(us: Long) {
        retentionUs = us
        trim()
    }

    fun clear() {
        samples.clear()
    }

    /**
     * 回傳不可變複本：從 pts ≤ [ptsUs] 的最近關鍵幀開始；
     * 沒有符合者就從緩衝中最舊的關鍵幀開始；完全沒有關鍵幀則回傳空清單。
     */
    fun snapshotFrom(ptsUs: Long): List<EncodedSample> {
        var start = -1
        var oldestKey = -1
        for (i in samples.indices) {
            val s = samples[i]
            if (!s.isKeyFrame) continue
            if (oldestKey < 0) oldestKey = i
            if (s.ptsUs <= ptsUs) start = i else break
        }
        if (start < 0) start = oldestKey
        if (start < 0) return emptyList()
        return java.util.Collections.unmodifiableList(ArrayList(samples.subList(start, samples.size)))
    }

    private fun trim() {
        if (samples.isEmpty()) return
        val cutoff = samples.last().ptsUs - retentionUs
        var keep = -1
        for (i in samples.indices) {
            val s = samples[i]
            if (s.ptsUs > cutoff) break
            if (s.isKeyFrame) keep = i
        }
        if (keep > 0) samples.subList(0, keep).clear()
    }
}
