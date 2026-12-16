package com.gordonpow.meteorcam.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.gordonpow.meteorcam.camera.AnalysisFrame
import com.gordonpow.meteorcam.camera.CameraController
import com.gordonpow.meteorcam.camera.CameraMode
import com.gordonpow.meteorcam.camera.CameraState
import com.gordonpow.meteorcam.detect.DetectorConfig
import com.gordonpow.meteorcam.detect.EventAccumulator
import com.gordonpow.meteorcam.detect.EventImages
import com.gordonpow.meteorcam.detect.EventTracker
import com.gordonpow.meteorcam.detect.FrameDetector
import com.gordonpow.meteorcam.detect.FrameRateEstimator
import com.gordonpow.meteorcam.detect.FrameResult
import com.gordonpow.meteorcam.detect.MeteorClassifier
import com.gordonpow.meteorcam.detect.TrackerConfig
import com.gordonpow.meteorcam.detect.TrackerOutput
import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipAssembler
import com.gordonpow.meteorcam.encode.ClipToWrite
import com.gordonpow.meteorcam.encode.ClipWriter
import com.gordonpow.meteorcam.encode.EncodedRingBuffer
import com.gordonpow.meteorcam.encode.EncodedSample
import com.gordonpow.meteorcam.encode.VideoEncoder
import com.gordonpow.meteorcam.settings.AppSettings
import com.gordonpow.meteorcam.settings.SettingsRepository
import com.gordonpow.meteorcam.training.TrainingSampleStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as withJavaLock

/**
 * 程序層級的偵測引擎：串起相機、偵測管線、編碼器、片段組裝與寫檔。
 *
 * 執行緒模型：
 * - 相機執行緒：[CameraController.Listener.onFrame] 同步跑偵測、追蹤、累積與分類（持有 [pipelineLock]）。
 * - 編碼執行緒：只把樣本 trySend 進 [ClipCommand] 通道，永不阻塞。
 * - 片段執行緒（`Dispatchers.Default.limitedParallelism(1)`）：唯一碰 [EncodedRingBuffer] 與 [ClipAssembler] 的協程。
 * - IO 協程：[ClipWriter] 寫檔、訓練樣本儲存。
 * - 控制序列：start／stop 在單一平行度的調度器上以 [control] 互斥鎖依序執行。
 */
