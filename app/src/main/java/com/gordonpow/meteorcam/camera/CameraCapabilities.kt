package com.gordonpow.meteorcam.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.RequiresApi
import kotlin.math.abs

/**
 * HDR（10 位元 HLG）支援摘要。
 *
 * @property available 可用於 HLG10 錄影（API 33 以上、鏡頭、編碼器都支援）。
 * @property reason 不可用時的繁體中文原因；可用為 null。
 * @property standardMixable HLG10 的輸出可與 STANDARD 串流在同一工作階段混用。
 * @property p010Sizes `YCBCR_P010` 輸出尺寸（分析串流在不可混用時使用）。
 * @property hdrEncoderName 支援 HEVC Main10 的編碼器名稱。
 */
data class HdrSupport(
    val available: Boolean,
    val reason: String?,
    val standardMixable: Boolean,
    val p010Sizes: List<Size>,
    val hdrEncoderName: String? = null,
)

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
    /** `LENS_INFO_MINIMUM_FOCUS_DISTANCE`（屈光度）；0 表示定焦。 */
    val minFocusDiopters: Float,
    val awbModes: IntArray,
    val afModes: IntArray,
    /** 支援 MANUAL_POST_PROCESSING，且 AWB_MODE_OFF 可用（可手動設定色溫增益）。 */
    val manualPostProcessing: Boolean,
    val evRange: IntRange?,
    val evStep: Float,
    /** 可用的 FPS 選項（24、30、60 中篩選）。 */
    val fpsOptions: List<Int>,
    val hdr: HdrSupport,
    /** `CONTROL_AE_LOCK_AVAILABLE`。 */
    val aeLockAvailable: Boolean,
) {
    /** 降噪模式：MINIMAL → OFF → FAST；清單中都沒有時回傳 null（不設定）。 */
    fun chooseNoiseReduction(): Int? = pickNoiseReduction(noiseReductionModes)

    /** 指定 [fps] 的 AE 目標幀率範圍：優先 `[fps, fps]`，否則 upper == fps 且下限最高者；找不到回傳 null。 */
    fun fpsRangeFor(fps: Int): Range<Int>? =
        fpsRanges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: fpsRanges.filter { it.upper == fps }.maxByOrNull { it.lower }

    /** 預覽（PRIV）串流尺寸：優先 1920x1080，其次 1280x720；都沒有時選最接近 1080p 者。 */
    fun previewSize(): Size? = pickPreviewSize(encoderSizes)

    /** 分析串流（YUV_420_888）尺寸：最接近 1280x720。 */
    fun analysisSize(): Size? {
        val i = closestSizeIndex(yuvSizes.map { it.width to it.height }, 1280, 720)
        return yuvSizes.getOrNull(i)
    }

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
            encoderSizes == other.encoderSizes &&
            minFocusDiopters == other.minFocusDiopters &&
            awbModes.contentEquals(other.awbModes) &&
            afModes.contentEquals(other.afModes) &&
            manualPostProcessing == other.manualPostProcessing &&
            evRange == other.evRange &&
            evStep == other.evStep &&
            fpsOptions == other.fpsOptions &&
            hdr == other.hdr &&
            aeLockAvailable == other.aeLockAvailable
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
        h = 31 * h + minFocusDiopters.hashCode()
        h = 31 * h + awbModes.contentHashCode()
        h = 31 * h + afModes.contentHashCode()
        h = 31 * h + manualPostProcessing.hashCode()
        h = 31 * h + (evRange?.hashCode() ?: 0)
        h = 31 * h + evStep.hashCode()
        h = 31 * h + fpsOptions.hashCode()
        h = 31 * h + hdr.hashCode()
        h = 31 * h + aeLockAvailable.hashCode()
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

/** 預覽尺寸挑選（純函式）：1920x1080 → 1280x720 → 最接近 1920x1080。 */
internal fun pickPreviewSize(sizes: List<Size>): Size? {
    sizes.firstOrNull { it.width == 1920 && it.height == 1080 }?.let { return it }
    sizes.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }
    val i = closestSizeIndex(sizes.map { it.width to it.height }, 1920, 1080)
    return sizes.getOrNull(i)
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
        val awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val evRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()
            ?: emptyList()
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        val encoderSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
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
            fpsRanges = fpsRanges,
            yuvSizes = yuvSizes,
            encoderSizes = encoderSizes,
            minFocusDiopters = minFocus,
            awbModes = awbModes,
            afModes = afModes,
            manualPostProcessing = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps &&
                CameraMetadata.CONTROL_AWB_MODE_OFF in awbModes,
            evRange = evRange?.let { it.lower..it.upper },
            evStep = evStep,
            fpsOptions = readFpsOptions(map, fpsRanges, yuvSizes, encoderSizes),
            hdr = readHdr(c, map),
            aeLockAvailable = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true,
        )
    }

    private fun readFpsOptions(
        map: StreamConfigurationMap?,
        fpsRanges: List<Range<Int>>,
        yuvSizes: List<Size>,
        encoderSizes: List<Size>,
    ): List<Int> {
        val durations = ArrayList<Long>()
        if (map != null) {
            val yuvIdx = closestSizeIndex(yuvSizes.map { it.width to it.height }, 1280, 720)
            yuvSizes.getOrNull(yuvIdx)?.let {
                durations.add(runCatching { map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) }.getOrDefault(0L))
            }
            val encSize = encoderSizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: encoderSizes.getOrNull(closestSizeIndex(encoderSizes.map { it.width to it.height }, 1920, 1080))
            if (encSize != null) {
                val d = runCatching { map.getOutputMinFrameDuration(MediaRecorder::class.java, encSize) }.getOrDefault(0L)
                durations.add(
                    if (d > 0L) d
                    else runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, encSize) }.getOrDefault(0L),
                )
            }
            pickPreviewSize(encoderSizes)?.let {
                durations.add(runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, it) }.getOrDefault(0L))
            }
        }
        return CameraMath.fpsOptions(
            fpsRanges.map { it.lower to it.upper },
            durations.filter { it > 0L },
        ) { f -> avcSupports1080p(f) }
    }

    /** SDR 編碼器（H.264）是否支援 1080p 的 [fps]；查詢失敗時視為支援。 */
    private fun avcSupports1080p(fps: Int): Boolean = try {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val encoders = list.codecInfos.filter { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes }
        encoders.isEmpty() || encoders.any {
            it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
                ?.areSizeAndRateSupported(1920, 1080, fps.toDouble()) != false
        }
    } catch (e: Exception) {
        true
    }

    private fun readHdr(c: CameraCharacteristics, map: StreamConfigurationMap?): HdrSupport {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return HdrSupport(false, REASON_OS, false, emptyList())
        }
        return try {
            readHdr33(c, map)
        } catch (e: Exception) {
            Log.w(TAG, "讀取 HDR 能力失敗", e)
            HdrSupport(false, REASON_CAMERA, false, emptyList())
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun readHdr33(c: CameraCharacteristics, map: StreamConfigurationMap?): HdrSupport {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
        val hlg = DynamicRangeProfiles.HLG10
        val cameraOk = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in caps &&
            profiles != null && hlg in profiles.supportedProfiles
        if (!cameraOk) return HdrSupport(false, REASON_CAMERA, false, emptyList())
        val mixable = DynamicRangeProfiles.STANDARD in profiles.getProfileCaptureRequestConstraints(hlg)
        val p010 = map?.getOutputSizes(ImageFormat.YCBCR_P010)?.toList() ?: emptyList()
        val encoder = findMain10Encoder()
            ?: return HdrSupport(false, REASON_ENCODER, mixable, p010)
        return HdrSupport(true, null, mixable, p010, encoder)
    }

    /** 找出支援 `video/hevc` Main10 的編碼器名稱；沒有回傳 null。 */
    private fun findMain10Encoder(): String? = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_HEVC in it.supportedTypes }
            .firstOrNull { info ->
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
            }?.name
    } catch (e: Exception) {
        null
    }

    private const val TAG = "CameraCapabilities"
    private const val REASON_OS = "需要 Android 13 以上"
    private const val REASON_CAMERA = "此手機鏡頭不支援 10 位元 HDR"
    private const val REASON_ENCODER = "此手機沒有 10 位元 HEVC 編碼器"
}
