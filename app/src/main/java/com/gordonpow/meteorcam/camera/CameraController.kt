package com.gordonpow.meteorcam.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import com.gordonpow.meteorcam.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max

/**
 * 分析用影格（只含 Y 平面）。
 *
 * 只在 [CameraController.Listener.onFrame] 執行期間有效：回呼結束後 Image 立即關閉，
 * [y] 的內容不可再讀取；需要保留請自行複製。
 */
class AnalysisFrame(
    val timestampNs: Long,
    val y: ByteBuffer,
    val rowStride: Int,
    val width: Int,
    val height: Int,
    /** 與前一張影格相比，曝光、ISO、對焦距離或白平衡增益有變化（找不到對應 capture result 時為 false）。 */
    val captureChanged: Boolean = false,
)

/** 最近一筆 TotalCaptureResult 的實際曝光時間、ISO 與影格時間。 */
data class CaptureInfo(val exposureNs: Long?, val iso: Int?, val frameDurationNs: Long? = null)

/** 預覽用 SurfaceTexture 與其緩衝尺寸、感光元件方向；由控制器擁有，UI 不可釋放。 */
data class PreviewTextureInfo(
    val texture: SurfaceTexture,
    val width: Int,
    val height: Int,
    val sensorOrientation: Int,
)

/** 目前工作階段的實際輸出組合。 */
data class SessionInfo(
    val colorPreview: Boolean,
    val hdrActive: Boolean,
    /** 要求 HDR 但實際以 SDR 錄影。 */
    val hdrFallback: Boolean,
)

/** 重建編碼器的要求；[width]、[height] 為 null 表示沿用目前尺寸。 */
data class EncoderRequest(val width: Int?, val height: Int?, val hdr: Boolean)

/** 單張影格的 capture result 摘要（以 SENSOR_TIMESTAMP 為鍵）。 */
private class CaptureStamp(
    val exposureNs: Long?,
    val iso: Int?,
    val focus: Float?,
    val gains: FloatArray?,
) {
    fun differsFrom(o: CaptureStamp): Boolean {
        if (exposureNs != o.exposureNs || iso != o.iso) return true
        if (focus != null && o.focus != null && abs(focus - o.focus) > 0.05f) return true
        if (gains != null && o.gains != null && gains.size == o.gains.size) {
            for (i in gains.indices) {
                val base = max(abs(o.gains[i]), 1e-3f)
                if (abs(gains[i] - o.gains[i]) / base > 0.02f) return true
            }
        }
        return false
    }
}

/** 工作階段嘗試方案。 */
private data class SessionPlan(val hdr: Boolean, val preview: Boolean, val force720: Boolean = false)

/** 相機運作模式。 */
enum class CameraMode { PREVIEW, DETECTING }

/** 相機狀態。 */
sealed interface CameraState {
    data object Closed : CameraState
    data object Opening : CameraState
    data class Running(val mode: CameraMode) : CameraState
    data class Reconnecting(val attempt: Int) : CameraState
    data class Error(val message: String) : CameraState
}

/**
 * Camera2 控制器：自己擁有名為 "camera" 的 HandlerThread，所有相機呼叫都在該執行緒。
 * 公開方法可從任何執行緒呼叫（會 post 到相機執行緒）。
 * [Listener] 的回呼也在相機執行緒上執行。
 */
