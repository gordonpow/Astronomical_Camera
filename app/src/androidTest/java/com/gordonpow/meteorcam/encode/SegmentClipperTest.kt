package com.gordonpow.meteorcam.encode

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gordonpow.meteorcam.offline.SyntheticVideoGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

/**
 * 用合成影片的前 6 秒樣本（30 fps、每秒一個關鍵影格）寫成 2 秒一段的分段檔，
 * 對 [1.5 s, 4.5 s]（跨 3 段）剪輯，讀回檢查樣本 pts 嚴格遞增、時長合理；結束時刪除產生的檔案。
 */
@RunWith(AndroidJUnit4::class)
class SegmentClipperTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private class Source(val format: MediaFormat, val samples: List<EncodedSample>)

    /** 讀出 [file] 前 [maxUs] 微秒的樣本，pts 加上 [offsetUs]（模擬相機時間軸不從 0 開始）。 */
    private fun readSamples(file: File, maxUs: Long, offsetUs: Long): Source {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.path)
            var track = -1
            for (i in 0 until ex.trackCount) {
                if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")) track = i
            }
            check(track >= 0)
            val format = ex.getTrackFormat(track)
            ex.selectTrack(track)
            val out = ArrayList<EncodedSample>()
            val buf = ByteBuffer.allocate(2 shl 20)
            while (true) {
                val t = ex.sampleTime
                if (t < 0 || t >= maxUs) break
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                val data = ByteArray(n)
                buf.position(0)
                buf.get(data, 0, n)
                out.add(EncodedSample(t + offsetUs, ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0, data))
                ex.advance()
            }
            return Source(format, out)
        } finally {
            ex.release()
        }
    }

    @Test
    fun clip_across_segments() = runBlocking {
        val video = SyntheticVideoGenerator.generate(ctx).getOrThrow()
        val offsetUs = 10_000_000L
        val src = readSamples(video, 6_000_000L, offsetUs)
        val dir = File(ctx.cacheDir, "segment_clipper_test")
        val recorder = SegmentRecorder(dir, 2_000_000L, 0) { src.format }
        var saved: SavedClip? = null
        try {
            for (s in src.samples) recorder.onSample(s, 0)
            recorder.finish()
            val segs = recorder.completed
            assertEquals("分段數", 3, segs.size)
            assertTrue("分段索引連續", segs.map { it.index } == listOf(0, 1, 2))

            val startUs = offsetUs + 1_500_000L
            val endUs = offsetUs + 4_500_000L
            val result = SegmentClipper(ctx).clip(
                segs, startUs, endUs, 0,
                startEpochMillis = { 1_700_000_000_000L + it / 1000L },
            ) { name, durationMs, firstPtsUs ->
                ClipMetadata(
                    file = name,
                    startTime = formatIsoTime(1_700_000_000_000L),
                    durationMs = durationMs,
                    events = emptyList(),
                    camera = CameraMeta(0, 0, false, 1280, 720, 30, 0),
                    appVersion = "test",
                ).also { assertTrue(firstPtsUs <= startUs) }
            }
            saved = result.getOrThrow()

            val ex = MediaExtractor()
            try {
                ex.setDataSource(ctx, saved.videoUri, null)
                ex.selectTrack(0)
                val times = ArrayList<Long>()
                while (ex.sampleTime >= 0) {
                    times.add(ex.sampleTime)
                    ex.advance()
                }
                assertTrue("樣本數太少：${times.size}", times.size > 60)
                for (i in 1 until times.size) {
                    assertTrue("pts 必須嚴格遞增：${times[i - 1]} → ${times[i]}", times[i] > times[i - 1])
                }
                val durationUs = times.last() - times.first()
                assertTrue("時長 $durationUs 應在 3.0～4.6 秒", durationUs in 3_000_000L..4_600_000L)
                // 跨段處不可有時間跳動：相鄰樣本間隔都接近一格
                for (i in 1 until times.size) {
                    assertTrue("相鄰樣本間隔過大：${times[i] - times[i - 1]}", times[i] - times[i - 1] < 100_000L)
                }
            } finally {
                ex.release()
            }
        } finally {
            recorder.release()
            video.delete()
            saved?.let {
                ctx.contentResolver.delete(it.videoUri, null, null)
                it.jsonUri?.let { j -> ctx.contentResolver.delete(j, null, null) }
            }
        }
    }
}
