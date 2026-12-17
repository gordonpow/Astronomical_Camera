package com.gordonpow.meteorcam.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import com.gordonpow.meteorcam.camera.AnalysisFrame
import com.gordonpow.meteorcam.camera.CameraController
import com.gordonpow.meteorcam.camera.CameraMath
import com.gordonpow.meteorcam.camera.EncoderRequest
import com.gordonpow.meteorcam.camera.PreviewTextureInfo
import com.gordonpow.meteorcam.camera.SessionInfo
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
import com.gordonpow.meteorcam.detect.CandidateEvent
import com.gordonpow.meteorcam.detect.TrackerConfig
import com.gordonpow.meteorcam.detect.YoloRecheck
import com.gordonpow.meteorcam.detect.TrackerOutput
import com.gordonpow.meteorcam.encode.CameraMeta
import com.gordonpow.meteorcam.encode.ClipPlanner
import com.gordonpow.meteorcam.encode.ClipRange
import com.gordonpow.meteorcam.encode.Segment
import com.gordonpow.meteorcam.encode.SegmentClipper
import com.gordonpow.meteorcam.encode.EncodedSample
import com.gordonpow.meteorcam.encode.SegmentRecorder
import com.gordonpow.meteorcam.encode.VideoEncoder
import com.gordonpow.meteorcam.settings.AppSettings
import com.gordonpow.meteorcam.settings.SettingsRepository
import com.gordonpow.meteorcam.training.TrainingSampleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as withJavaLock
import kotlin.math.roundToInt

