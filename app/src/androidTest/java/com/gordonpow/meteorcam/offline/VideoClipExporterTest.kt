package com.gordonpow.meteorcam.offline

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gordonpow.meteorcam.clips.parseClipMetadata
import com.gordonpow.meteorcam.settings.AppSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import java.io.File

/** 合成影片 → 分析 → 匯出第一個候選事件，驗證輸出的 MP4 與 JSON；結束時刪除產生的檔案。 */
@RunWith(AndroidJUnit4::class)
class VideoClipExporterTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        OpenCVLoader.initLocal()
    }

    @Test
    fun export_first_candidate() = runBlocking {
        val file = SyntheticVideoGenerator.generate(ctx).getOrThrow()
        var outcome: ExportOutcome? = null
        try {
            val settings = AppSettings()
            val report = OfflineAnalyzer(ctx).analyze(file.toUri(), settings, onProgress = {})
            assertEquals(null, report.error)
            val event = report.events.first { it.accepted != null }
            val name = "synthetic_meteor.mp4"
            outcome = VideoClipExporter(ctx).export(file.toUri(), name, event, report, settings, "test").getOrThrow()

            val s = settings.validated()
            val range = clipRange(
                (event.startSec * 1e6).toLong(), (event.endSec * 1e6).toLong(),
                s.preSeconds, s.postSeconds, report.durationUs,
            )
            val rangeLenUs = range.last - range.first

            val ex = MediaExtractor()
            try {
                ex.setDataSource(ctx, outcome.videoUri, null)
                var found = false
                var durationUs = 0L
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        found = true
                        durationUs = f.getLong(MediaFormat.KEY_DURATION)
                    }
                }
                assertTrue("輸出檔沒有影片軌", found)
                assertTrue("時長應大於 0", durationUs > 0)
                assertTrue("時長過長：$durationUs", durationUs <= rangeLenUs + 1_100_000L)
                val truncated = range.last >= report.durationUs - 100_000L
                if (!truncated) assertTrue("時長過短：$durationUs", durationUs >= rangeLenUs - 100_000L)
            } finally {
                ex.release()
            }

            val jsonUri = outcome.jsonUri
            assertNotNull("沒有寫出 JSON", jsonUri)
            val json = ctx.contentResolver.openInputStream(jsonUri!!)!!.use { it.readBytes().toString(Charsets.UTF_8) }
            val meta = parseClipMetadata(json)
            assertNotNull("JSON 無法解析", meta)
            meta!!
            assertEquals(name, meta.source?.file)
            assertEquals(outcome.fileName, meta.file)
            assertEquals(1, meta.events.size)
        } finally {
            outcome?.let {
                runCatching { ctx.contentResolver.delete(it.videoUri, null, null) }
                it.jsonUri?.let { j -> runCatching { ctx.contentResolver.delete(j, null, null) } }
            }
            file.delete()
        }
    }

    @Test
    fun analyze_non_video_reports_error() = runBlocking {
        val f = File(ctx.cacheDir, "not_a_video.txt")
        try {
            f.writeText("這不是影片")
            val report = OfflineAnalyzer(ctx).analyze(f.toUri(), AppSettings(), onProgress = {})
            assertTrue(report.error != null)
        } finally {
            f.delete()
        }
    }
}
