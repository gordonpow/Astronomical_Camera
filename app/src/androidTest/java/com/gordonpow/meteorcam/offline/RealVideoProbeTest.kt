package com.gordonpow.meteorcam.offline

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gordonpow.meteorcam.detect.TrackerOutput
import com.gordonpow.meteorcam.settings.AppSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import java.io.File
import java.util.Locale

/**
 * 診斷用：把 `/sdcard/Download/MeteorTest/` 的影片複製到 `外部檔案目錄/meteor-test/` 後分析，把每張畫面的線段與追蹤輸出寫進 logcat
 * （tag `MeteorProbe`）。資料夾不存在或沒有影片時略過。
 */
@RunWith(AndroidJUnit4::class)
class RealVideoProbeTest {

    @Test
    fun probe_real_videos() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.getExternalFilesDir(null), "meteor-test")
        dir.mkdirs()
        // 用 shell 權限從 /sdcard/Download/MeteorTest/ 複製影片（安裝測試時外部檔案目錄會被清掉）
        val ua = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(cmd: String): String =
            android.os.ParcelFileDescriptor.AutoCloseInputStream(ua.executeShellCommand(cmd))
                .bufferedReader().use { it.readText() }
        val src = "/sdcard/Download/MeteorTest"
        for (name in shell("ls $src").lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            shell("cp $src/$name ${dir.absolutePath}/$name")
        }
        Log.i(TAG, "copied: ${dir.list()?.joinToString()}")
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        assumeTrue("沒有測試影片", files.isNotEmpty())
        OpenCVLoader.initLocal()
        val analyzer = OfflineAnalyzer(ctx)
        for (f in files) {
            Log.i(TAG, "=== ${f.name}")
            var dumped = 0
            val report = runBlocking {
                analyzer.analyze(Uri.fromFile(f), AppSettings(), onProgress = {}) { r, outs ->
                    val segs = r.segments
                    val flag = when { r.globalChange -> "G"; r.warmingUp -> "W"; else -> "" }
                    if (dumped < 3 && (r.globalChange || (!r.warmingUp && dumped == 0))) {
                        val base = File(dir, "dump_${f.nameWithoutExtension}_${dumped}_$flag")
                        org.opencv.imgcodecs.Imgcodecs.imwrite("${base}_gray.png", r.gray)
                        val d = org.opencv.core.Mat()
                        org.opencv.core.Core.multiply(r.diff, org.opencv.core.Scalar(8.0), d)
                        org.opencv.imgcodecs.Imgcodecs.imwrite("${base}_diffx8.png", d)
                        d.release()
                        val mm = org.opencv.core.Core.minMaxLoc(r.diff)
                        val mean = org.opencv.core.Core.mean(r.diff).`val`[0]
                        Log.i(TAG, "dump ${base.name} diffMean=$mean diffMax=${mm.maxVal} size=${r.gray.cols()}x${r.gray.rows()}")
                        dumped++
                    }
                    if (segs.isEmpty() && outs.isEmpty() && flag.isEmpty()) return@analyze
                    val ts = r.timestampNs
                    val t = String.format(Locale.US, "%.2f", ts / 1e9)
                    val sg = segs.joinToString(" ") {
                        String.format(Locale.US, "(%.0f,%.0f-%.0f,%.0f L%.0f p%d)", it.x1, it.y1, it.x2, it.y2, it.length, it.peakBrightness)
                    }
                    val ot = outs.joinToString(" ") {
                        when (it) {
                            is TrackerOutput.Started -> "S${it.id}"
                            is TrackerOutput.Updated -> "U${it.id}"
                            is TrackerOutput.Rejected -> "R${it.id}:${it.reason}"
                            is TrackerOutput.Candidate -> "C${it.event.id}:${it.event.frameCount}f"
                        }
                    }
                    Log.i(TAG, "t=$t $flag segs=$sg out=$ot")
                }
            }
            Log.i(TAG, "report frames=${report.framesProcessed} fps=${report.videoFps} cand=${report.candidateCount} err=${report.error}")
            for (e in report.events) {
                Log.i(TAG, "  ev start=${e.startSec} dur=${e.durationMs} frames=${e.frameCount} accepted=${e.accepted} " +
                    "score=${e.mlScore?.let { String.format(Locale.US, "%.3f", it) } ?: "-"} " +
                    "ai=${aiText(e)} reason=${e.rejectReason}")
            }
        }
        shell("mkdir -p /sdcard/Download/MeteorDump")
        dir.listFiles()?.filter { it.name.startsWith("dump_") }?.forEach {
            shell("cp ${it.absolutePath} /sdcard/Download/MeteorDump/${it.name}")
        }
    }

    /** 候選事件的 AI 判斷文字；被追蹤器否決的事件沒有判斷。 */
    private fun aiText(e: OfflineEvent): String = when {
        e.accepted == null -> "-"
        e.mlScore == null -> "UNJUDGED"
        e.accepted -> "METEOR"
        else -> "REJECTED"
    }

    private companion object {
        const val TAG = "MeteorProbe"
    }
}
