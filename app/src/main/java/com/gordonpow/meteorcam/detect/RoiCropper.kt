/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * 本檔的 ROI 裁切規則（planRoiSide / roiRect / cropAndResize）移植自
 * MetDetPy（https://github.com/LilacMeteorObservatory/MetDetPy）的
 * MetLib/imgproc.py 中的 plan_roi_size 與 crop_roi，參數採用其預設的 gate 設定。
 * 來源 commit：a757ee45882b11a148a56f990e289fcaee2603e2。
 */
package com.gordonpow.meteorcam.detect

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** ROI 在原圖座標的位置：左上角 ([left], [top])，邊長 [side]（可超出影像）。 */
data class RoiRect(val left: Int, val top: Int, val side: Int)

/** 依事件外框從原始灰階疊加圖裁出分類器輸入。純函式部分可在 JVM 測試。 */
object RoiCropper {
    const val CANVAS = 224
    private const val MIN_SIDE = 224
    private const val SCALE = 1.2
    private const val TARGET_LONG_SIDE = 64
    private const val SIDE_FLOOR = 32

    /** 外框寬 [w]、高 [h]（整數像素）對應的正方形 ROI 邊長。 */
    fun planRoiSide(w: Int, h: Int): Int {
        val boxLong = max(max(w, h), 1)
        val desired = ceil(CANVAS.toDouble() * boxLong / TARGET_LONG_SIDE).toInt()
        var side = min(max(desired, SIDE_FLOOR), MIN_SIDE)
        side = max(side, ceil(SCALE * boxLong).toInt())
        side = max(side, ceil(SCALE * min(w, h)).toInt())
        return max(1, side)
    }

    /** 外框四角截斷成整數後的 (x1, y1, x2, y2)，與 MetDetPy 一致。 */
    fun truncatedBox(bbox: BoundingBox): IntArray =
        intArrayOf(bbox.left.toInt(), bbox.top.toInt(), bbox.right.toInt(), bbox.bottom.toInt())

    /** 依外框算出建議邊長。 */
    fun planRoiSide(bbox: BoundingBox): Int {
        val b = truncatedBox(bbox)
        return planRoiSide(b[2] - b[0], b[3] - b[1])
    }

    /** 以外框中心為中心、邊長 [side] 的 ROI 位置（未裁到影像範圍內）。 */
    fun roiRect(bbox: BoundingBox, side: Int): RoiRect {
        val b = truncatedBox(bbox)
        val cx = (b[0] + b[2]) / 2.0
        val cy = (b[1] + b[3]) / 2.0
        return RoiRect(floor(cx - side / 2.0).toInt(), floor(cy - side / 2.0).toInt(), side)
    }

    /** 同 [cropAndResize]，來源為列優先的灰階位元組（[w]×[h]）。 */
    fun cropAndResize(gray: ByteArray, w: Int, h: Int, bbox: BoundingBox): ByteArray {
        require(gray.size == w * h) { "灰階資料長度須為 ${w * h}" }
        val m = Mat(h, w, CvType.CV_8UC1)
        try {
            m.put(0, 0, gray)
            return cropAndResize(m, bbox)
        } finally {
            m.release()
        }
    }

    /**
     * 從 [stack]（CV_8UC1）裁出 ROI，超出影像的部分補 0，縮成 224x224 後回傳位元組（列優先）。
     * side 小於 224 用 INTER_LINEAR，否則 INTER_AREA。
     */
    fun cropAndResize(stack: Mat, bbox: BoundingBox): ByteArray {
        val side = planRoiSide(bbox)
        val r = roiRect(bbox, side)
        val roi = Mat.zeros(side, side, CvType.CV_8UC1)
        val out = Mat()
        try {
            val sx1 = max(0, r.left)
            val sy1 = max(0, r.top)
            val sx2 = min(stack.cols(), r.left + side)
            val sy2 = min(stack.rows(), r.top + side)
            if (sx2 > sx1 && sy2 > sy1) {
                val src = stack.submat(Rect(sx1, sy1, sx2 - sx1, sy2 - sy1))
                val dst = roi.submat(Rect(sx1 - r.left, sy1 - r.top, sx2 - sx1, sy2 - sy1))
                try {
                    src.copyTo(dst)
                } finally {
                    src.release()
                    dst.release()
                }
            }
            val interp = if (side < CANVAS) Imgproc.INTER_LINEAR else Imgproc.INTER_AREA
            Imgproc.resize(roi, out, Size(CANVAS.toDouble(), CANVAS.toDouble()), 0.0, 0.0, interp)
            val bytes = ByteArray(CANVAS * CANVAS)
            out.get(0, 0, bytes)
            return bytes
        } finally {
            roi.release()
            out.release()
        }
    }
}
