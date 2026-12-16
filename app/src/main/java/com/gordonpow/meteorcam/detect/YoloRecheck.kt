/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * 本檔的解碼、NMS、框對應與輸入規劃移植自 MetDetPy
 * （https://github.com/LilacMeteorObservatory/MetDetPy）的 MetLib/model.py 與 MetLib/utils.py。
 * 搭配的 YOLO 權重 yolo_meteor.tflite 來自 MetDetPy 的 yolov5s_v2，可能衍生自 YOLOv5（AGPL-3.0）。
 */
package com.gordonpow.meteorcam.detect

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** YOLO 偵測框；座標為 [x1,y1,x2,y2]，[score] 為 sqrt(類別分數 × objectness)。 */
data class YoloBox(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val cls: Int,
    val score: Float,
)

/** YOLO 類別順序；第 0 類為流星。 */
val YOLO_CLASSES = listOf(
    "METEOR", "PLANE_SATELLITE", "RED_SPRITE", "LIGHTNING", "JET",
    "RARE_SPRITE", "SPACECRAFT", "BUGS", "OTHERS",
)

/** 每個預測列的欄位數：cx、cy、w、h、objectness 與 9 類機率。 */
internal const val YOLO_ROW_SIZE = 14

/**
 * 解碼 YOLO 輸出 [out]（[rows] 列，每列 cx,cy,w,h,obj,9 類機率；座標為模型輸入像素）。
 * 步驟：obj 大於 [objThre]；cls = argmax；joint = 類別機率 × obj；joint 至少 [posThre]²；
 * 同類別 NMS（IoU [iouThre]）；score = sqrt(joint)。結果依分數由高到低。
 */
fun decodeYolo(
    out: FloatArray,
    rows: Int,
    objThre: Float = 0.25f,
    posThre: Float = 0.25f,
    iouThre: Float = 0.45f,
): List<YoloBox> {
    val minJoint = posThre * posThre
    val boxes = ArrayList<YoloBox>()
    for (i in 0 until rows) {
        val base = i * YOLO_ROW_SIZE
        val obj = out[base + 4]
        if (!(obj > objThre)) continue
        var best = 0
        var bestP = out[base + 5]
        for (c in 1 until YOLO_CLASSES.size) {
            val p = out[base + 5 + c]
            if (p > bestP) {
                bestP = p
                best = c
            }
        }
        val joint = bestP * obj
        if (!(joint >= minJoint)) continue
        val cx = out[base]
        val cy = out[base + 1]
        val w = out[base + 2]
        val h = out[base + 3]
        boxes.add(YoloBox(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, best, sqrt(joint)))
    }
    return nms(boxes, iouThre)
}

/** 同類別才互相抑制的 NMS；IoU 大於 [iouThre] 的低分框被丟棄。回傳依分數由高到低排序。 */
fun nms(boxes: List<YoloBox>, iouThre: Float): List<YoloBox> {
    val sorted = boxes.sortedByDescending { it.score }
    val kept = ArrayList<YoloBox>()
    for (b in sorted) {
        var suppressed = false
        for (k in kept) {
            if (k.cls == b.cls && iou(k, b) > iouThre) {
                suppressed = true
                break
            }
        }
        if (!suppressed) kept.add(b)
    }
    return kept
}

internal fun iou(a: YoloBox, b: YoloBox): Float {
    val iw = min(a.x2, b.x2) - max(a.x1, b.x1)
    val ih = min(a.y2, b.y2) - max(a.y1, b.y1)
    if (iw <= 0f || ih <= 0f) return 0f
    val inter = iw * ih
    val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
    return if (union > 0f) inter / union else 0f
}

/** 取第一個（最高分）與候選框交集面積大於 0 的框；沒有回傳 null（對應 MetDetPy utils.py 的行為）。 */
fun matchCandidate(boxes: List<YoloBox>, left: Float, top: Float, right: Float, bottom: Float): YoloBox? {
    for (b in boxes) {
        val iw = min(b.x2, right) - max(b.x1, left)
        val ih = min(b.y2, bottom) - max(b.y1, top)
        if (iw > 0f && ih > 0f) return b
    }
    return null
}

/**
 * 疊加圖（[srcW]×[srcH]）送進 YOLO 前的規劃。
 * 與 MetDetPy 相同：高大於寬且長寬比與模型相差超過 [tol] 時轉置成橫式；轉置後長寬比仍差超過 [tol]
 * 時，以 0 補邊（右側或下側）到模型長寬比，再縮放到模型輸入尺寸。
 * @property canvasW 轉置、補邊後的畫布寬。
 * @property canvasH 轉置、補邊後的畫布高。
 */
