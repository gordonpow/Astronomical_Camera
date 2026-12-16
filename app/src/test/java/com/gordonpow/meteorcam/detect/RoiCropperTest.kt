package com.gordonpow.meteorcam.detect

import org.junit.Assert.assertEquals
import org.junit.Test

class RoiCropperTest {

    @Test
    fun planRoiSide_testVectors() {
        val cases = listOf(
            Triple(0, 0, 32), Triple(5, 3, 32), Triple(9, 2, 32), Triple(20, 10, 70),
            Triple(66, 22, 224), Triple(167, 54, 224), Triple(201, 33, 242),
            Triple(400, 300, 480), Triple(558, 67, 670),
        )
        for ((w, h, side) in cases) {
            assertEquals("w=$w h=$h", side, RoiCropper.planRoiSide(w, h))
        }
    }

    @Test
    fun roiRect_isCenteredOnBox() {
        val r = RoiCropper.roiRect(BoundingBox(100f, 50f, 140f, 70f), 64)
        // 中心 (120, 60)，邊長 64
        assertEquals(88, r.left)
        assertEquals(28, r.top)
        assertEquals(64, r.side)
    }

    @Test
    fun roiRect_truncatesCornersToInt() {
        // 截斷後 (10,20)-(15,29)，中心 (12.5, 24.5)，side 33 -> floor(12.5-16.5)=-4, floor(24.5-16.5)=8
        val r = RoiCropper.roiRect(BoundingBox(10.9f, 20.9f, 15.9f, 29.9f), 33)
        assertEquals(-4, r.left)
        assertEquals(8, r.top)
    }

    @Test
    fun roiRect_canExceedImage() {
        val r = RoiCropper.roiRect(BoundingBox(0f, 0f, 10f, 10f), 100)
        assertEquals(-45, r.left)
        assertEquals(-45, r.top)
    }

    @Test
    fun planRoiSide_fromBoxUsesTruncatedSize() {
        // 截斷後寬 66、高 22 -> 224
        assertEquals(224, RoiCropper.planRoiSide(BoundingBox(10.9f, 10.9f, 76.9f, 32.9f)))
        assertEquals(32, RoiCropper.planRoiSide(BoundingBox(5f, 5f, 5f, 5f)))
    }
}
