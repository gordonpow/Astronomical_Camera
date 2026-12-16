package com.gordonpow.meteorcam.encode

/** 要從分段檔剪出的範圍（絕對 pts，微秒）與其中的事件。起點尚未對齊關鍵影格，由剪輯時往前對齊。 */
data class ClipRange<E>(val startUs: Long, val endUs: Long, val events: List<E>)

/**
 * 片段規劃狀態機（IDLE / PENDING）。不保存樣本，只追蹤時間：
 * 事件開始後從 `startUs − preUs` 開啟待定範圍，等所有事件都有決定且後緩衝結束才結算成 [ClipRange]。
 * 重疊的事件合併成同一個範圍。範圍超過 [maxClipUs] 時在關鍵影格切開，但不會越過最早未決事件的前緩衝起點
 * （YOLO 複查是非同步的，事件開始後要等一段時間才有決定）。
 *
 * 非執行緒安全：只能在單一片段執行緒使用。
 */
class ClipPlanner<E>(
    private val preUs: Long,
    private val postUs: Long,
    private val maxClipUs: Long = preUs + postUs + 30_000_000L,
) {
    private class Decided<E>(val accepted: Boolean, val endUs: Long, val info: E?)

    private var pendingStart: Long? = null
    private var lastPts = Long.MIN_VALUE
    /** 尚未決定的事件 id → 該事件的待定起點（事件開始 − preUs）。 */
    private val undecided = LinkedHashMap<Long, Long>()
    private val decided = ArrayList<Decided<E>>()

    /** 最近的關鍵影格時間（遞增），用來找切點。 */
    private val keyTimes = ArrayList<Long>()

    /**
     * 開啟中的待定範圍起點；沒有為 null（保留規則用它保護分段）。
     * 以待定起點與最早未決事件的起點（事件開始 − preUs）較早者為準。
     */
    fun openRangeStartUs(): Long? {
        val start = pendingStart ?: return null
        return minOf(start, earliestUndecidedStart() ?: start)
    }

    /** 最早未決事件的起點（事件開始 − preUs）；沒有未決事件為 null。 */
    private fun earliestUndecidedStart(): Long? = undecided.values.minOrNull()

    fun onSample(ptsUs: Long, isKey: Boolean): List<ClipRange<E>> {
        lastPts = ptsUs
        if (isKey) keyTimes.add(ptsUs)
        trimKeys()
        if (pendingStart == null) return emptyList()
        val out = ArrayList<ClipRange<E>>()
        applyCap(out)
        settleIfReady(out)
        return out
    }

    fun onEventStarted(id: Long, startUs: Long) {
        val start = startUs - preUs
        if (pendingStart == null) {
            pendingStart = start
            decided.clear()
            undecided.clear()
        } else if (start < pendingStart!!) {
            pendingStart = start
        }
        undecided[id] = start
    }

    fun onDecision(id: Long, accepted: Boolean, endUs: Long, info: E?): List<ClipRange<E>> {
        if (pendingStart == null || undecided.remove(id) == null) return emptyList()
        decided.add(Decided(accepted, endUs, info))
        val out = ArrayList<ClipRange<E>>()
        settleIfReady(out)
        return out
    }

    /** 停止錄影：有被接受的事件就輸出範圍（結尾不超過 [lastPtsUs]），否則丟棄；回到 IDLE。 */
    fun flush(lastPtsUs: Long): ClipRange<E>? {
        val start = pendingStart ?: return null
        val range = if (decided.any { it.accepted }) {
            val end = minOf(lastPtsUs, decided.maxOf { it.endUs } + postUs)
            build(start, maxOf(end, start))
        } else {
            null
        }
        reset()
        return range
    }

    private fun reset() {
        pendingStart = null
        undecided.clear()
        decided.clear()
    }

    private fun build(start: Long, end: Long): ClipRange<E> =
        ClipRange(start, end, decided.mapNotNull { it.info })

    private fun trimKeys() {
        val floor = pendingStart ?: (lastPts - preUs - KEY_HISTORY_US)
        var drop = 0
        while (drop < keyTimes.size && keyTimes[drop] < floor) drop++
        if (drop > 0) keyTimes.subList(0, drop).clear()
    }

    private fun settleIfReady(out: MutableList<ClipRange<E>>) {
        val start = pendingStart ?: return
        if (undecided.isNotEmpty()) return
        val maxEnd = decided.maxOfOrNull { it.endUs } ?: return
        if (lastPts < maxEnd + postUs) return
        if (decided.any { it.accepted }) out.add(build(start, maxEnd + postUs))
        reset()
    }

    private fun applyCap(out: MutableList<ClipRange<E>>) {
        val start = pendingStart ?: return
        if (lastPts - start <= maxClipUs) return
        if (decided.any { it.accepted }) {
            // 在不超過上限的最後一個關鍵影格切開；不可越過最早未決事件的 start − preUs，以免切掉它的前緩衝
            val limit = minOf(start + maxClipUs, earliestUndecidedStart() ?: Long.MAX_VALUE)
            var cut = -1L
            for (k in keyTimes) {
                if (k <= start) continue
                if (k > limit) break
                cut = k
            }
            if (cut < 0) return
            out.add(build(start, cut - 1))
            // 只保留後緩衝仍涵蓋到後半段的已決定事件
            decided.removeAll { it.endUs + postUs <= cut }
            if (undecided.isEmpty() && decided.isEmpty()) reset() else pendingStart = cut
        } else {
            // 丟棄最舊的部分，直到下一個能讓範圍 ≤ 上限的關鍵影格（同樣不可越過最早未決事件的起點）
            val floor = earliestUndecidedStart() ?: Long.MAX_VALUE
            for (k in keyTimes) {
                if (k > floor) break
                if (k > start && lastPts - k <= maxClipUs) {
                    pendingStart = k
                    return
                }
            }
        }
    }

    private companion object {
        /** 沒有開啟中範圍時，關鍵影格清單多保留的時間，足夠涵蓋事件通知的延遲。 */
        const val KEY_HISTORY_US = 60_000_000L
    }
}
