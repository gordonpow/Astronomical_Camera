package com.gordonpow.meteorcam.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Size
import kotlin.math.abs

/**
 * 後鏡頭的能力摘要。由 [CameraCapabilitiesReader.readBackCamera] 讀取，之後不可變。
 *
 * @property encoderSizes SurfaceTexture／MediaCodec 輸入 Surface 可用的輸出尺寸。
 */
data class CameraCapabilities(
    val cameraId: String,
    val manualSensorSupported: Boolean,
    val exposureRangeNs: LongRange?,
    val isoRange: IntRange?,
    val fixedFocus: Boolean,
    val timestampRealtime: Boolean,
    val sensorOrientation: Int,
    val oisModes: IntArray,
    val videoStabilizationModes: IntArray,
    val noiseReductionModes: IntArray,
    val fpsRanges: List<Range<Int>>,
    val yuvSizes: List<Size>,
    val encoderSizes: List<Size>,
) {
    /** 降噪模式：MINIMAL → OFF → FAST；清單中都沒有時回傳 null（不設定）。 */
    fun chooseNoiseReduction(): Int? = pickNoiseReduction(noiseReductionModes)

    /** 自動模式的幀率範圍：包含 30 且下限最低者；找不到回傳 null。 */
    fun chooseAutoFpsRange(): Range<Int>? =
        fpsRanges.filter { 30 in it.lower..it.upper }.minByOrNull { it.lower }

    /** 影片方向提示（後鏡頭標準公式）。 */
    fun orientationHint(displayRotationDegrees: Int): Int =
        computeOrientationHint(sensorOrientation, displayRotationDegrees)

    // IntArray 欄位需要自訂 equals／hashCode，才能讓資料類別比較正確。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraCapabilities) return false
        return cameraId == other.cameraId &&
            manualSensorSupported == other.manualSensorSupported &&
            exposureRangeNs == other.exposureRangeNs &&
            isoRange == other.isoRange &&
            fixedFocus == other.fixedFocus &&
            timestampRealtime == other.timestampRealtime &&
            sensorOrientation == other.sensorOrientation &&
            oisModes.contentEquals(other.oisModes) &&
            videoStabilizationModes.contentEquals(other.videoStabilizationModes) &&
            noiseReductionModes.contentEquals(other.noiseReductionModes) &&
            fpsRanges == other.fpsRanges &&
            yuvSizes == other.yuvSizes &&
            encoderSizes == other.encoderSizes
    }

    override fun hashCode(): Int {
        var h = cameraId.hashCode()
        h = 31 * h + manualSensorSupported.hashCode()
        h = 31 * h + (exposureRangeNs?.hashCode() ?: 0)
        h = 31 * h + (isoRange?.hashCode() ?: 0)
        h = 31 * h + fixedFocus.hashCode()
        h = 31 * h + timestampRealtime.hashCode()
        h = 31 * h + sensorOrientation
        h = 31 * h + oisModes.contentHashCode()
        h = 31 * h + videoStabilizationModes.contentHashCode()
        h = 31 * h + noiseReductionModes.contentHashCode()
        h = 31 * h + fpsRanges.hashCode()
        h = 31 * h + yuvSizes.hashCode()
        h = 31 * h + encoderSizes.hashCode()
        return h
    }
}

/** 標準後鏡頭方向公式：`(sensorOrientation - displayRotation + 360) % 360`。 */
internal fun computeOrientationHint(sensorOrientation: Int, displayRotationDegrees: Int): Int =
    ((sensorOrientation - displayRotationDegrees) % 360 + 360) % 360

/** 降噪模式挑選（純函式）：MINIMAL → OFF → FAST。 */
internal fun pickNoiseReduction(modes: IntArray): Int? = when {
    CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL in modes -> CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
    CameraMetadata.NOISE_REDUCTION_MODE_OFF in modes -> CameraMetadata.NOISE_REDUCTION_MODE_OFF
    CameraMetadata.NOISE_REDUCTION_MODE_FAST in modes -> CameraMetadata.NOISE_REDUCTION_MODE_FAST
    else -> null
}

/**
 * 挑出最接近目標尺寸的索引；清單為空回傳 -1。
 * 先偏好長寬比接近目標（容差 0.02）者，再比面積差。
 */
internal fun closestSizeIndex(sizes: List<Pair<Int, Int>>, targetW: Int, targetH: Int): Int {
    if (sizes.isEmpty()) return -1
    val targetAspect = targetW.toDouble() / targetH
    val targetArea = targetW.toLong() * targetH
    var bestIndex = -1
    var bestAspectPenalty = Int.MAX_VALUE
    var bestAreaDiff = Long.MAX_VALUE
    for ((i, s) in sizes.withIndex()) {
        if (s.first <= 0 || s.second <= 0) continue
        val aspectPenalty = if (abs(s.first.toDouble() / s.second - targetAspect) > 0.02) 1 else 0
        val areaDiff = abs(s.first.toLong() * s.second - targetArea)
        if (aspectPenalty < bestAspectPenalty ||
            (aspectPenalty == bestAspectPenalty && areaDiff < bestAreaDiff)
        ) {
            bestIndex = i
            bestAspectPenalty = aspectPenalty
            bestAreaDiff = areaDiff
        }
    }
    return bestIndex
}

/** 從 [CameraManager] 讀取後鏡頭能力。 */
object CameraCapabilitiesReader {

    /** 讀取第一個 `LENS_FACING_BACK` 鏡頭；沒有或讀取失敗回傳 null。 */
    fun readBackCamera(manager: CameraManager): CameraCapabilities? {
        return try {
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                return read(id, c)
            }
            null
        } catch (e: CameraAccessException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun read(id: String, c: CameraCharacteristics): CameraCapabilities {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val tsSource = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        return CameraCapabilities(
            cameraId = id,
            manualSensorSupported = manual && expRange != null && isoRange != null,
            exposureRangeNs = expRange?.let { it.lower..it.upper },
            isoRange = isoRange?.let { it.lower..it.upper },
            fixedFocus = minFocus <= 0f,
            timestampRealtime = tsSource == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            oisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0),
            videoStabilizationModes =
                c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0),
            noiseReductionModes =
                c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0),
            fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()
                ?: emptyList(),
            yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList(),
            encoderSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList(),
        )
    }
}
