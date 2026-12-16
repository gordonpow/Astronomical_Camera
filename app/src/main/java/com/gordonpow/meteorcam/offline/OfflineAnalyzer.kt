package com.gordonpow.meteorcam.offline

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.gordonpow.meteorcam.detect.DetectorConfig
import com.gordonpow.meteorcam.detect.EventAccumulator
import com.gordonpow.meteorcam.detect.EventTracker
import com.gordonpow.meteorcam.detect.FrameDetector
import com.gordonpow.meteorcam.detect.FrameRateEstimator
import com.gordonpow.meteorcam.detect.FrameResult
import com.gordonpow.meteorcam.detect.MeteorClassifier
import com.gordonpow.meteorcam.detect.RejectReason
import com.gordonpow.meteorcam.detect.TrackerConfig
import com.gordonpow.meteorcam.detect.YoloRecheck
import com.gordonpow.meteorcam.detect.TrackerOutput
import com.gordonpow.meteorcam.encode.SegmentMeta
import com.gordonpow.meteorcam.engine.FloodGuard
import com.gordonpow.meteorcam.engine.RecheckReason
import com.gordonpow.meteorcam.engine.RecheckRunner
import com.gordonpow.meteorcam.engine.unjudged
import com.gordonpow.meteorcam.engine.analysisToVideoScale
import com.gordonpow.meteorcam.engine.boxTooLarge
import com.gordonpow.meteorcam.engine.floodRejected
import com.gordonpow.meteorcam.engine.saveDecision
import com.gordonpow.meteorcam.engine.scaleSegments
import com.gordonpow.meteorcam.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

/** 離線分析的單一事件（含被否決的事件）。 */
data class OfflineEvent(
    val id: Long,
    /** 事件在影片內的開始時間（秒，取影格時間戳）。 */
    val startSec: Double,
    val durationMs: Long,
    val frameCount: Int,
    val mlScore: Float?,
    /** 候選事件：分類器接受與否；被追蹤器否決的事件為 null。 */
    val accepted: Boolean?,
    /** 繁體中文：持續太久／影格太少／軌跡太短；候選事件為 null。 */
    val rejectReason: String?,
    /** 事件結束時間（秒）。 */
    val endSec: Double = 0.0,
    /** 候選事件的線段（影片像素座標）；被否決的事件為空。 */
    val segments: List<SegmentMeta> = emptyList(),
    val peakBrightness: Float = 0f,
    val mlSkipped: Boolean = false,
    /** YOLO 複查判出的類別名稱；沒有為 null。 */
    val recheckClass: String? = null,
    /** MobileNet 背景過濾的背景機率；沒有跑為 null。 */
    val pBackground: Float? = null,
    /** AI 複查否決或未判斷的原因（RecheckReason 的小寫名稱，與片段 JSON 的 reject_reason 相同）；通過為 null。 */
    val aiRejectReason: String? = null,
    /** 候選事件的 AI 輸入縮圖（224x224 灰階，row-major）；沒有影像時為 null。 */
    val preview: ByteArray? = null,
)

/** 離線分析報告。[error] 不為 null 時代表分析失敗，其餘欄位僅供參考。 */
data class OfflineReport(
    val events: List<OfflineEvent>,
    val framesProcessed: Int,
    val videoFps: Double,
    val avgFrameMs: Double,
    val p95FrameMs: Double,
    val processingFps: Double,
    /** 處理幀率 ≥ 影片幀率的一半。 */
    val meetsRealtime: Boolean,
    val modelAvailable: Boolean,
    val error: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /** 影片時長（微秒）；format 沒有時用最後影格 pts。 */
    val durationUs: Long = 0,
    val rotationDegrees: Int = 0,
) {
    /** 通過追蹤器的候選事件數（accepted 不為 null）。 */
    val candidateCount: Int get() = events.count { it.accepted != null }
}

/** 每影格處理時間統計。 */
data class TimingStats(
    val avgFrameMs: Double,
    val p95FrameMs: Double,
    val processingFps: Double,
    val meetsRealtime: Boolean,
)

