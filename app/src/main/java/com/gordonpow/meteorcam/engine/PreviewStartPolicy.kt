package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.camera.CameraState

/**
 * 是否略過 startPreview：預覽已被要求、沒有偵測工作階段，且相機已開啟、正在開啟或重連中。
 * Closed、Error 回傳 false（需要重新開啟）。
 */
internal fun shouldSkipStartPreview(
    previewWanted: Boolean,
    sessionActive: Boolean,
    cameraState: CameraState,
): Boolean {
    if (!previewWanted || sessionActive) return false
    return when (cameraState) {
        CameraState.Opening, is CameraState.Reconnecting, is CameraState.Running -> true
        CameraState.Closed, is CameraState.Error -> false
    }
}