class MeteorEngine(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val trainingStore: TrainingSampleStore,
) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controlDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val clipDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val control = Mutex()

    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val _preview = MutableStateFlow<PreviewFrame?>(null)
    val preview: StateFlow<PreviewFrame?> = _preview.asStateFlow()

    /** UI 在暗螢幕模式或不可見時設為 false，引擎就不再產生預覽點陣圖。 */
    @Volatile
    var previewEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) _preview.value = null
        }

    @Volatile
    private var settings = AppSettings()

    // ---- 偵測管線（相機執行緒使用，變更需持有 pipelineLock） ----
    private val pipelineLock = ReentrantLock()
    private val detector = FrameDetector(DetectorConfig())
    private var estimator = FrameRateEstimator()
    private var tracker = EventTracker(TrackerConfig(minLineLengthPx = detector.minLineLengthPx))
    private val accumulator = EventAccumulator()
    private val classifier = MeteorClassifier(app)
    private val zeroMat = Mat()
    private val rgbaMat = Mat()
    private val previewBitmaps = arrayOfNulls<Bitmap>(2)
    private var previewIndex = 0
    private var lastPreviewMs = 0L
    private var lastTrackerMinLine = -1f
    private var lastFrameTs = 0L
    private var lastAnalysisWidth = 0

    // ---- 計數 ----
    private val framesAnalyzed = AtomicLong(0)
    private val candidates = AtomicInteger(0)
    private val clipsSaved = AtomicInteger(0)
    @Volatile private var droppedBaseline = 0L
    @Volatile private var lastFps = 0f
    @Volatile private var lastIntervalMs = FrameRateEstimator.DEFAULT_INTERVAL_MS
    private var windowStartMs = 0L
    private var windowFrames = 0

    // ---- 狀態旗標 ----
    private val sessionActive = AtomicBoolean(false)
    @Volatile private var detecting = false
    @Volatile private var previewWanted = false
    @Volatile private var wallOffsetMs = System.currentTimeMillis()

    // ---- 偵測工作階段資源 ----
    @Volatile private var encoder: VideoEncoder? = null
    @Volatile private var encoderWidth = 1920
    @Volatile private var encoderHeight = 1080
    @Volatile private var clipChannel: Channel<ClipCommand>? = null
    private var clipJob: Job? = null
    @Volatile private var orientationDegrees = 0

    private val cameraListener = object : CameraController.Listener {
        override fun onFrame(frame: AnalysisFrame) = handleFrame(frame)
        override fun onStateChanged(state: CameraState) = handleCameraState(state)
    }
    private val camera = CameraController(app, cameraListener)

    private val appVersion: String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    private val abnormalCheck: Job

    init {
        publishModelStatus()
        abnormalCheck = scope.launch {
            if (settingsRepository.detectionRunning.first()) {
                _status.update { it.copy(abnormalLastRun = true) }
            }
        }
        scope.launch { settingsRepository.settings.collect { applySettings(it) } }
        scope.launch {
            val manual = runCatching { camera.capabilities?.manualSensorSupported }.getOrNull() == true
            _status.update { it.copy(manualSupported = manual) }
        }
    }

    // ================= 公開 API =================

    /** 後鏡頭能力（唯讀穿透，供設定畫面限制 ISO 範圍；讀不到為 null）。 */
    val capabilities: com.gordonpow.meteorcam.camera.CameraCapabilities?
        get() = runCatching { camera.capabilities }.getOrNull()

    fun startPreview() {
        scope.launch(controlDispatcher) {
            control.withLock {
                if (sessionActive.get()) return@withLock
                val s = settingsRepository.settings.first()
                settings = s
                resetPipeline()
                droppedBaseline = camera.droppedFrames
                previewWanted = true
                camera.start(CameraMode.PREVIEW, s, null)
            }
        }
    }

    fun stopPreview() {
        scope.launch(controlDispatcher) {
            control.withLock {
                if (sessionActive.get()) return@withLock
                previewWanted = false
                camera.stop()
                _preview.value = null
                _status.update { it.copy(mode = EngineMode.IDLE) }
            }
        }
    }

    fun startDetection(displayRotationDegrees: Int) {
        if (!sessionActive.compareAndSet(false, true)) return
        _status.update { it.copy(mode = EngineMode.DETECTING, errorMessage = null, lastStopReason = null) }
        scope.launch(controlDispatcher) {
            control.withLock { doStart(displayRotationDegrees) }
        }
    }

    fun stopDetection(reason: String?) = requestStop(reason, isError = false)

    /** 使用者匯入新模型後呼叫。 */
    fun reloadModel() {
        pipelineLock.withJavaLock { classifier.reload() }
        publishModelStatus()
    }

    /** UI 顯示非正常結束提示後呼叫。 */
    fun clearAbnormalFlag() {
        _status.update { it.copy(abnormalLastRun = false) }
        scope.launch { if (!sessionActive.get()) settingsRepository.setDetectionRunning(false) }
    }

    // ================= 啟動／停止 =================

    private suspend fun doStart(displayRotationDegrees: Int) {
        abnormalCheck.join()
        val s = settingsRepository.settings.first()
        settings = s
        val caps = runCatching { camera.capabilities }.getOrNull()
        orientationDegrees = caps?.orientationHint(displayRotationDegrees) ?: 0

        val channel = Channel<ClipCommand>(Channel.UNLIMITED)
        val enc = createEncoder(1920, 1080, s, channel)
            ?: createEncoder(1280, 720, s, channel)
        if (enc == null) {
            failStart("無法建立影片編碼器")
            return
        }
        encoder = enc
        clipChannel = channel
        clipJob = launchClipConsumer(channel, s)

        framesAnalyzed.set(0)
        candidates.set(0)
        clipsSaved.set(0)
        droppedBaseline = camera.droppedFrames
        pipelineLock.withJavaLock {
            resetPipelineLocked()
            detecting = true
        }
        previewWanted = false
        settingsRepository.setDetectionRunning(true)
        publishCounters()
        val fallback: () -> android.view.Surface? = {
            // 在相機執行緒呼叫：降到 1280x720 重建編碼器
            val old = encoder
            val fresh = createEncoder(1280, 720, settings, channel)
            if (fresh != null) {
                encoder = fresh
                if (old != null) scope.launch(Dispatchers.IO) { runCatching { old.stop() } }
                fresh.inputSurface
            } else {
                null
            }
        }
        camera.start(CameraMode.DETECTING, s, enc.inputSurface, fallback)
    }

    private fun failStart(message: String) {
        clipChannel?.close()
        clipChannel = null
        sessionActive.set(false)
        detecting = false
        _status.update { it.copy(mode = EngineMode.ERROR, errorMessage = message) }
    }

    private fun createEncoder(
        width: Int,
        height: Int,
        s: AppSettings,
        channel: Channel<ClipCommand>,
    ): VideoEncoder? = try {
        val e = VideoEncoder(width, height, s.bitrate, 30, object : VideoEncoder.Listener {
            override fun onSample(sample: EncodedSample) {
                channel.trySend(ClipCommand.Sample(sample))
            }

            override fun onFormatChanged(format: MediaFormat) = Unit

            override fun onError(message: String) {
                Log.e(TAG, message)
                requestStop(message, isError = true)
            }
        })
        e.start()
        encoderWidth = width
        encoderHeight = height
        e
    } catch (e: Exception) {
        Log.e(TAG, "建立編碼器失敗 ${width}x$height", e)
        null
    }

    private fun requestStop(reason: String?, isError: Boolean) {
        scope.launch(controlDispatcher) {
            control.withLock { doStop(reason, isError) }
        }
    }

    private suspend fun doStop(reason: String?, isError: Boolean) {
        if (!sessionActive.get()) return
        val channel = clipChannel
        val job = clipJob

        // 1. 關閉所有進行中事件，送出決定
        pipelineLock.withJavaLock {
            val ts = lastFrameTs
            val outs = tracker.flush(ts)
            val images = if (!zeroMat.empty()) accumulator.onFrame(zeroMat, null, outs, lastIntervalMs) else emptyList()
            handleOutputs(outs, images, ts)
            accumulator.releaseAll()
            detecting = false
        }
        // 2. 結算待定片段並等寫檔完成
        if (channel != null) {
            val done = CompletableDeferred<Unit>()
            channel.trySend(ClipCommand.Flush(done))
            withTimeoutOrNull(FLUSH_TIMEOUT_MS) { done.await() }
            channel.close()
            withTimeoutOrNull(5_000) { job?.join() }
        }
        clipChannel = null
        clipJob = null
        // 3. 停編碼器
        val enc = encoder
        encoder = null
        if (enc != null) withContext(Dispatchers.IO) { runCatching { enc.stop() } }
        // 4. 相機
        val backToPreview = previewEnabled && !isError
        pipelineLock.withJavaLock { resetPipelineLocked() }
        if (backToPreview) {
            previewWanted = true
            camera.start(CameraMode.PREVIEW, settings, null)
        } else {
            previewWanted = false
            camera.stop()
            _preview.value = null
        }
        runCatching { settingsRepository.setDetectionRunning(false) }
        sessionActive.set(false)
        publishCounters()
        _status.update {
            it.copy(
                mode = when {
                    isError -> EngineMode.ERROR
                    backToPreview -> EngineMode.PREVIEW
                    else -> EngineMode.IDLE
                },
                lastStopReason = reason,
                errorMessage = if (isError) reason else it.errorMessage,
            )
        }
    }

    // ================= 設定 =================

    private fun applySettings(s: AppSettings) {
        val prev = settings
        settings = s
        pipelineLock.withJavaLock {
            detector.updateConfig(
                DetectorConfig(analysisWidth = s.analysisWidth, minLineFraction = s.minLineFraction),
            )
            updateTrackerConfigLocked(s)
        }
        val exposureChanged = prev.manualExposure != s.manualExposure ||
            prev.exposureTimeNs != s.exposureTimeNs || prev.iso != s.iso
        if (exposureChanged && (previewWanted || sessionActive.get())) camera.applySettings(s)
    }

    private fun updateTrackerConfigLocked(s: AppSettings) {
        val minLine = detector.minLineLengthPx
        tracker.updateConfig(TrackerConfig(minLine, s.maxEventMs.toLong(), s.minFrames))
        lastTrackerMinLine = minLine
    }

    // ================= 相機狀態 =================

    private fun handleCameraState(state: CameraState) {
        when (state) {
            is CameraState.Running -> when {
                state.mode == CameraMode.DETECTING && sessionActive.get() ->
                    _status.update { it.copy(mode = EngineMode.DETECTING) }
                state.mode == CameraMode.PREVIEW && previewWanted && !sessionActive.get() ->
                    _status.update { it.copy(mode = EngineMode.PREVIEW, errorMessage = null) }
            }
            is CameraState.Reconnecting ->
                if (sessionActive.get() || previewWanted) {
                    _status.update { it.copy(mode = EngineMode.RECONNECTING) }
                }
            is CameraState.Error ->
                if (sessionActive.get()) {
                    requestStop(state.message, isError = true)
                } else {
                    previewWanted = false
                    _status.update { it.copy(mode = EngineMode.ERROR, errorMessage = state.message) }
                }
            CameraState.Closed, CameraState.Opening -> Unit
        }
    }

    // ================= 影格路徑（相機執行緒） =================

    private fun handleFrame(frame: AnalysisFrame) {
        pipelineLock.withJavaLock {
            val ts = frame.timestampNs
            estimator.addTimestamp(ts)
            val interval = estimator.frameIntervalMs
            lastIntervalMs = interval
            lastFrameTs = ts
            wallOffsetMs = wallClockOffsetMs(
                ts,
                System.currentTimeMillis(),
                SystemClock.elapsedRealtimeNanos(),
                camera.capabilities?.timestampRealtime == true,
            )
            val r = detector.process(ts, frame.y, frame.rowStride, frame.width, frame.height, interval)
            lastAnalysisWidth = r.gray.cols()
            framesAnalyzed.incrementAndGet()
            windowFrames++

            if (detecting) processDetection(r, ts, interval)
            publishPreviewIfDue(r)
            publishStatusIfDue()
        }
    }

    private fun processDetection(r: FrameResult, ts: Long, interval: Double) {
        if (detector.minLineLengthPx != lastTrackerMinLine) updateTrackerConfigLocked(settings)
        val outs = tracker.process(
            ts,
            if (r.globalChange) emptyList() else r.segments,
            interval,
        )
        // 全域變化或暖機時的差分不可疊進事件累積圖，改傳全 0
        val diff = if (r.globalChange || r.warmingUp) zeroFor(r.diff) else r.diff
        val raw = if (r.globalChange || r.warmingUp) null else r.raw
        val images = accumulator.onFrame(diff, raw, outs, interval)
        handleOutputs(outs, images, ts)
    }

    private fun zeroFor(like: Mat): Mat {
        if (zeroMat.rows() != like.rows() || zeroMat.cols() != like.cols()) {
            zeroMat.create(like.rows(), like.cols(), CvType.CV_8UC1)
            zeroMat.setTo(Scalar(0.0))
        }
        return zeroMat
    }

    /** 呼叫時須持有 [pipelineLock]。 */
    private fun handleOutputs(outs: List<TrackerOutput>, images: List<EventImages>, tsNs: Long) {
        if (outs.isEmpty()) return
        val channel = clipChannel ?: return
        for (o in outs) {
            when (o) {
                is TrackerOutput.Started ->
                    channel.trySend(ClipCommand.EventStarted(o.id, o.timestampNs / 1000L))
                is TrackerOutput.Rejected ->
                    channel.trySend(ClipCommand.Decision(o.id, false, tsNs / 1000L, null))
                is TrackerOutput.Candidate ->
                    onCandidate(o, images.firstOrNull { it.eventId == o.event.id }, channel)
                is TrackerOutput.Updated -> Unit
            }
        }
    }

    private fun onCandidate(o: TrackerOutput.Candidate, images: EventImages?, channel: Channel<ClipCommand>) {
        val e = o.event
        val s = settings
        val mlScore = images?.let { classifier.classify(it.roiGray) }
        val decision = decideCandidate(mlScore, s.aiThreshold, s.keepRejectedClips)
        val factor = analysisToVideoScale(encoderWidth, lastAnalysisWidth)
        val info = EventInfo(
            id = e.id,
            startNs = e.startNs,
            endNs = e.endNs,
            segments = scaleSegments(e.segments.map { it.segment }, factor),
            peakBrightness = e.peakBrightness.toFloat(),
            mlScore = mlScore,
            mlSkipped = decision.mlSkipped,
            accepted = decision.aiAccepted,
        )
        channel.trySend(ClipCommand.Decision(e.id, decision.save, e.endNs / 1000L, info))
        candidates.incrementAndGet()
        if (s.collectTrainingData && images != null) {
            val epoch = wallMillisFromPtsUs(wallOffsetMs, e.endNs / 1000L)
            scope.launch(Dispatchers.IO) {
                trainingStore.save(images, e, epoch, mlScore, decision.aiAccepted)
                    .onFailure { Log.w(TAG, "儲存訓練樣本失敗", it) }
            }
        }
    }

    private fun publishPreviewIfDue(r: FrameResult) {
        if (!previewEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPreviewMs < PREVIEW_INTERVAL_MS) return
        lastPreviewMs = now
        val w = r.gray.cols()
        val h = r.gray.rows()
        if (w <= 0 || h <= 0) return
        Imgproc.cvtColor(r.gray, rgbaMat, Imgproc.COLOR_GRAY2RGBA)
        previewIndex = (previewIndex + 1) % 2
        var bmp = previewBitmaps[previewIndex]
        if (bmp == null || bmp.width != w || bmp.height != h) {
            // 舊點陣圖可能仍被 UI 使用，不 recycle，交給 GC
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            previewBitmaps[previewIndex] = bmp
        }
        Utils.matToBitmap(rgbaMat, bmp)
        _preview.value = PreviewFrame(bmp, r.segments, w, h)
    }

    private fun publishStatusIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (windowStartMs == 0L) {
            windowStartMs = now
            return
        }
        val dt = now - windowStartMs
        if (dt < STATUS_INTERVAL_MS) return
        lastFps = windowFrames * 1000f / dt
        windowStartMs = now
        windowFrames = 0
        publishCounters()
    }

    private fun publishModelStatus() {
        _status.update {
            it.copy(
                modelAvailable = classifier.isAvailable,
                modelSource = classifier.modelSource,
                modelError = classifier.loadError,
            )
        }
    }

    private fun publishCounters() {
        val dropped = (camera.droppedFrames - droppedBaseline).coerceAtLeast(0L)
        _status.update {
            it.copy(
                processingFps = lastFps,
                framesAnalyzed = framesAnalyzed.get(),
                framesDropped = dropped,
                candidates = candidates.get(),
                clipsSaved = clipsSaved.get(),
                frameIntervalMs = lastIntervalMs,
                modelAvailable = classifier.isAvailable,
            )
        }
    }

    private fun resetPipeline() = pipelineLock.withJavaLock { resetPipelineLocked() }

    private fun resetPipelineLocked() {
        detector.reset()
        estimator = FrameRateEstimator()
        tracker = EventTracker(TrackerConfig(detector.minLineLengthPx, settings.maxEventMs.toLong(), settings.minFrames))
        lastTrackerMinLine = detector.minLineLengthPx
        accumulator.releaseAll()
        lastFrameTs = 0L
        windowStartMs = 0L
        windowFrames = 0
        lastFps = 0f
    }

    // ================= 片段執行緒 =================

    private sealed interface ClipCommand {
        class Sample(val sample: EncodedSample) : ClipCommand
        class EventStarted(val id: Long, val startUs: Long) : ClipCommand
        class Decision(val id: Long, val save: Boolean, val endUs: Long, val info: EventInfo?) : ClipCommand
        class Flush(val done: CompletableDeferred<Unit>) : ClipCommand
    }

    /** 唯一碰 ring／assembler 的協程；通道保證順序。 */
    private fun launchClipConsumer(channel: Channel<ClipCommand>, s: AppSettings): Job =
        scope.launch(clipDispatcher) {
            val ring = EncodedRingBuffer(s.ringRetentionSeconds * 1_000_000L)
            val assembler = ClipAssembler<EventInfo>(
                ring,
                s.preSeconds * 1_000_000L,
                s.postSeconds * 1_000_000L,
            )
            val writes = ArrayList<Job>()
            fun dispatch(clips: List<ClipToWrite<EventInfo>>) {
                if (clips.isEmpty()) return
                writes.removeAll { it.isCompleted }
                for (c in clips) writes.add(launchWrite(c))
            }
            for (cmd in channel) {
                when (cmd) {
                    is ClipCommand.Sample -> dispatch(assembler.onSample(cmd.sample))
                    is ClipCommand.EventStarted -> assembler.onEventStarted(cmd.id, cmd.startUs)
                    is ClipCommand.Decision ->
                        dispatch(assembler.onDecision(cmd.id, cmd.save, cmd.endUs, cmd.info))
                    is ClipCommand.Flush -> {
                        assembler.flush()?.let { writes.add(launchWrite(it)) }
                        writes.joinAll()
                        cmd.done.complete(Unit)
                    }
                }
            }
        }

    private fun launchWrite(clip: ClipToWrite<EventInfo>): Job = scope.launch(Dispatchers.IO) {
        val format = awaitOutputFormat()
        if (format == null) {
            Log.e(TAG, "編碼器輸出格式逾時，捨棄片段")
            _status.update { it.copy(errorMessage = "儲存片段失敗：編碼器尚未提供輸出格式") }
            return@launch
        }
        val startEpoch = wallMillisFromPtsUs(wallOffsetMs, clip.firstPtsUs)
        val result = ClipWriter(app).write(clip.samples, format, orientationDegrees, startEpoch) { name, durationMs ->
            val info = camera.latestCaptureInfo
            val s = settings
            val manual = s.manualExposure && _status.value.manualSupported
            buildClipMetadata(
                fileName = name,
                durationMs = durationMs,
                startEpochMillis = startEpoch,
                firstPtsUs = clip.firstPtsUs,
                events = clip.events,
                camera = CameraMeta(
                    exposureNs = info.exposureNs ?: s.exposureTimeNs,
                    iso = info.iso ?: s.iso,
                    manual = manual,
                    width = encoderWidth,
                    height = encoderHeight,
                    fps = 30,
                    orientationDegrees = orientationDegrees,
                ),
                appVersion = appVersion,
            )
        }
        result.onSuccess {
            clipsSaved.incrementAndGet()
            publishCounters()
        }.onFailure { e ->
            Log.e(TAG, "寫入片段失敗", e)
            _status.update { it.copy(errorMessage = "儲存片段失敗：${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private suspend fun awaitOutputFormat(): MediaFormat? {
        val deadline = SystemClock.elapsedRealtime() + FORMAT_WAIT_MS
        while (true) {
            encoder?.outputFormat?.let { return it }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            delay(50)
        }
    }

    /** 釋放所有原生資源；引擎之後不可再使用（程序結束前通常不需要呼叫）。 */
    fun release() {
        camera.release()
        pipelineLock.withJavaLock {
            detector.release()
            accumulator.releaseAll()
            zeroMat.release()
            rgbaMat.release()
            classifier.close()
        }
    }

    companion object {
        private const val TAG = "MeteorEngine"
        const val REASON_USER = "使用者停止"
        private const val PREVIEW_INTERVAL_MS = 100L
        private const val STATUS_INTERVAL_MS = 500L
        private const val FORMAT_WAIT_MS = 2_000L
        private const val FLUSH_TIMEOUT_MS = 30_000L
    }
}
