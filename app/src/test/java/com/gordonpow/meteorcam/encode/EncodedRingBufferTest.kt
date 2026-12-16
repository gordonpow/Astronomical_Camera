package com.gordonpow.meteorcam.encode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncodedRingBufferTest {
    @Test
    fun snapshotStartsAtKeyframe() {
        val ring = EncodedRingBuffer(10 * SEC)
        for (i in 0 until 100) ring.add(sampleAt(i))
        val snap = ring.snapshotFrom(45 * FRAME_US)
        assertTrue(snap.first().isKeyFrame)
        assertEquals(30 * FRAME_US, snap.first().ptsUs)
        assertEquals(70, snap.size)
    }

    @Test
    fun snapshotBeforeOldestUsesOldestKeyframe() {
        val ring = EncodedRingBuffer(10 * SEC)
        for (i in 5 until 100) ring.add(sampleAt(i))
        assertEquals(30 * FRAME_US, ring.snapshotFrom(0).first().ptsUs)
    }

    @Test
    fun noKeyframeGivesEmpty() {
        val ring = EncodedRingBuffer(10 * SEC)
        for (i in 1 until 10) ring.add(sampleAt(i))
        assertTrue(ring.snapshotFrom(5 * FRAME_US).isEmpty())
    }

    @Test
    fun trimKeepsNeededKeyframe() {
        val ring = EncodedRingBuffer(2 * SEC)
        for (i in 0..134) ring.add(sampleAt(i))
        // newest = 134 幀 (~4.47s)，cutoff ~2.47s -> 保留 2s 處關鍵幀（第 60 幀）
        val snap = ring.snapshotFrom(0)
        assertEquals(60 * FRAME_US, snap.first().ptsUs)
        assertTrue(snap.first().isKeyFrame)
        assertEquals(75, snap.size)
    }

    @Test
    fun snapshotIsImmutableCopy() {
        val ring = EncodedRingBuffer(10 * SEC)
        for (i in 0 until 40) ring.add(sampleAt(i))
        val snap = ring.snapshotFrom(0)
        ring.add(sampleAt(40))
        assertEquals(40, snap.size)
    }

    @Test
    fun setRetentionAndClear() {
        val ring = EncodedRingBuffer(10 * SEC)
        for (i in 0 until 150) ring.add(sampleAt(i))
        ring.setRetention(1 * SEC)
        assertEquals(90 * FRAME_US, ring.snapshotFrom(0).first().ptsUs)
        ring.clear()
        assertTrue(ring.snapshotFrom(0).isEmpty())
    }
}
