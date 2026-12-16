package com.gordonpow.meteorcam.training

import org.junit.Assert.assertEquals
import org.junit.Test

class LabelsCsvTest {
    private fun meta(id: String, score: Float?, accepted: Boolean, label: SampleLabel) = SampleMeta(
        id = id,
        timestamp = "2026-12-15T01:02:03.004+08:00",
        epochMillis = 0L,
        mlScore = score,
        accepted = accepted,
        label = label,
        durationMs = 100,
        frameCount = 3,
    )

    @Test
    fun 空清單只有標頭() {
        assertEquals("id,label,ml_score,accepted,timestamp\n", buildLabelsCsv(emptyList()))
    }

    @Test
    fun 無分數時欄位為空() {
        val csv = buildLabelsCsv(listOf(meta("a_1", null, false, SampleLabel.UNLABELED)))
        assertEquals(
            "id,label,ml_score,accepted,timestamp\n" +
                "a_1,unlabeled,,false,2026-12-15T01:02:03.004+08:00\n",
            csv,
        )
    }

    @Test
    fun 標籤字串與分數() {
        val csv = buildLabelsCsv(
            listOf(
                meta("a_1", 0.75f, true, SampleLabel.METEOR),
                meta("a_2", 0.25f, false, SampleLabel.NOT_METEOR),
            ),
        )
        val lines = csv.trim().split("\n")
        assertEquals("a_1,meteor,0.75,true,2026-12-15T01:02:03.004+08:00", lines[1])
        assertEquals("a_2,not_meteor,0.25,false,2026-12-15T01:02:03.004+08:00", lines[2])
    }
}
