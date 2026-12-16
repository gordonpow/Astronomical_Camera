package com.gordonpow.meteorcam.encode

/** 測試用：30 fps、每 30 張一個關鍵幀的合成樣本。 */
internal const val FRAME_US = 33_333L
internal const val SEC = 1_000_000L

internal fun sampleAt(i: Int): EncodedSample =
    EncodedSample(i * FRAME_US, i % 30 == 0, ByteArray(1))
