package com.gordonpow.meteorcam.clips

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearlyBlackTest {
    @Test
    fun allBlackIsNearlyBlack() {
        assertTrue(isNearlyBlack(IntArray(256) { 0xFF000000.toInt() }))
    }

    @Test
    fun emptyIsNearlyBlack() {
        assertTrue(isNearlyBlack(IntArray(0)))
    }

    @Test
    fun brightImageIsNotBlack() {
        assertFalse(isNearlyBlack(IntArray(256) { 0xFF808080.toInt() }))
    }

    @Test
    fun dimButAboveThresholdIsNotBlack() {
        assertFalse(isNearlyBlack(IntArray(256) { 0xFF050505.toInt() }))
    }

    @Test
    fun justBelowThresholdIsBlack() {
        assertTrue(isNearlyBlack(IntArray(256) { 0xFF020202.toInt() }))
    }
}
