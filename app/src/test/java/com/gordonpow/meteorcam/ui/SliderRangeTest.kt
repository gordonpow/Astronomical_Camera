package com.gordonpow.meteorcam.ui

import com.gordonpow.meteorcam.ui.screens.fitScale
import com.gordonpow.meteorcam.ui.screens.intersectSliderRange
import org.junit.Assert.assertEquals
import org.junit.Test

class SliderRangeTest {
    @Test
    fun 取交集() {
        assertEquals(100.0 to 800.0, intersectSliderRange(50.0, 800.0, 100.0, 3200.0))
    }

    @Test
    fun 裝置範圍為空時用設定範圍() {
        assertEquals(50.0 to 800.0, intersectSliderRange(50.0, 800.0, null, null))
        assertEquals(50.0 to 800.0, intersectSliderRange(50.0, 800.0, 1000.0, 3200.0))
        assertEquals(50.0 to 800.0, intersectSliderRange(50.0, 800.0, 800.0, 3200.0))
    }

    @Test
    fun 旋轉九十度時寬高對調() {
        assertEquals(2f, fitScale(200f, 100f, 100f, 50f, 0), 1e-6f)
        // 影像 100x50 旋轉後為 50x100，放進 200x100 → 縮放 1
        assertEquals(1f, fitScale(200f, 100f, 100f, 50f, 90), 1e-6f)
        assertEquals(1f, fitScale(200f, 100f, 100f, 50f, 270), 1e-6f)
        assertEquals(2f, fitScale(200f, 100f, 100f, 50f, 180), 1e-6f)
    }
}
