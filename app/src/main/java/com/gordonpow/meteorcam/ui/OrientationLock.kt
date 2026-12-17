package com.gordonpow.meteorcam.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * 全螢幕播放的方向鎖計數。MainActivity 依「偵測中或計數大於 0」統一寫入 requestedOrientation，
 * 避免多處各自讀寫造成卡在鎖定狀態。
 */
object OrientationLock {
    val fullscreenCount = MutableStateFlow(0)

    fun acquire() = fullscreenCount.update { it + 1 }

    fun release() = fullscreenCount.update { (it - 1).coerceAtLeast(0) }
}
