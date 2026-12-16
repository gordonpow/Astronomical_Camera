package com.gordonpow.meteorcam.encode

/**
 * 一筆已編碼的影片樣本（H.264 access unit）。
 *
 * 依約定視為不可變：建立後絕對不可修改 [data] 的內容，
 * 因為環形緩衝、待定片段與寫檔執行緒會共用同一個實例。
 */
class EncodedSample(
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val data: ByteArray,
)