/**
 * 由每影格處理耗時（奈秒）計算統計。P95 取最近排名法（nearest-rank）。
 * 沒有資料時全為 0、meetsRealtime 為 false。
 */
fun computeTimingStats(frameNanos: LongArray, videoFps: Double): TimingStats {
    if (frameNanos.isEmpty()) return TimingStats(0.0, 0.0, 0.0, false)
    val avgMs = frameNanos.sum() / frameNanos.size / 1e6
    val sorted = frameNanos.sortedArray()
    val rank = ceil(0.95 * sorted.size).toInt().coerceIn(1, sorted.size)
    val p95Ms = sorted[rank - 1] / 1e6
    val fps = if (avgMs > 0.0) 1000.0 / avgMs else Double.POSITIVE_INFINITY
    return TimingStats(avgMs, p95Ms, fps, fps >= videoFps / 2.0)
}

/**
 * 離線分析：用 MediaExtractor + MediaCodec 解碼影片，跑與即時管線相同的
 * 偵測 → 追蹤 → 累積 → 分類流程，輸出事件清單與效能數據。
 * 需要 OpenCV 已載入（[com.gordonpow.meteorcam.MeteorApp] 啟動時載入）。
 */
class OfflineAnalyzer(context: Context) {
    private val app = context.applicationContext

