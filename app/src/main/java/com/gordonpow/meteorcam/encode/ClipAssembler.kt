package com.gordonpow.meteorcam.encode

/** 待寫出的片段：樣本、事件資訊與第一個樣本的 pts。 */
data class ClipToWrite<E>(
    val samples: List<EncodedSample>,
    val events: List<E>,
    val firstPtsUs: Long,
)

/**
 * 片段組裝狀態機（IDLE / PENDING）。負責把樣本加入 [ring]，
 * 事件開始後建立待定片段，等所有事件都有決定且後緩衝結束才結算。
 *
 * 非執行緒安全：只能在單一片段執行緒使用。
 */
class ClipAssembler<E>(
    private val ring: EncodedRingBuffer,
    private val preUs: Long,
    private val postUs: Long,
    private val maxClipUs: Long = 30_000_000,
) {
    private class Decided<E>(val accepted: Boolean, val endUs: Long, val info: E?)

    private var pending: MutableList<EncodedSample>? = null
    private val undecided = LinkedHashSet<Long>()
    private val decided = ArrayList<Decided<E>>()

    fun onSample(sample: EncodedSample): List<ClipToWrite<E>> {
        ring.add(sample)
        val p = pending ?: return emptyList()
        p.add(sample)
        val out = ArrayList<ClipToWrite<E>>()
        applyCap(out)
        settleIfReady(out)
        return out
    }

    fun onEventStarted(id: Long, startUs: Long) {
        if (pending == null) {
            pending = ArrayList(ring.snapshotFrom(startUs - preUs))
            decided.clear()
            undecided.clear()
        }
        undecided.add(id)
    }

    fun onDecision(id: Long, accepted: Boolean, endUs: Long, info: E?): List<ClipToWrite<E>> {
        if (pending == null || !undecided.remove(id)) return emptyList()
        decided.add(Decided(accepted, endUs, info))
        val out = ArrayList<ClipToWrite<E>>()
        settleIfReady(out)
        return out
    }

    /** 停止錄影：有被接受的事件就輸出目前樣本，否則丟棄；回到 IDLE。 */
    fun flush(): ClipToWrite<E>? {
        val p = pending ?: return null
        val clip = if (decided.any { it.accepted } && p.isNotEmpty()) buildClip(p) else null
        reset()
        return clip
    }

    private fun reset() {
        pending = null
        undecided.clear()
        decided.clear()
    }

    private fun buildClip(samples: List<EncodedSample>): ClipToWrite<E> =
        ClipToWrite(
            samples.toList(),
            decided.mapNotNull { it.info },
            samples.first().ptsUs,
        )

    private fun settleIfReady(out: MutableList<ClipToWrite<E>>) {
        val p = pending ?: return
        if (undecided.isNotEmpty() || p.isEmpty()) return
        val maxEnd = decided.maxOfOrNull { it.endUs } ?: return
        if (p.last().ptsUs < maxEnd + postUs) return
        if (decided.any { it.accepted }) out.add(buildClip(p))
        reset()
    }

    private fun applyCap(out: MutableList<ClipToWrite<E>>) {
        val p = pending ?: return
        if (p.size < 2 || p.last().ptsUs - p.first().ptsUs <= maxClipUs) return
        if (decided.any { it.accepted }) {
            // 在不超過上限的最後一個關鍵幀前切開
            val limit = p.first().ptsUs + maxClipUs
            var cut = -1
            for (i in 1 until p.size) {
                if (p[i].ptsUs > limit) break
                if (p[i].isKeyFrame) cut = i
            }
            if (cut < 0) return
            val head = ArrayList(p.subList(0, cut))
            val tail = ArrayList(p.subList(cut, p.size))
            out.add(buildClip(head))
            val cutPts = tail.first().ptsUs
            // 只保留後緩衝仍涵蓋到後半段的已決定事件
            decided.removeAll { it.endUs + postUs <= cutPts }
            if (undecided.isEmpty() && decided.isEmpty()) {
                reset()
            } else {
                pending = tail
            }
        } else {
            // 丟棄最舊樣本，直到下一個能讓片段 ≤ 上限的關鍵幀
            val lastPts = p.last().ptsUs
            for (i in 1 until p.size) {
                if (p[i].isKeyFrame && lastPts - p[i].ptsUs <= maxClipUs) {
                    p.subList(0, i).clear()
                    return
                }
            }
        }
    }
}
