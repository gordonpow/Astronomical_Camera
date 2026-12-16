package com.gordonpow.meteorcam.detect

import android.content.Context
import android.net.Uri
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/** 模型來源。 */
enum class ModelSource { IMPORTED, BUNDLED, NONE }

/** MobileNet 與 YOLO 的推論、重新載入與關閉共用的鎖，避免推論中模型被關閉。 */
internal object ModelLock

/**
 * 分類器的前處理與後處理純函式（不依賴 Android，可在 JVM 測試）。
 * 模型：MetDetPy MobileNetV3 區域分類器，輸入 NHWC RGB float32，輸出 9 類 logits。
 */
object ClassifierMath {
    const val INPUT_SIZE = 224
    const val NUM_CLASSES = 9

    /** 類別順序；第 0 類為流星。 */
    val CLASS_NAMES = listOf(
        "METEOR", "PLANE_SATELLITE", "RED_SPRITE", "LIGHTNING", "JET",
        "RARE_SPRITE", "SPACECRAFT", "BUGS", "BACKGROUND",
    )

    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    /**
     * 灰階 [gray]（224*224，列優先）轉成 NHWC 3 通道輸入並寫入 [out]（長度 224*224*3）：
     * 灰階值複製成 RGB，`x/255` 後減 ImageNet 平均、除以標準差。
     */
    fun fillInput(gray: ByteArray, out: FloatArray) {
        require(gray.size == INPUT_SIZE * INPUT_SIZE) { "灰階資料長度須為 ${INPUT_SIZE * INPUT_SIZE}" }
        require(out.size == gray.size * 3) { "輸出陣列長度須為 ${gray.size * 3}" }
        var o = 0
        for (g in gray) {
            val v = (g.toInt() and 0xFF) / 255f
            out[o++] = (v - MEAN[0]) / STD[0]
            out[o++] = (v - MEAN[1]) / STD[1]
            out[o++] = (v - MEAN[2]) / STD[2]
        }
    }

    /** 數值穩定的 softmax（先減最大值）。 */
    fun softmax(logits: FloatArray): FloatArray {
        if (logits.isEmpty()) return FloatArray(0)
        var m = logits[0]
        for (v in logits) if (v > m) m = v
        val e = DoubleArray(logits.size) { Math.exp((logits[it] - m).toDouble()) }
        val sum = e.sum()
        return FloatArray(logits.size) { (e[it] / sum).toFloat() }
    }

    /** logits 的流星分數（softmax 後第 0 類）；含 NaN 或長度不足 2 時回傳 null。 */
    fun meteorScore(logits: FloatArray): Float? {
        if (logits.size < 2 || logits.any { it.isNaN() }) return null
        val p = softmax(logits)[0]
        return if (p.isNaN()) null else p.coerceIn(0f, 1f)
    }
}

/**
 * 流星分類器（MetDetPy MobileNetV3，LiteRT Interpreter，僅 CPU）。
 *
 * 輸入 [1,224,224,3] float32；輸出 [1,9] float32 logits，分數為 softmax 後第 0 類（METEOR）的機率。
 * 模型檔可缺：沒有模型時 [isAvailable] 為 false，[classify] 回傳 null。
 * 匯入的模型驗證失敗時退回內建模型，[loadError] 保留說明。
 *
 * 推論、重新載入與關閉共用 [ModelLock]；YOLO 複查啟用後，只在複查 worker（或離線分析協程）使用。
 */
class MeteorClassifier(private val context: Context) {

    private var interpreter: Interpreter? = null
    private val inputArray = FloatArray(INPUT_SIZE * INPUT_SIZE * 3)
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    private val outputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(ClassifierMath.NUM_CLASSES * 4).order(ByteOrder.nativeOrder())

    /** 目前載入的模型來源。 */
    var modelSource: ModelSource = ModelSource.NONE
        private set

    /** 模型載入或驗證失敗的訊息（繁體中文）；沒有失敗則為 null。退回內建模型時仍保留。 */
    var loadError: String? = null
        private set

    val isAvailable: Boolean get() = interpreter != null

    init {
        load()
    }

    /**
     * 回傳「是流星」的機率；沒有模型、輸入長度不符或推論失敗時回傳 null，不會丟例外。
     * @param roiGray 224*224 個灰階位元組，列優先
     */
    fun classify(roiGray: ByteArray): Float? {
        val logits = logits(roiGray) ?: return null
        return ClassifierMath.meteorScore(logits)
    }