internal data class YoloInputPlan(
    val transpose: Boolean,
    val srcW: Int,
    val srcH: Int,
    val canvasW: Int,
    val canvasH: Int,
) {
    /** 轉置後（補邊前）的寬。 */
    val tw: Int get() = if (transpose) srcH else srcW

    /** 轉置後（補邊前）的高。 */
    val th: Int get() = if (transpose) srcW else srcH

    val padded: Boolean get() = canvasW != tw || canvasH != th
}

internal fun planYoloInput(srcW: Int, srcH: Int, inW: Int, inH: Int, tol: Float = 0.2f): YoloInputPlan {
    val hw = inH.toFloat() / inW
    val ratio = srcH.toFloat() / srcW
    val transpose = abs(ratio - hw) > tol && (ratio - 1f) * (hw - 1f) < 0f
    val tw = if (transpose) srcH else srcW
    val th = if (transpose) srcW else srcH
    var cw = tw
    var ch = th
    if (abs(th.toFloat() / tw - hw) > tol) {
        if (th.toFloat() / tw > hw) cw = max(tw, (th / hw).roundToInt())
        else ch = max(th, (tw * hw).roundToInt())
    }
    return YoloInputPlan(transpose, srcW, srcH, cw, ch)
}

/** 把模型輸入座標的框換回疊加圖座標（先換到畫布尺度，再還原轉置；補邊在右下，不需位移）。 */
internal fun mapYoloBoxToStack(b: YoloBox, plan: YoloInputPlan, inW: Int, inH: Int): YoloBox {
    val sx = plan.canvasW.toFloat() / inW
    val sy = plan.canvasH.toFloat() / inH
    val x1 = b.x1 * sx
    val y1 = b.y1 * sy
    val x2 = b.x2 * sx
    val y2 = b.y2 * sy
    return if (plan.transpose) b.copy(x1 = y1, y1 = x1, x2 = y2, y2 = x2) else b.copy(x1 = x1, y1 = y1, x2 = x2, y2 = y2)
}

/**
 * YOLO 複查模型（MetDetPy yolov5s_v2 的 TFLite fp16 版，LiteRT Interpreter，僅 CPU）。
 *
 * 輸入 NHWC float32 `[1,H,W,3]`（實際尺寸以模型為準，預期 544×960）；輸出 `[1,N,14]`。
 * 只使用 `assets/yolo_meteor.tflite`；載入失敗時 [isAvailable] 為 false，[loadError] 說明原因。
 * 推論、重新載入與關閉共用 [ModelLock]；只在複查 worker（或離線分析協程）使用。
 */
class YoloRecheck(private val context: Context) {

    private var interpreter: Interpreter? = null
    private var inputW = DEFAULT_INPUT_W
    private var inputH = DEFAULT_INPUT_H
    private var rows = 0
    private var inputBuffer: ByteBuffer? = null
    private var outputBuffer: ByteBuffer? = null
    private var plane = FloatArray(0)
    private var triple = FloatArray(0)
    private var outArray = FloatArray(0)

    /** 最近一次推論耗時（毫秒）；尚未推論為 0。 */
    @Volatile
    var lastInferenceMs: Long = 0L
        private set

    /** 載入失敗的訊息（繁體中文）；成功為 null。 */
    @Volatile
    var loadError: String? = null
        private set

    val isAvailable: Boolean get() = interpreter != null

    init {
        load()
    }

    fun reload() = synchronized(ModelLock) {
        close()
        load()
    }

    fun close() = synchronized(ModelLock) {
        try {
            interpreter?.close()
        } catch (e: Throwable) {
            Log.w(TAG, "關閉 YOLO 模型失敗", e)
        }
        interpreter = null
        inputBuffer = null
        outputBuffer = null
        loadError = null
    }

