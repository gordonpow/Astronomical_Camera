package com.gordonpow.meteorcam.encode

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SegmentRetentionTest {
    private fun seg(index: Int) =
        Segment(index, File("seg_$index.mp4"), index * 60 * SEC, (index * 60 + 59) * SEC)

    private val segs = (0..5).map { seg(it) }

    private fun del(keep: Int, vararg ranges: LongRange) =
        segmentsToDelete(segs, keep, ranges.toList()).map { it.index }

    @Test
    fun 沒有受保護範圍時刪除所有舊分段() {
        assertEquals(listOf(0, 1, 2), del(3))
    }

    @Test
    fun keepIndex以上的不刪() {
        assertEquals(emptyList<Int>(), del(0))
    }

    @Test
    fun 與待剪範圍重疊的舊分段不刪() {
        // 範圍橫跨分段 1 的後半與分段 2 的前半
        val r = (1 * 60 + 30) * SEC..(2 * 60 + 10) * SEC
        assertEquals(listOf(0), del(3, r))
    }

    @Test
    fun 範圍邊界剛好相接也算重疊() {
        val r = 0L..0L
        assertEquals(listOf(1, 2), del(3, r))
    }

    @Test
    fun 多個範圍各自保護() {
        val r1 = 10 * SEC..20 * SEC
        val r2 = 130 * SEC..140 * SEC
        assertEquals(listOf(1), del(3, r1, r2))
    }
}