    /** 不會因壞檔丟例外（取消除外）：失敗時回傳帶 [OfflineReport.error] 的報告。 */
    suspend fun analyze(
        uri: Uri,
        settings: AppSettings,
        onProgress: (Float) -> Unit,
        frameLog: ((result: FrameResult, outputs: List<TrackerOutput>) -> Unit)? = null,
    ): OfflineReport = withContext(Dispatchers.Default) {
        val s = settings.validated()
        val detector = FrameDetector(
            DetectorConfig(analysisWidth = s.analysisWidth, minLineFraction = s.minLineFraction),
        )
        val estimator = FrameRateEstimator()
        var trackerMinLine = detector.minLineLengthPx
        val tracker = EventTracker(TrackerConfig(trackerMinLine, s.maxEventMs.toLong(), s.minFrames))
        val accumulator = EventAccumulator()
        val classifier = MeteorClassifier(app)
        val yolo = YoloRecheck(app)
        val runner = RecheckRunner(classifier, yolo)
        val floodGuard = FloodGuard()
        val zeroMat = Mat()
        val stretched = Mat()
        var fullRange = false
        var rangeChecked = false
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val events = ArrayList<OfflineEvent>()
        val frameNanos = ArrayList<Long>()
        var formatFps = 0.0
        var firstTs = -1L
        var lastTs = 0L
        val modelAvailable = classifier.isAvailable || yolo.isAvailable
        var lastImageWidth = 0
        var lastGrayCols = 0
        var videoWidth = 0
        var videoHeight = 0
        var rotationDegrees = 0

        // 事件 id -> 開始時間與最近更新（供被否決事件使用）
        class Track(val startNs: Long) {
            var lastNs = startNs
            var frames = 0
            var lastFrameTs = -1L
        }
        val tracks = HashMap<Long, Track>()

        suspend fun handle(outs: List<TrackerOutput>, images: List<com.gordonpow.meteorcam.detect.EventImages>) {
            for (o in outs) {
                when (o) {
                    is TrackerOutput.Started -> tracks[o.id] = Track(o.timestampNs)
                    is TrackerOutput.Updated -> tracks[o.id]?.let {
                        it.lastNs = o.timestampNs
                        if (it.lastFrameTs != o.timestampNs) it.frames++
                        it.lastFrameTs = o.timestampNs
                    }
                    is TrackerOutput.Rejected -> {
                        val t = tracks[o.id]
                        events.add(
                            OfflineEvent(
                                id = o.id,
                                startSec = (t?.startNs ?: 0L) / 1e9,
                                durationMs = if (t == null) 0L else (t.lastNs - t.startNs) / 1_000_000L,
                                frameCount = t?.frames ?: 0,
                                mlScore = null,
                                accepted = null,
                                rejectReason = reasonText(o.reason),
                                endSec = (t?.lastNs ?: 0L) / 1e9,
                            ),
                        )
                    }
                    is TrackerOutput.Candidate -> {
                        val e = o.event
                        val img = images.firstOrNull { it.eventId == e.id }
                        // 與即時管線相同：洪水防護 → MobileNet 背景過濾 → YOLO；沒有判斷出結果視為接受（未判斷）
                        coroutineContext.ensureActive()
                        val flood = floodGuard.onCandidate(e.startNs / 1_000_000L) ||
                            boxTooLarge(e.bbox.right - e.bbox.left, e.bbox.bottom - e.bbox.top, lastGrayCols)
                        val result = when {
                            flood -> floodRejected()
                            img == null -> unjudged(RecheckReason.NO_STACK)
                            else -> runner.run(img, e.bbox, s.aiThreshold)
                        }
                        val decision = saveDecision(result, s.keepRejectedClips)
                        val score = result.score
                        events.add(
                            OfflineEvent(
                                id = e.id,
                                startSec = e.startNs / 1e9,
                                durationMs = e.durationMs,
                                frameCount = e.frameCount,
                                mlScore = score,
                                accepted = decision.aiAccepted,
                                rejectReason = null,
                                endSec = e.endNs / 1e9,
                                segments = scaleSegments(
                                    e.segments.map { it.segment },
                                    analysisToVideoScale(lastImageWidth, lastGrayCols),
                                ),
                                peakBrightness = e.peakBrightness.toFloat(),
                                mlSkipped = decision.mlSkipped,
                                recheckClass = result.cls,
                                pBackground = result.pBackground,
                                aiRejectReason = result.reason?.jsonName,
                                preview = img?.roiGray,
                            ),
                        )
                    }
                }
            }
        }

        try {
            extractor.setDataSource(app, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    track = i; format = f; break
                }
            }
            if (track < 0 || format == null) return@withContext failReport("找不到影片軌，無法分析此檔案", modelAvailable)
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            rotationDegrees = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            } else 0
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                formatFps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                    .recoverCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }
                    .getOrDefault(0.0)
            }
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgress = -1f
            while (!outputDone) {
                ensureActive()
                if (!inputDone) {
                    val idx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (idx >= 0) {
                        val buf = dec.getInputBuffer(idx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (out < 0) continue
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                val image: Image? = if (info.size > 0) dec.getOutputImage(out) else null
                try {
                    if (image != null) {
                        val ts = info.presentationTimeUs * 1000L
                        if (firstTs < 0) firstTs = ts
                        lastTs = ts
                        val plane = image.planes[0]
                        if (firstTs == ts) {
                            android.util.Log.d(
                                "OfflineAnalyzer",
                                "first frame ${image.width}x${image.height} fmt=${image.format} crop=${image.cropRect} " +
                                    "rowStride=${plane.rowStride} pixelStride=${plane.pixelStride} " +
                                    "bufCap=${plane.buffer.capacity()} codec=${dec.name} outFmt=${dec.outputFormat}",
                            )
                        }
                        val crop = image.cropRect
                        val imgW = if (crop.width() > 0) crop.width() else image.width
                        val imgH = if (crop.height() > 0) crop.height() else image.height
                        if (videoWidth == 0) { videoWidth = imgW; videoHeight = imgH }
                        val t0 = System.nanoTime()
                        estimator.addTimestamp(ts)
                        val interval = estimator.frameIntervalMs
                        val r = detector.process(ts, plane.buffer, plane.rowStride, image.width, image.height, interval)
                        if (detector.minLineLengthPx != trackerMinLine) {
                            trackerMinLine = detector.minLineLengthPx
                            tracker.updateConfig(TrackerConfig(trackerMinLine, s.maxEventMs.toLong(), s.minFrames))
                        }
                        lastImageWidth = imgW
                        lastGrayCols = r.gray.cols()
                        val outs = tracker.process(ts, if (r.globalChange) emptyList() else r.segments, interval)
                        frameLog?.invoke(r, outs)
                        // 全域變化或暖機時的差分不可疊進事件累積圖，改傳全 0
                        val diff = if (r.globalChange || r.warmingUp) {
                            if (zeroMat.rows() != r.diff.rows() || zeroMat.cols() != r.diff.cols()) {
                                zeroMat.create(r.diff.rows(), r.diff.cols(), CvType.CV_8UC1)
                                zeroMat.setTo(Scalar(0.0))
                            }
                            zeroMat
                        } else r.diff
                        val raw = if (r.globalChange || r.warmingUp) null else r.raw
                        var recheck = if (r.globalChange || r.warmingUp) null else r.recheckGray
                        if (!rangeChecked) {
                            // 解碼輸出不是全範圍（含沒有提供）時，Y 值為 16..235，複查疊加要拉伸成 0..255
                            rangeChecked = true
                            val fmt = runCatching { dec.outputFormat }.getOrNull()
                            fullRange = fmt != null && fmt.containsKey(MediaFormat.KEY_COLOR_RANGE) &&
                                fmt.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
                        }
                        if (recheck != null && !fullRange) {
                            recheck.convertTo(stretched, CvType.CV_8U, 255.0 / 219.0, -16.0 * 255.0 / 219.0)
                            recheck = stretched
                        }
                        val images = accumulator.onFrame(diff, raw, outs, interval, recheck, ts)
                        handle(outs, images)
                        frameNanos.add(System.nanoTime() - t0)
                        if (durationUs > 0) {
                            val p = (info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f)
                            if (p - lastProgress >= 0.01f) {
                                lastProgress = p
                                onProgress(p)
                            }
                        }
                    }
                } finally {
                    image?.close()
                    dec.releaseOutputBuffer(out, false)
                }
            }

            // 影片結束：關閉進行中事件
            if (frameNanos.isNotEmpty()) {
                val outs = tracker.flush(lastTs)
                if (outs.isNotEmpty()) {
                    if (zeroMat.empty()) {
                        // 沒有可用尺寸時無法累積；此時不可能有進行中的事件
                    } else {
                        handle(outs, accumulator.onFrame(zeroMat, null, outs, estimator.frameIntervalMs, null, lastTs))
                    }
                }
            }
            onProgress(1f)

            val n = frameNanos.size
            if (n == 0) return@withContext failReport("影片沒有可解碼的影格", modelAvailable)
            val measuredFps = if (n > 1 && lastTs > firstTs) (n - 1) * 1e9 / (lastTs - firstTs) else 0.0
            val videoFps = if (measuredFps > 0) measuredFps else formatFps
            val stats = computeTimingStats(frameNanos.toLongArray(), videoFps)
            OfflineReport(
                events = events.sortedBy { it.startSec },
                framesProcessed = n,
                videoFps = videoFps,
                avgFrameMs = stats.avgFrameMs,
                p95FrameMs = stats.p95FrameMs,
                processingFps = stats.processingFps,
                meetsRealtime = stats.meetsRealtime,
                modelAvailable = modelAvailable,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                durationUs = if (durationUs > 0) durationUs else lastTs / 1000L,
                rotationDegrees = rotationDegrees,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failReport("分析失敗：${e.message ?: e.javaClass.simpleName}", modelAvailable)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { accumulator.releaseAll() }
            runCatching { detector.release() }
            runCatching { zeroMat.release() }
            runCatching { stretched.release() }
            runCatching { classifier.close() }
            runCatching { yolo.close() }
        }
    }

    private fun failReport(message: String, modelAvailable: Boolean) = OfflineReport(
        events = emptyList(),
        framesProcessed = 0,
        videoFps = 0.0,
        avgFrameMs = 0.0,
        p95FrameMs = 0.0,
        processingFps = 0.0,
        meetsRealtime = false,
        modelAvailable = modelAvailable,
        error = message,
    )

    private fun reasonText(r: RejectReason): String = when (r) {
        RejectReason.TOO_LONG -> "持續太久"
        RejectReason.TOO_FEW_FRAMES -> "影格太少"
        RejectReason.TOO_SHORT -> "軌跡太短"
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}
