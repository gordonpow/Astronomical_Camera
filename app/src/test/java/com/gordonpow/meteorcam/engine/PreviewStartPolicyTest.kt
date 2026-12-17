package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.camera.CameraMode
import com.gordonpow.meteorcam.camera.CameraState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewStartPolicyTest {

    @Test fun 開啟中與重連中與執行中略過() {
        assertTrue(shouldSkipStartPreview(true, false, CameraState.Opening))
        assertTrue(shouldSkipStartPreview(true, false, CameraState.Reconnecting(1)))
        assertTrue(shouldSkipStartPreview(true, false, CameraState.Running(CameraMode.PREVIEW)))
    }

    @Test fun 已關閉或錯誤時不略過() {
        assertFalse(shouldSkipStartPreview(true, false, CameraState.Closed))
        assertFalse(shouldSkipStartPreview(true, false, CameraState.Error("x")))
    }

    @Test fun 未要求預覽或偵測中不略過() {
        assertFalse(shouldSkipStartPreview(false, false, CameraState.Opening))
        assertFalse(shouldSkipStartPreview(true, true, CameraState.Running(CameraMode.DETECTING)))
    }
}