    /**
     * 回傳 9 類 softmax 機率（順序見 [ClassifierMath.CLASS_NAMES]，最後一類為 BACKGROUND）；
     * 沒有模型、輸入長度不符、推論失敗或含 NaN 時回傳 null，不會丟例外。
     */
    fun probabilities(roiGray: ByteArray): FloatArray? {
        val logits = logits(roiGray) ?: return null
        if (logits.any { it.isNaN() }) return null
        val p = ClassifierMath.softmax(logits)
        return if (p.any { it.isNaN() }) null else p
    }

    private fun logits(roiGray: ByteArray): FloatArray? = synchronized(ModelLock) {
        val interp = interpreter ?: return null
        if (roiGray.size != INPUT_SIZE * INPUT_SIZE) return null
        try {
            ClassifierMath.fillInput(roiGray, inputArray)
            inputBuffer.rewind()
            inputBuffer.asFloatBuffer().put(inputArray)
            outputBuffer.rewind()
            interp.run(inputBuffer, outputBuffer)
            outputBuffer.rewind()
            val logits = FloatArray(ClassifierMath.NUM_CLASSES)
            outputBuffer.asFloatBuffer().get(logits)
            logits
        } catch (e: Throwable) {
            Log.w(TAG, "推論失敗", e)
            null
        }
    }

    /** 關閉並重新載入模型（使用者匯入模型後呼叫）。 */
    fun reload() = synchronized(ModelLock) {
        close()
        load()
    }

    fun close() = synchronized(ModelLock) {
        try {
            interpreter?.close()
        } catch (e: Throwable) {
            Log.w(TAG, "關閉模型失敗", e)
        }
        interpreter = null
        modelSource = ModelSource.NONE
        loadError = null
    }

    private fun load() {
        loadError = null
        val imported = File(context.filesDir, MODEL_REL_PATH)
        if (imported.isFile) {
            val err = try {
                FileInputStream(imported).use { fis ->
                    val map = fis.channel.map(FileChannel.MapMode.READ_ONLY, 0, imported.length())
                    open(map, ModelSource.IMPORTED)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "載入匯入的模型失敗", e)
                "匯入的模型載入失敗：${e.message ?: e.javaClass.simpleName}"
            }
            if (err == null) return
            loadError = "$err；已改用內建模型"
        }
        if (!hasAsset()) return
        try {
            val map = context.assets.openFd(ASSET_NAME).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                }
            }
            val err = open(map, ModelSource.BUNDLED)
            if (err != null) loadError = err
        } catch (e: Throwable) {
            Log.w(TAG, "載入內建模型失敗", e)
            interpreter?.close()
            interpreter = null
            modelSource = ModelSource.NONE
            loadError = "內建模型載入失敗：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun hasAsset(): Boolean = try {
        context.assets.list("")?.contains(ASSET_NAME) == true
    } catch (e: Exception) {
        false
    }

    /** 驗證並載入模型；成功回傳 null，格式不符回傳錯誤訊息（不改變現有狀態）。 */
    private fun open(model: MappedByteBuffer, source: ModelSource): String? {
        val interp = Interpreter(model, Interpreter.Options().setNumThreads(2))
        val inT = interp.getInputTensor(0)
        val outT = interp.getOutputTensor(0)
        if (!inT.shape().contentEquals(intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 3)) ||
            inT.dataType() != DataType.FLOAT32
        ) {
            interp.close()
            return "模型輸入形狀不符：預期 [1,224,224,3] float32"
        }
        if (!outT.shape().contentEquals(intArrayOf(1, ClassifierMath.NUM_CLASSES)) ||
            outT.dataType() != DataType.FLOAT32
        ) {
            interp.close()
            return "模型輸出形狀不符：預期 [1,9] float32（9 類 logits，第 0 類為流星）"
        }
        interpreter = interp
        modelSource = source
        return null
    }

    companion object {
        private const val TAG = "MeteorClassifier"
        const val INPUT_SIZE = ClassifierMath.INPUT_SIZE
        const val ASSET_NAME = "meteor_classifier.tflite"
        private const val MODEL_REL_PATH = "models/meteor_classifier.tflite"

        /** 將使用者選的檔案複製到 filesDir/models/（先寫暫存檔再改名，確保原子性）。 */
        fun importModel(context: Context, source: Uri): Result<Unit> = runCatching {
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val tmp = File(dir, "meteor_classifier.tflite.tmp")
            val dest = File(dir, "meteor_classifier.tflite")
            try {
                val input = context.contentResolver.openInputStream(source)
                    ?: error("無法開啟所選檔案")
                input.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
                check(tmp.length() > 0) { "所選檔案是空的" }
                if (!tmp.renameTo(dest)) {
                    dest.delete()
                    check(tmp.renameTo(dest)) { "無法寫入模型檔" }
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }
}
