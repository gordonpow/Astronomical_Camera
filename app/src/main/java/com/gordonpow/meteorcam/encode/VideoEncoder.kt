package com.gordonpow.meteorcam.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.gordonpow.meteorcam.settings.AppSettings

/**
 * Surface 輸入編碼器：SDR 為 H.264；[hdr] 為 true 時是 HEVC Main10（HLG、BT.2020）。
 * 輸出在自己的 HandlerThread 以非同步回呼取得，
 * 每個樣本複製成不可變的 [EncodedSample] 後交給 [Listener]。
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val fps: Int = 30,
    val hdr: Boolean = false,
    /** HDR 用的編碼器名稱（支援 HEVC Main10 者）；null 時以 MIME 類型挑選。 */
    private val hdrEncoderName: String? = null,
    private val listener: Listener,
) {
    interface Listener {
        fun onSample(sample: EncodedSample)
        fun onFormatChanged(format: MediaFormat)
        fun onError(message: String)
    }

    private val thread = HandlerThread("VideoEncoder").also { it.start() }
    private val handler = Handler(thread.looper)
    private val mime: String = if (hdr) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    private val codec: MediaCodec = createCodec()

    /** 編碼器輸入 Surface，給 Camera2 輸出使用。 */
    val inputSurface: Surface

    /** 最近一次的輸出格式（含 csd-0／csd-1），收到前為 null。 */
    @Volatile
    var outputFormat: MediaFormat? = null
        private set

    private var started = false
    private var released = false
    private var firstSampleLogged = false

    private val endOfStream = Object()

    @Volatile
    private var eosReceived = false

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!isConfig && info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buffer.get(bytes)
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (!firstSampleLogged) {
                            firstSampleLogged = true
                            Log.i(TAG, "第一個輸出樣本 ptsUs=${info.presentationTimeUs}")
                        }
                        listener.onSample(EncodedSample(info.presentationTimeUs, key, bytes))
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    synchronized(endOfStream) {
                        eosReceived = true
                        endOfStream.notifyAll()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "處理輸出緩衝失敗", e)
                listener.onError("編碼器輸出失敗：${e.message}")
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            outputFormat = format
            listener.onFormatChanged(format)
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "編碼器錯誤", e)
            listener.onError("編碼器錯誤：${e.message}")
        }
    }

    init {
        try {
            val bitrateUsed = effectiveBitrate(bitrate, hdr)
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateUsed)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (hdr) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                }
                val cbrOk = try {
                    codec.codecInfo.getCapabilitiesForType(mime)
                        .encoderCapabilities
                        .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                } catch (e: Exception) {
                    false
                }
                if (cbrOk) {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    )
                }
            }
            codec.setCallback(callback, handler)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
        } catch (e: Exception) {
            runCatching { codec.release() }
            thread.quitSafely()
            throw e
        }
    }

    private fun createCodec(): MediaCodec {
        if (hdr) {
            val name = hdrEncoderName
            return if (name != null) MediaCodec.createByCodecName(name)
            else MediaCodec.createEncoderByType(mime)
        }
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        }
        val name = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) }.getOrNull()
        return if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(mime)
    }

    @Synchronized
    fun start() {
        if (started || released) return
        started = true
        codec.start()
    }

    /** 結束輸入、短暫等待排空後釋放全部資源；可重複呼叫。 */
    fun stop() {
        synchronized(this) {
            if (released) return
            released = true
        }
        if (started) {
            try {
                codec.signalEndOfInputStream()
                synchronized(endOfStream) {
                    val deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS
                    while (!eosReceived) {
                        val left = deadline - System.currentTimeMillis()
                        if (left <= 0) break
                        endOfStream.wait(left)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "結束輸入串流失敗", e)
            }
            runCatching { codec.stop() }
        }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "VideoEncoder"
        const val DRAIN_TIMEOUT_MS = 500L
    }
}

private const val HDR_BITRATE_FACTOR = 1.25

/** 編碼器實際使用的位元率：HDR（HEVC）為設定值的 1.25 倍，不超過上限。 */
fun effectiveBitrate(bitrate: Int, hdr: Boolean): Int =
    if (hdr) (bitrate * HDR_BITRATE_FACTOR).toInt().coerceAtMost(AppSettings.MAX_BITRATE) else bitrate