    /**
     * 對灰階疊加圖（[w]×[h]，列優先）推論，回傳疊加圖座標的框（依分數由高到低）。
     * 沒有模型、輸入長度不符或推論失敗時回傳 null，不會丟例外。
     */
    fun run(gray: ByteArray, w: Int, h: Int): List<YoloBox>? = synchronized(ModelLock) {
        val interp = interpreter ?: return null
        val inBuf = inputBuffer ?: return null
        val outBuf = outputBuffer ?: return null
        if (w <= 0 || h <= 0 || gray.size != w * h) return null
        val t0 = SystemClock.elapsedRealtime()
        try {
            val plan = planYoloInput(w, h, inputW, inputH)
            preprocess(gray, plan, inBuf)
            outBuf.rewind()
            interp.run(inBuf, outBuf)
            outBuf.rewind()
            outBuf.asFloatBuffer().get(outArray)
            val boxes = decodeYolo(outArray, rows)
            lastInferenceMs = SystemClock.elapsedRealtime() - t0
            boxes.map { mapYoloBoxToStack(it, plan, inputW, inputH) }
        } catch (e: Throwable) {
            Log.w(TAG, "YOLO 推論失敗", e)
            null
        }
    }

    /**
     * 灰階 → CV_32F ×1/255 → INTER_CUBIC 縮放（不 letterbox）→ 複製成 3 通道寫入 NHWC 緩衝。
     * 所有 Mat 都在 finally 釋放。
     */
    private fun preprocess(gray: ByteArray, plan: YoloInputPlan, inBuf: ByteBuffer) {
        val mats = ArrayList<Mat>(5)
        try {
            val src = Mat(plan.srcH, plan.srcW, CvType.CV_8UC1).also { mats.add(it) }
            src.put(0, 0, gray)
            var cur = src
            if (plan.transpose) {
                val t = Mat().also { mats.add(it) }
                Core.transpose(cur, t)
                cur = t
            }
            if (plan.padded) {
                val p = Mat().also { mats.add(it) }
                Core.copyMakeBorder(
                    cur, p, 0, plan.canvasH - cur.rows(), 0, plan.canvasW - cur.cols(),
                    Core.BORDER_CONSTANT, Scalar(0.0),
                )
                cur = p
            }
            val f = Mat().also { mats.add(it) }
            cur.convertTo(f, CvType.CV_32F, 1.0 / 255.0)
            cur = f
            if (cur.cols() != inputW || cur.rows() != inputH) {
                val r = Mat().also { mats.add(it) }
                Imgproc.resize(cur, r, Size(inputW.toDouble(), inputH.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
                cur = r
            }
            cur.get(0, 0, plane)
        } finally {
            for (m in mats) m.release()
        }
        var o = 0
        for (v in plane) {
            triple[o++] = v
            triple[o++] = v
            triple[o++] = v
        }
        inBuf.rewind()
        inBuf.asFloatBuffer().put(triple)
    }

    private fun load() {
        loadError = null
        try {
            val map = context.assets.openFd(ASSET_NAME).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                }
            }
            val interp = Interpreter(map, Interpreter.Options().setNumThreads(2))
            val inT = interp.getInputTensor(0)
            val outT = interp.getOutputTensor(0)
            val inShape = inT.shape()
            val outShape = outT.shape()
            if (inShape.size != 4 || inShape[0] != 1 || inShape[3] != 3 || inShape[1] <= 0 || inShape[2] <= 0 ||
                inT.dataType() != DataType.FLOAT32
            ) {
                interp.close()
                loadError = "YOLO 模型輸入形狀不符：預期 [1,H,W,3] float32"
                return
            }
            if (outShape.size != 3 || outShape[0] != 1 || outShape[2] != YOLO_ROW_SIZE ||
                outT.dataType() != DataType.FLOAT32
            ) {
                interp.close()
                loadError = "YOLO 模型輸出形狀不符：預期 [1,N,$YOLO_ROW_SIZE] float32"
                return
            }
            inputH = inShape[1]
            inputW = inShape[2]
            rows = outShape[1]
            plane = FloatArray(inputW * inputH)
            triple = FloatArray(inputW * inputH * 3)
            outArray = FloatArray(rows * YOLO_ROW_SIZE)
            inputBuffer = ByteBuffer.allocateDirect(inputW * inputH * 3 * 4).order(ByteOrder.nativeOrder())
            outputBuffer = ByteBuffer.allocateDirect(rows * YOLO_ROW_SIZE * 4).order(ByteOrder.nativeOrder())
            interpreter = interp
        } catch (e: Throwable) {
            Log.w(TAG, "載入 YOLO 模型失敗", e)
            interpreter?.close()
            interpreter = null
            loadError = "YOLO 模型載入失敗：${e.message ?: e.javaClass.simpleName}"
        }
    }

    companion object {
        private const val TAG = "YoloRecheck"
        const val ASSET_NAME = "yolo_meteor.tflite"
        private const val DEFAULT_INPUT_W = 960
        private const val DEFAULT_INPUT_H = 544
    }
}
