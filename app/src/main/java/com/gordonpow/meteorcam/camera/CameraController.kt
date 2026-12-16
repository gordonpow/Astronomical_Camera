package com.gordonpow.meteorcam.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.gordonpow.meteorcam.settings.AppSettings
import java.nio.ByteBuffer
import java.util.concurrent.Executor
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
)

/** 最近一筆 TotalCaptureResult 的實際曝光時間與 ISO。 */
data class CaptureInfo(val exposureNs: Long?, val iso: Int?)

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

    /** 最近一筆 TotalCaptureResult 的曝光與 ISO。 */
    @Volatile
    var latestCaptureInfo: CaptureInfo = CaptureInfo(null, null)
        private set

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
    private var encoderFallback: (() -> Surface?)? = null
    private var fallbackTried = false
    private var reconnectAttempt = 0

    /** 每次啟動、停止、重連遞增；舊的非同步回呼比對後直接忽略。 */
    private var generation = 0

    /**
     * 啟動相機。DETECTING 模式需要 [encoderSurface]。
     * 工作階段建立失敗時，呼叫一次 [encoderFallback]（在相機執行緒；引擎應以 1280x720 重建編碼器
     * 並回傳新 Surface）後重試；仍失敗則進入 Error。
     */
    fun start(
        mode: CameraMode,
        settings: AppSettings,
        encoderSurface: Surface?,
        encoderFallback: (() -> Surface?)? = null,
    ) {
        handler.post {
            generation++
            this.mode = mode
            this.settings = settings
            this.encoderSurface = encoderSurface
            this.encoderFallback = encoderFallback
            fallbackTried = false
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

    /** 只重建重複請求，不重建工作階段。 */
    fun applySettings(settings: AppSettings) {
        handler.post {
            this.settings = settings
            if (session != null && state is CameraState.Running) {
                try {
                    startRepeating()
                } catch (e: Exception) {
                    onRuntimeFailure("更新相機設定失敗：${e.message}")
                }
            }
        }
    }

    /** 關閉工作階段、相機與 ImageReader，狀態變為 Closed。 */
    fun stop() {
        handler.post { stopInternal() }
    }

    /** 停止並結束相機執行緒。呼叫後不可再使用。 */
    fun release() {
        handler.post { stopInternal() }
        thread.quitSafely()
    }

    // ---- 以下都在相機執行緒 ----

    private fun stopInternal() {
        generation++
        handler.removeCallbacksAndMessages(null)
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

    private fun createSession() {
        val dev = device ?: return
        val caps = capabilities ?: return fail("找不到後鏡頭")
        val idx = closestSizeIndex(caps.yuvSizes.map { it.width to it.height }, 1280, 720)
        if (idx < 0) return fail("相機不支援 YUV_420_888 輸出")
        val size = caps.yuvSizes[idx]

        val newReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        newReader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        reader = newReader

        val outputs = mutableListOf(OutputConfiguration(newReader.surface))
        val enc = if (mode == CameraMode.DETECTING) encoderSurface else null
        if (enc != null) outputs.add(OutputConfiguration(enc))

        val gen = generation
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != generation) {
                    s.close()
                    return
                }
                session = s
                try {
                    startRepeating()
                } catch (e: Exception) {
                    onRuntimeFailure("啟動預覽請求失敗：${e.message}")
                    return
                }
                reconnectAttempt = 0
                setState(CameraState.Running(mode))
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                s.close()
                if (gen != generation) return
                onConfigureFailure()
            }
        }
        try {
            dev.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback),
            )
        } catch (e: CameraAccessException) {
            onRuntimeFailure("建立相機工作階段失敗：${e.message}")
        } catch (e: IllegalStateException) {
            onRuntimeFailure("建立相機工作階段失敗：${e.message}")
        } catch (e: IllegalArgumentException) {
            onConfigureFailure()
        }
    }

    /** 工作階段設定失敗：DETECTING 先用備援編碼器重試一次，仍失敗進入 Error。 */
    private fun onConfigureFailure() {
        val fallback = encoderFallback
        if (mode == CameraMode.DETECTING && !fallbackTried && fallback != null) {
            fallbackTried = true
            val newSurface = try { fallback() } catch (e: Exception) { null }
            if (newSurface != null) {
                encoderSurface = newSurface
                closeSessionAndReader()
                createSession()
                return
            }
        }
        fail("相機工作階段設定失敗（裝置可能不支援同時輸出 1080p 編碼與分析影格）")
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
            listener.onFrame(
                AnalysisFrame(image.timestamp, plane.buffer, plane.rowStride, image.width, image.height),
            )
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

        val exposureRange = caps.exposureRangeNs
        val isoRange = caps.isoRange
        if (settings.manualExposure && caps.manualSensorSupported && exposureRange != null && isoRange != null) {
            val exposure = settings.exposureTimeNs.coerceIn(exposureRange.first, exposureRange.last)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, settings.iso.coerceIn(isoRange.first, isoRange.last))
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exposure, MIN_FRAME_DURATION_NS))
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            caps.chooseAutoFpsRange()?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }

        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        if (!caps.fixedFocus) builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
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
                latestCaptureInfo = CaptureInfo(
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.SENSOR_SENSITIVITY),
                )
            }
        }, handler)
    }

    /** 執行中的失敗：DETECTING 以 2、4、8 秒退避重連；PREVIEW 直接 Error。 */
    private fun onRuntimeFailure(message: String) {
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
        generation++
        closeAll()
        setState(CameraState.Error(message))
    }

    private companion object {
        const val TAG = "CameraController"
        const val MIN_FRAME_DURATION_NS = 33_333_333L
        val BACKOFF_MS = longArrayOf(2_000L, 4_000L, 8_000L)
    }
}