/**
 * 程序層級的偵測引擎：串起相機、偵測管線、編碼器、分段錄影與片段剪輯。
 *
 * 執行緒模型：
 * - 相機執行緒：[CameraController.Listener.onFrame] 同步跑偵測、追蹤與累積（持有 [pipelineLock]）；
 *   候選的 AI 複查（MobileNet 背景過濾 + YOLO）不在此執行緒，改送進複查佇列。
 * - 複查 worker：專屬單一執行緒（背景優先權），依序處理候選並送出 [ClipCommand.Decision]；
 *   佇列滿時多出的候選標為未判斷（QUEUE_FULL）。
 * - 編碼執行緒：只把樣本 trySend 進 [ClipCommand] 通道，永不阻塞。
 * - 片段執行緒（`Dispatchers.Default.limitedParallelism(1)`）：唯一碰 [SegmentRecorder] 與 [ClipPlanner] 的協程。
 * - 剪片 worker（IO）：單一協程，依序用 [SegmentClipper] 從分段檔剪出片段並寫檔；訓練樣本儲存也在 IO。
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
    private val recheckExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "recheck-worker").also { it.isDaemon = true }
    }
    private val recheckDispatcher = recheckExecutor.asCoroutineDispatcher()

    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val _preview = MutableStateFlow<PreviewFrame?>(null)
    val preview: StateFlow<PreviewFrame?> = _preview.asStateFlow()

    private val _overlay = MutableStateFlow<OverlayFrame?>(null)

    /** 彩色預覽時的線段疊圖（灰階預覽模式為 null，改用 [preview]）。 */
    val overlay: StateFlow<OverlayFrame?> = _overlay.asStateFlow()

    private val _nightOpt = MutableStateFlow<NightOptUi?>(null)

    /** 夜空一鍵最佳化的進度與結果；從未執行為 null。 */
    val nightOpt: StateFlow<NightOptUi?> = _nightOpt.asStateFlow()

    /** UI 在暗螢幕模式或不可見時設為 false，引擎就不再產生預覽點陣圖與疊圖。 */
    @Volatile
    var previewEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                _preview.value = null
                _overlay.value = null
            }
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
    private val yolo = YoloRecheck(app)
    private val recheckRunner = RecheckRunner(classifier, yolo)
    private val floodGuard = FloodGuard()
    private val zeroMat = Mat()
    private val rgbaMat = Mat()
    private val previewBitmaps = arrayOfNulls<Bitmap>(2)
    private var previewIndex = 0
    private var lastPreviewMs = 0L
    private var lastTrackerMinLine = -1f
    private var lastFrameTs = 0L
    private var lastAnalysisWidth = 0

    // ---- 自動曝光、夜空最佳化、參數變更保護（pipelineLock 保護） ----
    /** 軟體自動曝光的覆寫值（曝光ns, ISO）；只對 AUTO 的項目生效，不寫回 DataStore。 */
    @Volatile private var aeOverride: Pair<Long, Int>? = null
    @Volatile private var aeLocked = false
    private var aeWaitTarget: Pair<Long, Int>? = null
    private var aeWaitSinceMs = 0L
    private var aeSettleFrames = 0
    private var lastAeCheckMs = 0L
    private var nextSlowAeMs = 0L
    private var lumaBuf = ByteArray(0)
    private var night: NightRun? = null

    /** 偵測期間固定使用的 FPS（偵測中不套用 FPS 變更）。 */
    @Volatile private var lockedFps = 60

    /** 有參數變更請求（使用者或慢速自動曝光）尚未被影格路徑處理。 */
    @Volatile private var paramChangeRequested = false
    @Volatile private var requestedExposureNs: Long? = null
    @Volatile private var requestedIso: Int? = null
    private var suppressing = false
    private var suppressStartNs = 0L
    private var suppressMatched = false
    private var suppressFramesAfter = 0
    @Volatile private var hdrNote: String? = null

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

    /** 最近一次相機狀態（CameraController.state 是 private，只能由回呼記錄）。 */
    @Volatile private var lastCameraState: CameraState = CameraState.Closed
    @Volatile private var wallOffsetMs = System.currentTimeMillis()

    // ---- 偵測工作階段資源 ----
    @Volatile private var encoder: VideoEncoder? = null
    @Volatile private var encoderWidth = 1920
    @Volatile private var encoderHeight = 1080
    @Volatile private var clipChannel: Channel<ClipCommand>? = null
    private var clipJob: Job? = null
    @Volatile private var orientationDegrees = 0

    // ---- YOLO 複查（佇列與 worker 隨偵測工作階段建立與結束） ----
    @Volatile private var recheckChannel: Channel<RecheckJob>? = null
    private var recheckWorker: Job? = null
    /** 目前偵測工作階段編號；worker 送出決策時，編號不符（已停止或換工作階段）就丟棄。 */
    private val sessionNo = AtomicInteger(0)
    /** 已送出複查但尚未有決定的事件（id → 工作），停止時逾時的要補送 TIMEOUT 決策。 */
    private val pendingJobs = ConcurrentHashMap<Long, RecheckJob>()
    /** 洪水提示顯示到這個 elapsedRealtime（毫秒）。 */
    @Volatile private var floodUntilMs = 0L

    /** 編碼器代數：每建立一個編碼器 +1；備援編碼器的輸出格式不同，分段不可跨代數接合。 */
    private val encoderGen = AtomicInteger(0)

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

    /** 彩色預覽用的 SurfaceTexture 資訊；工作階段含預覽串流時有值。 */
    val previewTexture: StateFlow<PreviewTextureInfo?> get() = camera.previewTexture

    /** UI 的 TextureView 接上（true）或離開（false）預覽 SurfaceTexture 時呼叫。 */
    fun setPreviewAttached(attached: Boolean) = camera.setPreviewAttached(attached)

    fun startPreview() {
        scope.launch(controlDispatcher) {
            control.withLock {
                if (sessionActive.get()) return@withLock
                // 旋轉重建等情況下相機已開或正在開，不重複 openDevice()。
                if (shouldSkipStartPreview(previewWanted, sessionActive.get(), lastCameraState)) return@withLock
                val s = settingsRepository.settings.first()
                settings = s
                resetPipeline()
                droppedBaseline = camera.droppedFrames
                previewWanted = true
                aeOverride = null
                aeLocked = false
                camera.start(CameraMode.PREVIEW, s, null)
            }
        }
    }

    fun stopPreview() {
        scope.launch(controlDispatcher) {
            control.withLock {
                if (sessionActive.get()) return@withLock
                previewWanted = false
                cancelNightOptimize()
                camera.stop()
                _preview.value = null
                _overlay.value = null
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
        scope.launch(Dispatchers.IO) {
            classifier.reload()
            publishModelStatus()
        }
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
        cancelNightOptimize()
        val caps = runCatching { camera.capabilities }.getOrNull()
        orientationDegrees = caps?.orientationHint(displayRotationDegrees) ?: 0
        val manualSensor = caps?.manualSensorSupported == true

        // 上一次的片段工作還在跑（例如停止時正在剪片）就等它結束，避免兩個工作階段互踩分段資料夾
        clipJob?.join()
        clipJob = null

        // AC-7：預留 SEGMENT_RESERVE_COUNT 段的空間，空間不足就不開始
        val hdrWanted = s.hdr && caps?.hdr?.available == true
        val reserve = segmentReserveBytes(s.bitrate, hdrWanted, s.segmentMinutes)
        @Suppress("DEPRECATION")
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        val needed = s.storageStopMb * 1024L * 1024L + reserve
        if (free < needed) {
            failStart(insufficientStorageMessage(needed))
            return
        }
        // 清掉上次異常結束留下的分段資料夾，再建立這次的 session 資料夾
        val segmentsRoot = File(app.filesDir, "segments")
        val sessionName = System.currentTimeMillis().toString()
        withContext(Dispatchers.IO) { SegmentRecorder.cleanStale(segmentsRoot, sessionName) }

        val channel = Channel<ClipCommand>(Channel.UNLIMITED)
        var enc: VideoEncoder? = null
        var note: String? = null
        if (hdrWanted) {
            enc = createEncoder(1920, 1080, s, channel, hdr = true)
            if (enc == null) note = HDR_FALLBACK_MESSAGE
        } else if (s.hdr) {
            note = HDR_FALLBACK_MESSAGE
        }
        if (enc == null) {
            enc = createEncoder(1920, 1080, s, channel, hdr = false)
                ?: createEncoder(1280, 720, s, channel, hdr = false)
        }
        if (enc == null) {
            failStart("無法建立影片編碼器")
            return
        }
        hdrNote = note
        encoder = enc
        clipChannel = channel
        clipJob = launchClipConsumer(channel, s, File(segmentsRoot, sessionName))

        framesAnalyzed.set(0)
        candidates.set(0)
        clipsSaved.set(0)
        droppedBaseline = camera.droppedFrames
        lockedFps = s.fps
        // 偵測開始：有手動感光元件時由 APP 控制曝光（兩項都 AUTO 用目前實際值當起點，改成 AE OFF）；
        // 沒有時鎖定自動曝光，避免畫面閃爍
        val override: Pair<Long, Int>?
        val lock: Boolean
        if (manualSensor) {
            lock = false
            override = if (s.shutterAuto || s.isoAuto) {
                val cur = camera.latestCaptureInfo
                val prev = aeOverride
                (prev?.first ?: cur.exposureNs ?: s.exposureTimeNs) to (prev?.second ?: cur.iso ?: s.iso)
            } else {
                null
            }
        } else {
            lock = true
            override = null
        }
        aeOverride = override
        aeLocked = lock
        sessionNo.incrementAndGet()
        pendingJobs.clear()
        floodGuard.reset()
        floodUntilMs = 0L
        startRecheckWorker()
        pipelineLock.withJavaLock {
            resetPipelineLocked()
            detecting = true
            nextSlowAeMs = SystemClock.elapsedRealtime() + SLOW_AE_INTERVAL_MS
        }
        previewWanted = false
        settingsRepository.setDetectionRunning(true)
        publishCounters()
        val fallback: (EncoderRequest) -> android.view.Surface? = { req ->
            // 在相機執行緒呼叫：依要求（SDR、1280x720）重建編碼器
            val old = encoder
            val fresh = createEncoder(
                req.width ?: encoderWidth,
                req.height ?: encoderHeight,
                settings,
                channel,
                req.hdr,
            )
            if (fresh != null) {
                encoder = fresh
                if (old != null) scope.launch(Dispatchers.IO) { runCatching { old.stop() } }
                fresh.inputSurface
            } else {
                null
            }
        }
        camera.start(CameraMode.DETECTING, s, enc.inputSurface, fallback, enc.hdr, override, lock)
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
        hdr: Boolean,
    ): VideoEncoder? = try {
        val hdrName = if (hdr) runCatching { camera.capabilities?.hdr?.hdrEncoderName }.getOrNull() else null
        val gen = encoderGen.incrementAndGet()
        val e = VideoEncoder(
            width, height, s.bitrate, s.fps, hdr, hdrName,
            object : VideoEncoder.Listener {
                override fun onSample(sample: EncodedSample) {
                    channel.trySend(ClipCommand.Sample(sample, gen))
                }

                override fun onFormatChanged(format: MediaFormat) = Unit

                override fun onError(message: String) {
                    Log.e(TAG, message)
                    requestStop(message, isError = true)
                }
            },
        )
        e.start()
        encoderWidth = width
        encoderHeight = height
        e
    } catch (e: Exception) {
        Log.e(TAG, "建立編碼器失敗 ${width}x$height hdr=$hdr", e)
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
            val images = if (!zeroMat.empty()) accumulator.onFrame(zeroMat, null, outs, lastIntervalMs, null, ts) else emptyList()
            handleOutputs(outs, images, ts)
            accumulator.releaseAll()
            detecting = false
        }
        // 1.5 等複查 worker 清空佇列（最多 10 秒）；逾時就取消，對仍未決的事件補送 TIMEOUT（未判斷）決策
        drainRecheck()
        // 2. 結算待定範圍、完成目前分段，並等所有片段剪完（不設上限：停止時剪片可能要很久）
        if (channel != null) {
            channel.trySend(ClipCommand.Flush)
            channel.close()
            job?.join()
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
        aeOverride = null
        aeLocked = false
        if (backToPreview) {
            previewWanted = true
            camera.start(CameraMode.PREVIEW, settings, null)
        } else {
            previewWanted = false
            camera.stop()
            _preview.value = null
            _overlay.value = null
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
        pipelineLock.withJavaLock {
            val prev = settings
            settings = s
            detector.updateConfig(
                DetectorConfig(analysisWidth = s.analysisWidth, minLineFraction = s.minLineFraction),
            )
            updateTrackerConfigLocked(s)

            val cameraChanged = prev.shutterAuto != s.shutterAuto || prev.exposureTimeNs != s.exposureTimeNs ||
                prev.isoAuto != s.isoAuto || prev.iso != s.iso || prev.evCompensation != s.evCompensation ||
                prev.wbAuto != s.wbAuto || prev.wbKelvin != s.wbKelvin || prev.wbPreset != s.wbPreset ||
                prev.focusAuto != s.focusAuto || prev.focusDiopters != s.focusDiopters
            val active = previewWanted || sessionActive.get()
            val isDetecting = sessionActive.get()
            if (prev.shutterAuto != s.shutterAuto || prev.isoAuto != s.isoAuto) {
                // AUTO 狀態改變：清除覆寫值；偵測中以目前實際值維持另一項，避免亮度跳變
                aeOverride = if (isDetecting && (s.shutterAuto || s.isoAuto)) {
                    val cur = camera.latestCaptureInfo
                    (cur.exposureNs ?: s.exposureTimeNs) to (cur.iso ?: s.iso)
                } else {
                    null
                }
                resetAeWaitLocked()
            }
            if (cameraChanged && active) {
                // 使用者在夜空最佳化期間改參數：視同取消
                if (night != null) cancelNightOptimize()
                pushCameraLocked()
                if (isDetecting) markParamChange(effectiveManualValues(s))
            }
            if (s.fps != prev.fps && previewWanted && !isDetecting) {
                // FPS 變更：預覽中重新啟動（偵測中不套用，下次啟動才生效）
                scope.launch(controlDispatcher) {
                    control.withLock {
                        if (!sessionActive.get() && previewWanted) {
                            resetPipeline()
                            camera.start(CameraMode.PREVIEW, settings, null)
                        }
                    }
                }
            }
        }
    }

    /** 送給相機的設定：夜空最佳化期間用暫時值；偵測中 FPS 固定為啟動時的值。 */
    private fun cameraSettingsLocked(): AppSettings {
        var base = night?.cameraSettings ?: settings
        if (sessionActive.get()) base = base.copy(fps = lockedFps)
        return base
    }

    private fun pushCameraLocked() {
        camera.applySettings(cameraSettingsLocked(), aeOverride, aeLocked)
    }

    /** 目前請求中的手動曝光與 ISO（沒有手動值時為 null）。 */
    private fun effectiveManualValues(s: AppSettings): Pair<Long, Int>? {
        val caps = runCatching { camera.capabilities }.getOrNull() ?: return null
        if (!caps.manualSensorSupported) return null
        val ov = aeOverride
        if (s.shutterAuto && s.isoAuto && ov == null) return null
        val exp = if (s.shutterAuto && ov != null) ov.first else s.exposureTimeNs
        val iso = if (s.isoAuto && ov != null) ov.second else s.iso
        return exp to iso
    }

    /** 偵測中送出參數變更：影格路徑據此進入抑制，等相機實際套用後再多等幾張。 */
    private fun markParamChange(values: Pair<Long, Int>?) {
        requestedExposureNs = values?.first
        requestedIso = values?.second
        paramChangeRequested = true
    }

    private fun resetAeWaitLocked() {
        aeWaitTarget = null
        aeSettleFrames = 0
    }

    private fun updateTrackerConfigLocked(s: AppSettings) {
        val minLine = detector.minLineLengthPx
        tracker.updateConfig(TrackerConfig(minLine, s.maxEventMs.toLong(), s.minFrames))
        lastTrackerMinLine = minLine
    }

    // ================= 相機狀態 =================

    private fun publishSessionStatus(active: Boolean) {
        val info: SessionInfo = camera.sessionInfo.value
        _status.update {
            it.copy(
                colorPreview = active && info.colorPreview,
                hdrActive = active && info.hdrActive,
                hdrMessage = if (active && sessionActive.get()) {
                    if (info.hdrFallback) HDR_FALLBACK_MESSAGE else hdrNote
                } else {
                    null
                },
            )
        }
    }

    private fun handleCameraState(state: CameraState) {
        lastCameraState = state
        publishSessionStatus(state is CameraState.Running)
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

            if (detecting) {
                val suppressed = updateSuppressionLocked(frame, ts)
                processDetection(r, ts, interval, suppressed)
                if (!suppressed) slowAeTickLocked(r)
            } else {
                previewAeTickLocked(r)
            }
            publishPreviewIfDue(r)
            publishStatusIfDue()
        }
    }

    /**
     * 參數變更保護（AC-8）：相機實際曝光、ISO、對焦或白平衡變化，或我們剛送出參數變更時，
     * 進入抑制；等新請求值生效後再多過 3 張影格才結束（最長 3 秒）。抑制期間的影格視為全域變化。
     * 結束時重置偵測器與幀率估計。回傳此影格是否被抑制。
     */
    private fun updateSuppressionLocked(frame: AnalysisFrame, ts: Long): Boolean {
        val requested = paramChangeRequested
        if (!suppressing) {
            if (!frame.captureChanged && !requested) return false
            suppressing = true
            suppressStartNs = ts
            suppressFramesAfter = 0
            suppressMatched = !requested || (requestedExposureNs == null && requestedIso == null)
            paramChangeRequested = false
        } else {
            if (requested) {
                paramChangeRequested = false
                suppressMatched = requestedExposureNs == null && requestedIso == null
                suppressFramesAfter = 0
            } else if (frame.captureChanged) {
                suppressFramesAfter = 0
            }
        }
        if (!suppressMatched) {
            val info = camera.latestCaptureInfo
            val e = requestedExposureNs
            val i = requestedIso
            val expOk = e == null || (info.exposureNs != null && closeTo(info.exposureNs, e))
            val isoOk = i == null || info.iso == i
            if (expOk && isoOk) suppressMatched = true
        } else {
            suppressFramesAfter++
        }
        val timedOut = ts - suppressStartNs > SUPPRESS_MAX_NS
        if ((suppressMatched && suppressFramesAfter >= SUPPRESS_FRAMES_AFTER) || timedOut) {
            suppressing = false
            detector.reset()
            estimator = FrameRateEstimator().also { it.addTimestamp(ts) }
        }
        return true
    }

    private fun closeTo(actual: Long, wanted: Long): Boolean =
        kotlin.math.abs(actual - wanted) <= wanted * 0.02

    private fun processDetection(r: FrameResult, ts: Long, interval: Double, suppressed: Boolean) {
        if (detector.minLineLengthPx != lastTrackerMinLine) updateTrackerConfigLocked(settings)
        val gc = r.globalChange || suppressed
        val outs = tracker.process(
            ts,
            if (gc) emptyList() else r.segments,
            interval,
        )
        // 全域變化或暖機時的差分不可疊進事件累積圖，改傳全 0
        val diff = if (gc || r.warmingUp) zeroFor(r.diff) else r.diff
        val raw = if (gc || r.warmingUp) null else r.raw
        val recheck = if (gc || r.warmingUp) null else r.recheckGray
        val images = accumulator.onFrame(diff, raw, outs, interval, recheck, ts)
        handleOutputs(outs, images, ts)
    }

    // ---- 軟體自動曝光 ----

    private fun grayMedian(gray: Mat): Double {
        val n = gray.total().toInt()
        if (n <= 0) return 0.0
        if (lumaBuf.size < n) lumaBuf = ByteArray(n)
        gray.get(0, 0, lumaBuf)
        return CameraMath.medianLuma(lumaBuf, n)
    }

    private fun shutterRangeOf(): LongRange? {
        val r = runCatching { camera.capabilities?.exposureRangeNs }.getOrNull() ?: return null
        val lo = maxOf(r.first, AppSettings.MIN_EXPOSURE_NS)
        val hi = minOf(r.last, AppSettings.MAX_EXPOSURE_NS)
        return if (lo <= hi) lo..hi else r
    }

    private fun isoRangeOf(): IntRange? {
        val r = runCatching { camera.capabilities?.isoRange }.getOrNull() ?: return null
        val lo = maxOf(r.first, AppSettings.MIN_ISO)
        val hi = minOf(r.last, AppSettings.MAX_ISO)
        return if (lo <= hi) lo..hi else r
    }

    /** 預覽中：夜空最佳化進行時由它接手；否則只有一項 AUTO 時用軟體自動曝光。 */
    private fun previewAeTickLocked(r: FrameResult) {
        if (!previewWanted) return
        if (night != null) {
            nightTickLocked(r)
            return
        }
        val s = settings
        val caps = runCatching { camera.capabilities }.getOrNull() ?: return
        if (!caps.manualSensorSupported || s.shutterAuto == s.isoAuto) return
        val shutterRange = shutterRangeOf() ?: return
        val isoRange = isoRangeOf() ?: return
        val now = SystemClock.elapsedRealtime()
        val target = aeWaitTarget
        if (target != null) {
            // 等 capture result 確認生效，再多 3 張影格才算下一步（逾時直接放行）
            val info = camera.latestCaptureInfo
            val applied = info.exposureNs != null && closeTo(info.exposureNs, target.first) && info.iso == target.second
            if (applied || now - aeWaitSinceMs > AE_APPLY_TIMEOUT_MS) {
                aeSettleFrames++
                if (aeSettleFrames >= AE_SETTLE_FRAMES) resetAeWaitLocked()
            }
            return
        }
        if (now - lastAeCheckMs < AE_CHECK_INTERVAL_MS) return
        lastAeCheckMs = now
        val ov = aeOverride
        val curExp = if (s.shutterAuto) ov?.first ?: s.exposureTimeNs else s.exposureTimeNs
        val curIso = if (s.isoAuto) ov?.second ?: s.iso else s.iso
        val step = CameraMath.softwareAeStep(
            grayMedian(r.gray), s.evCompensation, s.shutterAuto, s.isoAuto, curExp, curIso,
            shutterRange, isoRange, (1e9 / s.fps).toLong(), 1.0,
        ) ?: return
        aeOverride = step
        aeWaitTarget = step
        aeWaitSinceMs = now
        aeSettleFrames = 0
        pushCameraLocked()
    }

    /** 偵測中：每 60 秒檢查一次，偏離目標超過 0.5 EV 才調整一級（1/3 EV）。 */
    private fun slowAeTickLocked(r: FrameResult) {
        val s = settings
        if (!s.shutterAuto && !s.isoAuto) return
        val caps = runCatching { camera.capabilities }.getOrNull() ?: return
        if (!caps.manualSensorSupported) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextSlowAeMs) return
        nextSlowAeMs = now + SLOW_AE_INTERVAL_MS
        val shutterRange = shutterRangeOf() ?: return
        val isoRange = isoRangeOf() ?: return
        val ov = aeOverride
        val info = camera.latestCaptureInfo
        val curExp = if (s.shutterAuto) ov?.first ?: info.exposureNs ?: s.exposureTimeNs else s.exposureTimeNs
        val curIso = if (s.isoAuto) ov?.second ?: info.iso ?: s.iso else s.iso
        val step = CameraMath.slowAeStep(
            grayMedian(r.gray), s.evCompensation, s.shutterAuto, s.isoAuto, curExp, curIso,
            shutterRange, isoRange, (1e9 / lockedFps).toLong(),
        ) ?: return
        aeOverride = step
        pushCameraLocked()
        markParamChange(effectiveManualValues(s))
    }

    // ---- 夜空一鍵最佳化 ----

    /** 夜空最佳化進行中的狀態；[cameraSettings] 是送給相機的暫時設定（不寫入 DataStore）。 */
    private class NightRun(
        var state: CameraMath.NightOptState,
        val saved: AppSettings,
        val startMs: Long,
        var cameraSettings: AppSettings,
    ) {
        var waitingApply = true
        var applySinceMs = startMs
        var settleFrames = 0
    }

    /** 開始夜空最佳化：只在預覽中且有手動感光元件時有效，否則不動作。 */
    fun startNightOptimize() {
        pipelineLock.withJavaLock {
            if (night != null || !previewWanted || sessionActive.get() || detecting) return
            val caps = runCatching { camera.capabilities }.getOrNull() ?: return
            val shutterRange = shutterRangeOf()
            val isoRange = isoRangeOf()
            if (!caps.manualSensorSupported || shutterRange == null || isoRange == null) return
            val s = settings
            val startExp = (1e9 / s.fps).toLong().coerceIn(shutterRange.first, shutterRange.last)
            val isoStops = CameraMath.isoStops(isoRange)
            val startIso = if (isoStops.isEmpty()) 800.coerceIn(isoRange.first, isoRange.last)
            else isoStops[CameraMath.nearestIndex(isoStops, 800)]
            val st = CameraMath.NightOptState(startExp, startIso, 0)
            val run = NightRun(st, s, SystemClock.elapsedRealtime(), nightSettings(s, st))
            night = run
            aeOverride = null
            resetAeWaitLocked()
            _nightOpt.value = NightOptUi(true, 0f, NIGHT_RUNNING_MESSAGE)
            pushCameraLocked()
        }
    }

    /** 取消夜空最佳化並還原開始前的設定。 */
    fun cancelNightOptimize() {
        pipelineLock.withJavaLock {
            val run = night ?: return
            night = null
            _nightOpt.value = null
            // 夜空最佳化期間 settings 沒有被改動，只需讓相機回到使用者設定
            if (previewWanted || sessionActive.get()) pushCameraLocked()
        }
    }

    private fun nightSettings(s: AppSettings, st: CameraMath.NightOptState) =
        s.copy(shutterAuto = false, isoAuto = false, exposureTimeNs = st.exposureNs, iso = st.iso)

    private fun nightTickLocked(r: FrameResult) {
        val run = night ?: return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - run.startMs
        if (elapsed >= NIGHT_TIMEOUT_MS) {
            finishNightLocked(run.state.exposureNs, run.state.iso)
            return
        }
        if (run.waitingApply) {
            val info = camera.latestCaptureInfo
            val applied = info.exposureNs != null && closeTo(info.exposureNs, run.state.exposureNs) &&
                info.iso == run.state.iso
            if (applied || now - run.applySinceMs > AE_APPLY_TIMEOUT_MS) {
                run.waitingApply = false
                run.settleFrames = 0
            }
        } else {
            run.settleFrames++
            if (run.settleFrames >= AE_SETTLE_FRAMES) {
                val shutterRange = shutterRangeOf()
                val isoRange = isoRangeOf()
                if (shutterRange == null || isoRange == null) {
                    finishNightLocked(run.state.exposureNs, run.state.iso)
                    return
                }
                val fpsNs = (1e9 / run.saved.fps).toLong()
                when (val step = CameraMath.nightOptimizeStep(
                    run.state, grayMedian(r.gray), fpsNs, isoRange, shutterRange,
                )) {
                    is CameraMath.NightOptResult.Done -> {
                        finishNightLocked(step.exposureNs, step.iso)
                        return
                    }
                    is CameraMath.NightOptResult.Continue -> {
                        run.state = step.state
                        run.cameraSettings = nightSettings(run.saved, step.state)
                        run.waitingApply = true
                        run.applySinceMs = now
                        pushCameraLocked()
                    }
                }
            }
        }
        val progress = maxOf(elapsed / NIGHT_TIMEOUT_MS.toFloat(), run.state.iteration / 8f).coerceIn(0f, 0.99f)
        _nightOpt.value = NightOptUi(true, progress, NIGHT_RUNNING_MESSAGE)
    }

    private fun finishNightLocked(exposureNs: Long, iso: Int) {
        val run = night ?: return
        night = null
        // 先更新本機設定，避免 DataStore 回寫前相機短暫還原成舊值
        settings = run.saved.copy(shutterAuto = false, isoAuto = false, exposureTimeNs = exposureNs, iso = iso)
        aeOverride = null
        pushCameraLocked()
        _nightOpt.value = NightOptUi(
            running = false,
            progress = 1f,
            message = "快門 ${CameraMath.shutterLabel(exposureNs)}、ISO $iso",
            result = exposureNs to iso,
        )
        scope.launch {
            settingsRepository.update {
                it.copy(shutterAuto = false, isoAuto = false, exposureTimeNs = exposureNs, iso = iso)
            }
        }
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

    /**
     * 候選事件：只做輕量工作（洪水與大框判斷、送進複查佇列），AI 複查在 worker 執行。
     * 洪水、佇列滿與沒有影像的候選直接在此決定。呼叫時須持有 [pipelineLock]。
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun onCandidate(o: TrackerOutput.Candidate, images: EventImages?, channel: Channel<ClipCommand>) {
        val e = o.event
        candidates.incrementAndGet()
        val job = RecheckJob(
            session = sessionNo.get(),
            event = e,
            images = images,
            factor = analysisToVideoScale(encoderWidth, lastAnalysisWidth),
            enqueuedMs = SystemClock.elapsedRealtime(),
        )
        val b = e.bbox
        val flood = floodGuard.onCandidate(e.startNs / 1_000_000L)
        if (flood || boxTooLarge(b.right - b.left, b.bottom - b.top, lastAnalysisWidth)) {
            floodUntilMs = job.enqueuedMs + FLOOD_NOTICE_MS
            emitDecision(job, floodRejected())
            return
        }
        val queue = recheckChannel
        if (queue == null || queue.isClosedForSend) return
        pendingJobs[e.id] = job
        if (queue.trySend(job).isFailure) {
            emitDecision(job, unjudged(RecheckReason.QUEUE_FULL))
        }
    }

    /** 複查 worker 處理一個候選（在 worker 執行緒）。 */
    private fun processRecheck(job: RecheckJob) {
        val result = try {
            when {
                SystemClock.elapsedRealtime() - job.enqueuedMs > RECHECK_TIMEOUT_MS -> unjudged(RecheckReason.TIMEOUT)
                job.images == null -> unjudged(RecheckReason.NO_STACK)
                else -> recheckRunner.run(job.images, job.event.bbox, settings.aiThreshold)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "複查失敗", t)
            unjudged(RecheckReason.MODEL_MISSING)
        }
        emitDecision(job, result)
        _status.update { it.copy(lastYoloMs = yolo.lastInferenceMs) }
    }

    /** 依複查結果送出片段決策並儲存訓練樣本；工作階段已不同時丟棄決策。 */
    private fun emitDecision(job: RecheckJob, result: RecheckResult) {
        val e = job.event
        val s = settings
        val decision = saveDecision(result, s.keepRejectedClips)
        pendingJobs.remove(e.id)
        if (job.session == sessionNo.get()) {
            val info = EventInfo(
                id = e.id,
                startNs = e.startNs,
                endNs = e.endNs,
                segments = scaleSegments(e.segments.map { it.segment }, job.factor),
                peakBrightness = e.peakBrightness.toFloat(),
                mlScore = result.score,
                mlSkipped = decision.mlSkipped,
                accepted = decision.aiAccepted,
                recheckClass = result.cls,
                pBackground = result.pBackground,
                rejectReason = result.reason?.jsonName,
            )
            clipChannel?.trySend(ClipCommand.Decision(e.id, decision.save, e.endNs / 1000L, info))
        }
        val images = job.images
        if (s.collectTrainingData && images != null) {
            val epoch = wallMillisFromPtsUs(wallOffsetMs, e.endNs / 1000L)
            scope.launch(Dispatchers.IO) {
                trainingStore.save(images, e, epoch, result.score, decision.aiAccepted)
                    .onFailure { Log.w(TAG, "儲存訓練樣本失敗", it) }
            }
        }
    }

    private fun startRecheckWorker() {
        val queue = Channel<RecheckJob>(RECHECK_QUEUE_CAPACITY)
        recheckChannel = queue
        recheckWorker = scope.launch(recheckDispatcher) {
            for (job in queue) processRecheck(job)
        }
    }

    /** 停止偵測：關閉佇列並等 worker 處理完（最多 10 秒），逾時取消並對未決事件補送 TIMEOUT 決策。 */
    private suspend fun drainRecheck() {
        val queue = recheckChannel
        val worker = recheckWorker
        recheckChannel = null
        recheckWorker = null
        queue?.close()
        if (worker != null) {
            val finished = withTimeoutOrNull(RECHECK_DRAIN_MS) { worker.join() } != null
            if (!finished) worker.cancelAndJoin()
        }
        for (job in pendingJobs.values.toList()) emitDecision(job, unjudged(RecheckReason.TIMEOUT))
        pendingJobs.clear()
    }

    private fun publishPreviewIfDue(r: FrameResult) {
        if (!previewEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPreviewMs < PREVIEW_INTERVAL_MS) return
        lastPreviewMs = now
        val w = r.gray.cols()
        val h = r.gray.rows()
        if (w <= 0 || h <= 0) return
        if (camera.sessionInfo.value.colorPreview) {
            // 彩色預覽由相機串流顯示，只更新線段疊圖
            if (_preview.value != null) _preview.value = null
            _overlay.value = OverlayFrame(r.segments, w, h)
            return
        }
        if (_overlay.value != null) _overlay.value = null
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
                yoloAvailable = yolo.isAvailable,
                yoloError = yolo.loadError,
            )
        }
    }

    private fun publishCounters() {
        val dropped = (camera.droppedFrames - droppedBaseline).coerceAtLeast(0L)
        val s = settings
        val info = camera.latestCaptureInfo
        val ov = aeOverride
        val effExposure = if (s.shutterAuto) 0L else s.exposureTimeNs
        val autoExp = if (s.shutterAuto) (info.exposureNs ?: ov?.first) else null
        val autoIso = if (s.isoAuto) (info.iso ?: ov?.second) else null
        val fps = if (sessionActive.get()) lockedFps else s.fps
        _status.update {
            it.copy(
                effectiveFps = CameraMath.effectiveFps(fps, effExposure, s.shutterAuto),
                cameraFps = if (lastIntervalMs > 0) (1000.0 / lastIntervalMs).toFloat() else 0f,
                autoExposureNs = autoExp,
                autoIso = autoIso,
                processingFps = lastFps,
                framesAnalyzed = framesAnalyzed.get(),
                framesDropped = dropped,
                candidates = candidates.get(),
                clipsSaved = clipsSaved.get(),
                frameIntervalMs = lastIntervalMs,
                modelAvailable = classifier.isAvailable,
                yoloAvailable = yolo.isAvailable,
                lastYoloMs = yolo.lastInferenceMs,
                floodActive = floodUntilMs > SystemClock.elapsedRealtime(),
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
        suppressing = false
        suppressMatched = false
        suppressFramesAfter = 0
        paramChangeRequested = false
        windowStartMs = 0L
        windowFrames = 0
        lastFps = 0f
    }

    // ================= 片段執行緒 =================

    private sealed interface ClipCommand {
        class Sample(val sample: EncodedSample, val gen: Int) : ClipCommand
        class EventStarted(val id: Long, val startUs: Long) : ClipCommand
        class Decision(val id: Long, val save: Boolean, val endUs: Long, val info: EventInfo?) : ClipCommand

        /** 停止偵測：完成目前分段、處理所有待剪範圍，最後刪除分段資料夾。 */
        data object Flush : ClipCommand

        /** worker 剪完一個片段，通知片段執行緒做保留清理。 */
        data object JobDone : ClipCommand
    }

    /**
     * 交給複查 worker 的工作。倍率（[factor] = 分析座標到影片座標）在送入佇列時就擷取，
     * 避免之後解析度改變造成換算錯誤。
     */
    private class RecheckJob(
        val session: Int,
        val event: CandidateEvent,
        val images: EventImages?,
        val factor: Float,
        val enqueuedMs: Long,
    )

    /** 交給剪片 worker 的工作：範圍與送出當時的已完成分段快照。 */
    private class ClipJob(val range: ClipRange<EventInfo>, val segments: List<Segment>)

    /**
     * 唯一碰 [SegmentRecorder] 與 [ClipPlanner] 的協程；通道保證順序。
     * 規劃出的範圍等到被已完成分段涵蓋後，才交給單一 worker 依序剪出（剪片不會阻塞錄分段）。
     */
    private fun launchClipConsumer(channel: Channel<ClipCommand>, s: AppSettings, sessionDir: File): Job =
        scope.launch(clipDispatcher) {
            val recorder = SegmentRecorder(
                sessionDir,
                s.segmentMinutes * 60_000_000L,
                orientationDegrees,
            ) { encoder?.outputFormat }
            val planner = ClipPlanner<EventInfo>(s.preSeconds * 1_000_000L, s.postSeconds * 1_000_000L)
            val clipper = SegmentClipper(app)
            val jobs = Channel<ClipJob>(Channel.UNLIMITED)
            // 已送出但尚未完成的工作；保留規則要保護它們用到的分段
            val inFlight = AtomicReference<List<ClipJob>>(emptyList())
            val worker = launch(Dispatchers.IO) {
                for (job in jobs) {
                    saveClip(clipper, job)
                    inFlight.updateAndGet { it - job }
                    channel.trySend(ClipCommand.JobDone)
                }
            }

            val pending = ArrayList<ClipRange<EventInfo>>()
            var lastPts = Long.MIN_VALUE
            var maxGen = 0
            var reportedErrors = 0

            fun protectedRanges(): List<LongRange> {
                val out = ArrayList<LongRange>()
                for (r in pending) out.add(r.startUs..r.endUs)
                for (j in inFlight.get()) out.add(j.range.startUs..j.range.endUs)
                planner.openRangeStartUs()?.let { out.add(it..maxOf(it, lastPts)) }
                return out
            }

            fun submit(range: ClipRange<EventInfo>) {
                val job = ClipJob(range, recorder.completed.toList())
                inFlight.updateAndGet { it + job }
                jobs.trySend(job)
            }

            // 結尾已被完成分段涵蓋的範圍才能剪
            fun submitReady() {
                val newest = recorder.completed.lastOrNull() ?: return
                val iter = pending.iterator()
                while (iter.hasNext()) {
                    val r = iter.next()
                    if (r.endUs <= newest.lastPtsUs) {
                        iter.remove()
                        submit(r)
                    }
                }
            }

            // 保留規則：完成分段只留最新 3 段，有待剪範圍需要的舊段不刪；總數有上限
            fun cleanup() {
                val newest = recorder.completed.lastOrNull() ?: return
                recorder.deleteOlderThan(newest.index - (KEEP_SEGMENTS - 1), protectedRanges())
                val removed = recorder.trimOldest(SEGMENT_RESERVE_COUNT)
                if (removed > 0) Log.w(TAG, "受保護的分段過多，已刪除最舊的 $removed 段")
            }

            fun addRanges(ranges: List<ClipRange<EventInfo>>) {
                if (ranges.isEmpty()) return
                pending.addAll(ranges)
                submitReady()
            }

            try {
                for (cmd in channel) {
                    when (cmd) {
                        is ClipCommand.Sample -> {
                            // 已被備援取代的舊編碼器殘留樣本
                            if (cmd.gen < maxGen) continue
                            maxGen = cmd.gen
                            val sample = cmd.sample
                            lastPts = sample.ptsUs
                            if (recorder.onSample(sample, cmd.gen) != null) {
                                submitReady()
                                cleanup()
                            }
                            if (recorder.errorCount > reportedErrors) {
                                reportedErrors = recorder.errorCount
                                _status.update { it.copy(errorMessage = "分段錄影寫入失敗") }
                            }
                            addRanges(planner.onSample(sample.ptsUs, sample.isKeyFrame))
                        }
                        is ClipCommand.EventStarted -> planner.onEventStarted(cmd.id, cmd.startUs)
                        is ClipCommand.Decision ->
                            addRanges(planner.onDecision(cmd.id, cmd.save, cmd.endUs, cmd.info))
                        is ClipCommand.JobDone -> cleanup()
                        is ClipCommand.Flush -> {
                            planner.flush(lastPts)?.let { pending.add(it) }
                            recorder.finish()
                            // 範圍結尾超出錄到的內容時，剪輯會剪到最後一個樣本
                            for (r in pending) submit(r)
                            pending.clear()
                            break
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    jobs.close()
                    worker.join()
                    recorder.release()
                }
            }
        }

    /** 在剪片 worker 內呼叫：剪出一個片段並更新計數；失敗只更新錯誤訊息，不影響後續工作。 */
    private suspend fun saveClip(clipper: SegmentClipper, job: ClipJob) {
        val r = job.range
        val result = try {
            clipper.clip(
                job.segments, r.startUs, r.endUs, orientationDegrees,
                startEpochMillis = { firstPtsUs -> wallMillisFromPtsUs(wallOffsetMs, firstPtsUs) },
            ) { name, durationMs, firstPtsUs ->
                val info = camera.latestCaptureInfo
                val s = settings
                val manual = !(s.shutterAuto && s.isoAuto) && _status.value.manualSupported
                buildClipMetadata(
                    fileName = name,
                    durationMs = durationMs,
                    startEpochMillis = wallMillisFromPtsUs(wallOffsetMs, firstPtsUs),
                    firstPtsUs = firstPtsUs,
                    events = r.events,
                    camera = CameraMeta(
                        exposureNs = info.exposureNs ?: s.exposureTimeNs,
                        iso = info.iso ?: s.iso,
                        manual = manual,
                        width = encoderWidth,
                        height = encoderHeight,
                        fps = (1000.0 / lastIntervalMs).roundToInt().coerceAtLeast(1),
                        orientationDegrees = orientationDegrees,
                    ),
                    appVersion = appVersion,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        result.onSuccess {
            clipsSaved.incrementAndGet()
            publishCounters()
        }.onFailure { e ->
            Log.e(TAG, "寫入片段失敗", e)
            _status.update { it.copy(errorMessage = "儲存片段失敗：${e.message ?: e.javaClass.simpleName}") }
        }
    }

    /** 釋放所有原生資源；引擎之後不可再使用（程序結束前通常不需要呼叫）。 */
    fun release() {
        camera.release()
        recheckWorker?.cancel()
        pipelineLock.withJavaLock {
            detector.release()
            accumulator.releaseAll()
            zeroMat.release()
            rgbaMat.release()
            classifier.close()
            yolo.close()
        }
        recheckExecutor.shutdown()
    }

    companion object {
        private const val TAG = "MeteorEngine"
        const val REASON_USER = "使用者停止"
        private const val PREVIEW_INTERVAL_MS = 100L
        private const val STATUS_INTERVAL_MS = 500L
        /** 磁碟上保留的已完成分段數（另外還有 1 段錄製中）。 */
        private const val KEEP_SEGMENTS = 3
        private const val HDR_FALLBACK_MESSAGE = "HDR 無法與目前設定同時使用，已改用 SDR"
        private const val NIGHT_RUNNING_MESSAGE = "夜空最佳化中…"
        private const val NIGHT_TIMEOUT_MS = 10_000L
        private const val SLOW_AE_INTERVAL_MS = 60_000L
        private const val AE_CHECK_INTERVAL_MS = 100L
        private const val AE_APPLY_TIMEOUT_MS = 1_500L
        private const val AE_SETTLE_FRAMES = 3
        private const val SUPPRESS_FRAMES_AFTER = 3
        private const val SUPPRESS_MAX_NS = 3_000_000_000L
        private const val RECHECK_DRAIN_MS = 10_000L
        private const val FLOOD_NOTICE_MS = 10_000L
    }
}
