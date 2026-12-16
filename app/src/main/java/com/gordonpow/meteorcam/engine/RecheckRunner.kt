package com.gordonpow.meteorcam.engine

import com.gordonpow.meteorcam.detect.BoundingBox
import com.gordonpow.meteorcam.detect.ClassifierMath
import com.gordonpow.meteorcam.detect.EventImages
import com.gordonpow.meteorcam.detect.MeteorClassifier
import com.gordonpow.meteorcam.detect.RoiCropper
import com.gordonpow.meteorcam.detect.YoloRecheck
import com.gordonpow.meteorcam.detect.matchCandidate

/**
 * 單一候選的 YOLO 複查流程：960 寬疊加圖 → MobileNet 背景過濾 → YOLO 單尺度推論 → 取與候選相交的最高分框。
 * YOLO 不可用時退回只用 MobileNet。
 *
 * 非執行緒安全，只在複查 worker（即時）或離線分析協程使用；洪水防護由呼叫端先判斷。
 */
class RecheckRunner(private val classifier: MeteorClassifier, private val yolo: YoloRecheck) {

    /**
     * @param images 事件影像；[EventImages.recheckGray] 為空時回傳 NO_STACK（未判斷）。
     * @param bbox 候選外框（分析影像座標）。
     * @param threshold YOLO 判為流星的最低分數（設定的 AI 門檻）。
     */
    fun run(images: EventImages, bbox: BoundingBox, threshold: Float): RecheckResult {
        // YOLO 不可用：退回現行行為（640 疊加圖 ROI，只用 MobileNet 的流星機率）
        if (!yolo.isAvailable) return fallback(images)
        val w = images.recheckWidth
        val h = images.recheckHeight
        if (w <= 0 || h <= 0 || images.recheckGray.size != w * h) {
            return unjudged(RecheckReason.NO_STACK)
        }
        val s = images.analysisToRecheckScale
        val cand = BoundingBox(bbox.left * s, bbox.top * s, bbox.right * s, bbox.bottom * s)
        // 背景過濾：用 960 疊加圖依 RoiCropper 規則裁出 ROI
        val roi = RoiCropper.cropAndResize(images.recheckGray, w, h, cand)
        val probs = classifier.probabilities(roi)
        val pBackground = probs?.get(BACKGROUND_INDEX)
        if (pBackground != null && pBackground >= GATE_BACKGROUND_THRESHOLD) {
            return decideRecheck(pBackground, null, true, threshold)
        }
        val boxes = yolo.run(images.recheckGray, w, h) ?: return fallback(images, pBackground)
        val match = matchCandidate(boxes, cand.left, cand.top, cand.right, cand.bottom)
        return decideRecheck(pBackground, match, true, threshold)
    }

    private fun fallback(images: EventImages, pBackground: Float? = null): RecheckResult =
        decideFallback(classifier.classify(images.roiGray), pBackground)

    private companion object {
        const val BACKGROUND_INDEX = ClassifierMath.NUM_CLASSES - 1
    }
}
