package com.gordonpow.meteorcam.offline

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 產生合成測試影片 `cacheDir/synthetic_meteor.mp4`（1280x720、30 fps、10 秒、H.264）。
 * 內容見 [SyntheticScene]。預期離線分析結果：恰好 1 個候選事件（流星），慢速亮點不是候選事件。
 */
object SyntheticVideoGenerator {
    private const val TIMEOUT_US = 10_000L

    suspend fun generate(context: Context, seed: Long = 42): Result<File> = withContext(Dispatchers.Default) {
        val file = File(context.applicationContext.cacheDir, "synthetic_meteor.mp4")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            file.delete()
            val scene = SyntheticScene(WIDTH, HEIGHT, seed)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, SyntheticScene.FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val mux = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux
            var muxTrack = -1
            var muxStarted = false

            val y = ByteArray(WIDTH * HEIGHT)
            val info = MediaCodec.BufferInfo()
            var frame = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                ensureActive()
                if (!inputDone) {
                    val idx = enc.dequeueInputBuffer(TIMEOUT_US)
                    if (idx >= 0) {
                        if (frame >= SyntheticScene.TOTAL_FRAMES) {
                            enc.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            scene.renderY(frame, y)
                            val size = fillInput(enc, idx, y)
                            val pts = frame * 1_000_000L / SyntheticScene.FPS
                            enc.queueInputBuffer(idx, 0, size, pts, 0)
                            frame++
                        }
                    }
                }
                val out = enc.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxTrack = mux.addTrack(enc.outputFormat)
                        mux.start()
                        muxStarted = true
                    }
                    out >= 0 -> {
                        val buf = enc.getOutputBuffer(out)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxStarted) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            mux.writeSampleData(muxTrack, buf, info)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        enc.releaseOutputBuffer(out, false)
                    }
                }
            }
            Result.success(file)
        } catch (e: kotlinx.coroutines.CancellationException) {
            file.delete()
            throw e
        } catch (e: Exception) {
            file.delete()
            Result.failure(e)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    /** 把 Y 平面填進編碼器輸入，U／V 設為 128；回傳輸入位元組數。 */
    private fun fillInput(enc: MediaCodec, index: Int, y: ByteArray): Int {
        val image = enc.getInputImage(index)
        if (image != null) {
            image.use { img ->
                val planes = img.planes
                val yp = planes[0]
                val yb = yp.buffer
                for (row in 0 until HEIGHT) {
                    yb.position(row * yp.rowStride)
                    if (yp.pixelStride == 1) {
                        yb.put(y, row * WIDTH, WIDTH)
                    } else {
                        for (col in 0 until WIDTH) {
                            yb.position(row * yp.rowStride + col * yp.pixelStride)
                            yb.put(y[row * WIDTH + col])
                        }
                    }
                }
                for (p in 1..2) {
                    val pl = planes[p]
                    val b = pl.buffer
                    for (row in 0 until HEIGHT / 2) {
                        for (col in 0 until WIDTH / 2) {
                            b.put(row * pl.rowStride + col * pl.pixelStride, 128.toByte())
                        }
                    }
                }
            }
            return WIDTH * HEIGHT * 3 / 2
        }
        // 後備：半平面或平面格式都是「Y 在前、色度在後」，色度全為 128 所以排列不影響結果
        val buf = enc.getInputBuffer(index)!!
        buf.clear()
        val total = WIDTH * HEIGHT * 3 / 2
        require(buf.capacity() >= total) { "編碼器輸入緩衝太小" }
        buf.put(y, 0, WIDTH * HEIGHT)
        val chroma = ByteArray(WIDTH * HEIGHT / 2) { 128.toByte() }
        buf.put(chroma)
        return total
    }

    private const val WIDTH = 1280
    private const val HEIGHT = 720
}
