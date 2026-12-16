package com.gordonpow.meteorcam.encode

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SegmentSelectTest {
    private fun seg(index: Int, firstSec: Int, lastSec: Int, gen: Int = 0) =
        Segment(index, File("seg_$index.mp4"), firstSec * SEC, lastSec * SEC, gen)

    private val segs = listOf(seg(3, 0, 59), seg(4, 60, 119), seg(5, 120, 179))

    private fun pick(start: Int, end: Int, list: List<Segment> = segs) =
        selectSegments(list, start * SEC, end * SEC).map { it.index }

    @Test
    fun 單段() {
        assertEquals(listOf(4), pick(70, 100))
    }

    @Test
    fun 跨兩段() {
        assertEquals(listOf(3, 4), pick(50, 70))
    }

    @Test
    fun 跨三段() {
        assertEquals(listOf(3, 4, 5), pick(10, 150))
    }

    @Test
    fun 起點早於第一段時從可用的第一段開始() {
        assertEquals(listOf(3, 4), pick(-30, 70))
    }

    @Test
    fun 結尾晚於最後一段時到最後一段為止() {
        assertEquals(listOf(5), pick(150, 400))
    }

    @Test
    fun 完全沒有重疊() {
        assertEquals(emptyList<Int>(), pick(500, 600))
    }

    @Test
    fun 起點落在兩段之間的縫隙() {
        val gap = listOf(seg(1, 0, 59), seg(2, 61, 120))
        assertEquals(listOf(2), selectSegments(gap, 60 * SEC + 500_000, 100 * SEC).map { it.index })
    }

    @Test
    fun 遇到缺口就截斷() {
        val gap = listOf(seg(3, 0, 59), seg(5, 120, 179))
        assertEquals(listOf(3), pick(30, 150, gap))
    }

    @Test
    fun 遇到不同編碼器代數就截斷() {
        val gens = listOf(seg(3, 0, 59, gen = 0), seg(4, 60, 119, gen = 1))
        assertEquals(listOf(3), pick(30, 100, gens))
    }

    @Test
    fun 輸入順序不影響結果() {
        assertEquals(listOf(3, 4), pick(50, 70, segs.reversed()))
    }
}