class CameraController(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        /** 在相機執行緒呼叫；[frame] 只在此呼叫期間有效。 */
        fun onFrame(frame: AnalysisFrame)

        fun onStateChanged(state: CameraState)
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera").also { it.start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    @Volatile
    private var cachedCapabilities: CameraCapabilities? = null

    /** 後鏡頭能力（第一次存取時才讀取；沒有後鏡頭或讀取失敗為 null）。 */
    val capabilities: CameraCapabilities?
        get() = cachedCapabilities
            ?: CameraCapabilitiesReader.readBackCamera(manager).also { cachedCapabilities = it }

    /** 最近一筆 TotalCaptureResult 的曝光、ISO 與影格時間。 */
    @Volatile
    var latestCaptureInfo: CaptureInfo = CaptureInfo(null, null)
        private set

    private val _previewTexture = MutableStateFlow<PreviewTextureInfo?>(null)

    /** 工作階段含預覽串流時有值，否則為 null。 */
    val previewTexture: StateFlow<PreviewTextureInfo?> = _previewTexture.asStateFlow()

    private val _sessionInfo = MutableStateFlow(SessionInfo(colorPreview = false, hdrActive = false, hdrFallback = false))
    val sessionInfo: StateFlow<SessionInfo> = _sessionInfo.asStateFlow()

    @Volatile
    private var previewAttached = false

    @Volatile
    private var arrivedFrames = 0L

    @Volatile
    private var deliveredFrames = 0L

    /** 被 acquireLatestImage 跳過（來不及處理）的影格數，累計值。 */
    val droppedFrames: Long
        get() = max(0L, arrivedFrames - deliveredFrames)

    // 以下欄位只在相機執行緒存取。
    private var state: CameraState = CameraState.Closed
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var mode = CameraMode.PREVIEW
    private var settings = AppSettings()
    private var encoderSurface: Surface? = null
    private var encoderFallback: ((EncoderRequest) -> Surface?)? = null
    private var encoderHdr = false
    private var encoder720 = false
    private var hdrRequested = false
    private var aeOverride: Pair<Long, Int>? = null
    private var aeLocked = false
    private var plans: List<SessionPlan> = emptyList()
    private var planIndex = 0
    private var activePlan: SessionPlan? = null
    private var reconnectAttempt = 0

    // 預覽用 SurfaceTexture：整個程序只建一次（分離模式），由控制器擁有。
    private var texture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var sessionHasPreview = false
    private var y8Buffer = ByteArray(0)
    private var lastAwbTransform: ColorSpaceTransform? = null
    private val stamps = LinkedHashMap<Long, CaptureStamp>()
    private var prevFrameStamp: CaptureStamp? = null

    /** 每次啟動、停止、重連遞增；舊的非同步回呼比對後直接忽略。 */
    private var generation = 0

    /**
     * 啟動相機。DETECTING 模式需要 [encoderSurface]。
     *
     * [hdr] 表示 [encoderSurface] 是 HDR（HLG10）編碼器的輸入；只有 DETECTING 模式會用 HDR 工作階段。
     * 工作階段建立失敗時依序嘗試：HDR＋預覽、HDR、SDR＋預覽、SDR、720p SDR。
     * 需要 SDR 或 720p 編碼器時呼叫 [encoderFallback]（在相機執行緒；引擎應重建編碼器並回傳新 Surface）。
     * 全部失敗則進入 Error。
     */
    fun start(
        mode: CameraMode,
        settings: AppSettings,
        encoderSurface: Surface?,
        encoderFallback: ((EncoderRequest) -> Surface?)? = null,
        hdr: Boolean = false,
        aeOverride: Pair<Long, Int>? = null,
        aeLocked: Boolean = false,
    ) {
        handler.post {
            generation++
            this.mode = mode
            this.settings = settings
            this.encoderSurface = encoderSurface
            this.encoderFallback = encoderFallback
            this.encoderHdr = hdr && mode == CameraMode.DETECTING
            this.encoder720 = false
            this.hdrRequested = this.encoderHdr
            this.aeOverride = aeOverride
            this.aeLocked = aeLocked
            planIndex = 0
            plans = buildPlans()
            reconnectAttempt = 0
            if (mode == CameraMode.DETECTING && encoderSurface == null) {
                fail("偵測模式需要編碼器輸出")
                return@post
            }
            closeSessionAndReader()
            if (device != null) {
                setState(CameraState.Opening)
                createSession()
            } else {
                openDevice()
            }
        }
    }

    /**
     * 只重建重複請求，不重建工作階段。[aeOverride] 是軟體自動曝光的覆寫值（曝光, ISO），
     * 只對 AUTO 的項目生效；[aeLocked] 在沒有手動感光元件時鎖定自動曝光。
     */
    fun applySettings(settings: AppSettings, aeOverride: Pair<Long, Int>? = null, aeLocked: Boolean = false) {
        handler.post {
            this.settings = settings
            this.aeOverride = aeOverride
            this.aeLocked = aeLocked
            restartRepeating()
        }
    }

    /** UI 的 TextureView 接上或離開預覽 SurfaceTexture 時呼叫；只切換重複請求的目標，不重建工作階段。 */
    fun setPreviewAttached(attached: Boolean) {
        handler.post {
            if (previewAttached == attached) return@post
            previewAttached = attached
            if (sessionHasPreview) restartRepeating()
        }
    }

    private fun restartRepeating() {
        if (session != null && state is CameraState.Running) {
            try {
                startRepeating()
            } catch (e: Exception) {
                onRuntimeFailure("更新相機設定失敗：${e.message}")
            }
        }
    }

    /** 關閉工作階段、相機與 ImageReader，狀態變為 Closed。 */
    fun stop() {
        handler.post { stopInternal() }
    }

    /** 停止並結束相機執行緒。呼叫後不可再使用。 */
    fun release() {
        handler.post {
            stopInternal()
            runCatching { texture?.release() }
            texture = null
        }
        thread.quitSafely()
    }

    // ---- 以下都在相機執行緒 ----

    private fun stopInternal() {
        generation++
        // 不清空整個佇列：stop 之後才排入的 start 必須保留（旋轉重建時舊 onStop 與新 onStart 會連續排入）。
        closeAll()
        setState(CameraState.Closed)
    }

    private fun setState(newState: CameraState) {
        if (state == newState) return
        state = newState
        listener.onStateChanged(newState)
    }

    private fun closeSessionAndReader() {
        try { session?.close() } catch (_: Exception) { }
        session = null
        try { reader?.close() } catch (_: Exception) { }
        reader = null
        try { previewSurface?.release() } catch (_: Exception) { }
        previewSurface = null
        sessionHasPreview = false
        _previewTexture.value = null
        stamps.clear()
        prevFrameStamp = null
    }

    private fun closeAll() {
        closeSessionAndReader()
        try { device?.close() } catch (_: Exception) { }
        device = null
    }

    @SuppressLint("MissingPermission")
    private fun openDevice() {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail("沒有相機權限")
            return
        }
        val caps = capabilities
        if (caps == null) {
            fail("找不到後鏡頭")
            return
        }
        setState(CameraState.Opening)
        val gen = generation
        try {
            manager.openCamera(caps.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    device = camera
                    createSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (gen != generation) return
                    device = null
                    onRuntimeFailure("相機已中斷連線")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (gen != generation) return
                    device = null
                    onRuntimeFailure(describeError(error))
                }
            }, handler)
        } catch (e: SecurityException) {
            fail("沒有相機權限")
        } catch (e: CameraAccessException) {
            onRuntimeFailure("無法開啟相機：${e.message}")
        } catch (e: IllegalArgumentException) {
            onRuntimeFailure("無法開啟相機：${e.message}")
        }
    }

    private fun describeError(error: Int): String = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "相機正被其他應用程式使用"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "同時開啟的相機過多"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "相機已被系統政策停用"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "相機裝置發生錯誤"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "相機服務發生錯誤"
        else -> "相機發生未知錯誤（$error）"
    }

    /** 依 HDR 要求列出嘗試順序。 */
    private fun buildPlans(): List<SessionPlan> {
        val caps = capabilities
        val detecting = mode == CameraMode.DETECTING
        val canPreview = caps?.previewSize() != null
        val list = ArrayList<SessionPlan>()
        val hdr = caps?.hdr
        val hdrUsable = hdrRequested && hdr != null && hdr.available &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (hdr.standardMixable || hdr.p010Sizes.isNotEmpty())
        if (hdrUsable) {
            if (canPreview) list.add(SessionPlan(hdr = true, preview = true))
            list.add(SessionPlan(hdr = true, preview = false))
        }
        if (canPreview) list.add(SessionPlan(hdr = false, preview = true))
        list.add(SessionPlan(hdr = false, preview = false))
        if (detecting) list.add(SessionPlan(hdr = false, preview = false, force720 = true))
        return list
    }

    private fun createSession() {
        if (device == null) return
        startPlan()
    }

    /** 從 [planIndex] 開始，嘗試建立第一個可行的工作階段；全部用完則失敗。 */
    private fun startPlan() {
        while (planIndex < plans.size) {
            val plan = plans[planIndex]
            if (!prepareEncoderFor(plan)) {
                planIndex++
                continue
            }
            closeSessionAndReader()
            if (tryCreateSession(plan)) return
            planIndex++
        }
        fail("相機工作階段設定失敗（裝置可能不支援同時輸出 1080p 編碼與分析影格）")
    }

    /** 必要時要求引擎重建 SDR 或 720p 編碼器；無法重建回傳 false（略過該方案）。 */
    private fun prepareEncoderFor(plan: SessionPlan): Boolean {
        if (mode != CameraMode.DETECTING || plan.hdr) return true
        val needSdr = encoderHdr
        val need720 = plan.force720 && !encoder720
        if (!needSdr && !need720) return true
        val fallback = encoderFallback ?: return false
        val newSurface = try {
            fallback(
                EncoderRequest(
                    width = if (plan.force720) 1280 else null,
                    height = if (plan.force720) 720 else null,
                    hdr = false,
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "重建編碼器失敗", e)
            null
        } ?: return false
        encoderSurface = newSurface
        encoderHdr = false
        if (plan.force720) encoder720 = true
        return true
    }

    /** 建立並送出工作階段設定；同步失敗回傳 false，非同步失敗由 callback 換下一個方案。 */
    private fun tryCreateSession(plan: SessionPlan): Boolean {
        val dev = device ?: return false
        val caps = capabilities ?: run { fail("找不到後鏡頭"); return true }
        val hdrCaps = caps.hdr
        val mixable = hdrCaps.standardMixable
        val usingP010 = plan.hdr && !mixable
        val size = if (usingP010) {
            val i = closestSizeIndex(hdrCaps.p010Sizes.map { it.width to it.height }, 1280, 720)
            hdrCaps.p010Sizes.getOrNull(i)
        } else {
            caps.analysisSize()
        }
        if (size == null) {
            Log.w(TAG, "沒有可用的分析串流尺寸：$plan")
            return false
        }

        val newReader = try {
            if (usingP010 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) newP010Reader(size.width, size.height)
            else if (usingP010) return false
            else ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        } catch (e: Exception) {
            Log.w(TAG, "建立 ImageReader 失敗", e)
            return false
        }
        newReader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        reader = newReader

        val outputs = mutableListOf<OutputConfiguration>()
        val analysisOut = OutputConfiguration(newReader.surface)
        val enc = if (mode == CameraMode.DETECTING) encoderSurface else null
        val encOut = enc?.let { OutputConfiguration(it) }
        var previewOut: OutputConfiguration? = null
        if (plan.preview) {
            val tex = ensureTexture()
            val pSize = caps.previewSize()
            if (tex != null && pSize != null) {
                tex.setDefaultBufferSize(pSize.width, pSize.height)
                val surf = Surface(tex)
                previewSurface = surf
                previewOut = OutputConfiguration(surf)
            }
        }
        if (plan.hdr) {
            applyHdrProfiles(analysisOut, encOut, previewOut, usingP010, mixable)
        }
        outputs.add(analysisOut)
        encOut?.let { outputs.add(it) }
        previewOut?.let { outputs.add(it) }

        val gen = generation
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != generation) {
                    s.close()
                    return
                }
                session = s
                activePlan = plan
                sessionHasPreview = previewOut != null
                prevFrameStamp = null
                try {
                    startRepeating()
                } catch (e: Exception) {
                    onRuntimeFailure("啟動預覽請求失敗：${e.message}")
                    return
                }
                reconnectAttempt = 0
                val pSize = caps.previewSize()
                val tex = texture
                _previewTexture.value =
                    if (sessionHasPreview && tex != null && pSize != null) {
                        PreviewTextureInfo(tex, pSize.width, pSize.height, caps.sensorOrientation)
                    } else {
                        null
                    }
                _sessionInfo.value = SessionInfo(
                    colorPreview = sessionHasPreview,
                    hdrActive = plan.hdr,
                    hdrFallback = hdrRequested && !plan.hdr,
                )
                setState(CameraState.Running(mode))
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                s.close()
                if (gen != generation) return
                Log.w(TAG, "工作階段設定失敗：$plan")
                planIndex++
                startPlan()
            }
        }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback)
        try {
            // 只記錄，不作為跳過的依據（部分手機的回報不準）
            runCatching { Log.i(TAG, "isSessionConfigurationSupported($plan) = ${dev.isSessionConfigurationSupported(config)}") }
            dev.createCaptureSession(config)
        } catch (e: CameraAccessException) {
            onRuntimeFailure("建立相機工作階段失敗：${e.message}")
        } catch (e: IllegalStateException) {
            onRuntimeFailure("建立相機工作階段失敗：${e.message}")
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "工作階段設定不合法：$plan", e)
            return false
        }
        return true
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun newP010Reader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, ImageFormat.YCBCR_P010, 3)

    /** HDR 輸出設定（API 33）：編碼器 HLG10；預覽可混用 STANDARD 時用 STANDARD，否則 HLG10；分析串流 P010 時 HLG10。 */
    private fun applyHdrProfiles(
        analysis: OutputConfiguration,
        enc: OutputConfiguration?,
        preview: OutputConfiguration?,
        analysisIsP010: Boolean,
        mixable: Boolean,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        setHlg(enc)
        if (!mixable) setHlg(preview)
        if (analysisIsP010) setHlg(analysis)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun setHlg(config: OutputConfiguration?) {
        config?.setDynamicRangeProfile(DynamicRangeProfiles.HLG10)
    }

    private fun ensureTexture(): SurfaceTexture? {
        texture?.let { return it }
        return try {
            SurfaceTexture(false).also { texture = it }
        } catch (e: Exception) {
            Log.w(TAG, "建立預覽 SurfaceTexture 失敗", e)
            null
        }
    }

    private fun onImageAvailable(r: ImageReader) {
        arrivedFrames++
        val image = try {
            r.acquireLatestImage()
        } catch (e: IllegalStateException) {
            null
        } ?: return
        try {
            deliveredFrames++
            val plane = image.planes[0]
            val stamp = stamps[image.timestamp]
            val prev = prevFrameStamp
            val changed = stamp != null && prev != null && stamp.differsFrom(prev)
            if (stamp != null) prevFrameStamp = stamp
            if (image.format == IMAGE_FORMAT_P010) {
                val w = image.width
                val h = image.height
                if (y8Buffer.size < w * h) y8Buffer = ByteArray(w * h)
                CameraMath.p010ToY8(plane.buffer, plane.rowStride, w, h, y8Buffer)
                listener.onFrame(
                    AnalysisFrame(image.timestamp, ByteBuffer.wrap(y8Buffer, 0, w * h), w, w, h, changed),
                )
            } else {
                listener.onFrame(
                    AnalysisFrame(
                        image.timestamp, plane.buffer, plane.rowStride, image.width, image.height, changed,
                    ),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "處理影格時發生例外", e)
        } finally {
            image.close()
        }
    }

    private fun startRepeating() {
        val dev = device ?: return
        val s = session ?: return
        val readerSurface = reader?.surface ?: return
        val caps = capabilities ?: return
        val detecting = mode == CameraMode.DETECTING
        val enc = if (detecting) encoderSurface else null

        val builder = dev.createCaptureRequest(
            if (detecting) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW,
        )
        builder.addTarget(readerSurface)
        if (enc != null) builder.addTarget(enc)
        // 沒有 TextureView 消費時不能輸出到預覽 Surface，否則緩衝區用完會卡住整個請求
        val pv = previewSurface
        if (sessionHasPreview && previewAttached && pv != null) builder.addTarget(pv)

        val st = settings
        val fps = st.fps
        val exposureRange = caps.exposureRangeNs
        val isoRange = caps.isoRange
        val manualPath = caps.manualSensorSupported && (!(st.shutterAuto && st.isoAuto) || aeOverride != null)
        if (manualPath && exposureRange != null && isoRange != null) {
            val ov = aeOverride
            val rawExposure = if (st.shutterAuto && ov != null) ov.first else st.exposureTimeNs
            val rawIso = if (st.isoAuto && ov != null) ov.second else st.iso
            val exposure = rawExposure.coerceIn(exposureRange.first, exposureRange.last)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, rawIso.coerceIn(isoRange.first, isoRange.last))
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, CameraMath.frameDurationNs(fps, exposure))
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            caps.fpsRangeFor(fps)?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            val range = caps.evRange
            if (range != null && caps.evStep > 0f) {
                val idx = Math.round(st.evCompensation / caps.evStep).coerceIn(range.first, range.last)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx)
            }
            if (aeLocked && detecting && caps.aeLockAvailable) {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            }
        }

        setWhiteBalance(builder, caps, st)

        if (!caps.fixedFocus) {
            if (st.focusAuto && CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in caps.afModes) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    st.focusDiopters.coerceIn(0f, caps.minFocusDiopters),
                )
            }
        }
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF in caps.oisModes) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        if (CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF in caps.videoStabilizationModes) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
        }
        caps.chooseNoiseReduction()?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }

        s.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                latestCaptureInfo = CaptureInfo(exposure, iso, result.get(CaptureResult.SENSOR_FRAME_DURATION))
                if (result.get(CaptureResult.CONTROL_AWB_MODE) == CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                    result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastAwbTransform = it }
                }
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                stamps[ts] = CaptureStamp(
                    exposure,
                    iso,
                    result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    g?.let { floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue) },
                )
                if (stamps.size > STAMP_LIMIT) {
                    val it = stamps.keys.iterator()
                    it.next()
                    it.remove()
                }
            }
        }, handler)
    }

    private fun setWhiteBalance(builder: CaptureRequest.Builder, caps: CameraCapabilities, st: AppSettings) {
        val auto = { builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO) }
        when {
            st.wbAuto -> auto()
            st.wbPreset != 0 && st.wbPreset in caps.awbModes ->
                builder.set(CaptureRequest.CONTROL_AWB_MODE, st.wbPreset)
            caps.manualPostProcessing -> {
                val g = CameraMath.kelvinToGains(st.wbKelvin)
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
                )
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[2], g[3]))
                builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, lastAwbTransform ?: IDENTITY_TRANSFORM)
            }
            else -> auto()
        }
    }

    /** 執行中的失敗：DETECTING 以 2、4、8 秒退避重連；PREVIEW 直接 Error。 */
    private fun onRuntimeFailure(message: String) {
        Log.w(TAG, "執行中失敗：$message（mode=$mode，重連次數=$reconnectAttempt）")
        if (mode != CameraMode.DETECTING || reconnectAttempt >= BACKOFF_MS.size) {
            fail(message)
            return
        }
        val delay = BACKOFF_MS[reconnectAttempt]
        reconnectAttempt++
        generation++
        closeAll()
        setState(CameraState.Reconnecting(reconnectAttempt))
        val gen = generation
        handler.postDelayed({
            if (gen == generation) openDevice()
        }, delay)
    }

    private fun fail(message: String) {
        Log.w(TAG, "相機失敗：$message（mode=$mode）")
        generation++
        closeAll()
        setState(CameraState.Error(message))
    }

    private companion object {
        const val TAG = "CameraController"
        const val STAMP_LIMIT = 16
        const val IMAGE_FORMAT_P010 = 0x36 // ImageFormat.YCBCR_P010（API 33，用常數避免低版本載入問題）
        val IDENTITY_TRANSFORM = ColorSpaceTransform(intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1))
        val BACKOFF_MS = longArrayOf(2_000L, 4_000L, 8_000L)
    }
}
