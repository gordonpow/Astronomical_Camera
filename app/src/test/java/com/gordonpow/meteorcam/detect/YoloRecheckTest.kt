package com.gordonpow.meteorcam.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class YoloRecheckTest {

    /** 組一列輸出：cx,cy,w,h,obj,9 類機率（其餘為 0）。 */
    private fun row(cx: Float, cy: Float, w: Float, h: Float, obj: Float, cls: Int, p: Float): FloatArray {
        val r = FloatArray(YOLO_ROW_SIZE)
        r[0] = cx; r[1] = cy; r[2] = w; r[3] = h; r[4] = obj
        r[5 + cls] = p
        return r
    }

    private fun flat(vararg rows: FloatArray): FloatArray = rows.toList().flatMap { it.toList() }.toFloatArray()

    @Test
    fun 解碼_分數為類別機率乘objectness後開根號() {
        val boxes = decodeYolo(flat(row(100f, 50f, 40f, 20f, 0.8f, 0, 0.9f)), 1)
        assertEquals(1, boxes.size)
        val b = boxes[0]
        assertEquals(0, b.cls)
        assertEquals(sqrt(0.8f * 0.9f), b.score, 1e-6f)
        assertEquals(80f, b.x1, 1e-4f)
        assertEquals(40f, b.y1, 1e-4f)
        assertEquals(120f, b.x2, 1e-4f)
        assertEquals(60f, b.y2, 1e-4f)
    }

    @Test
    fun 解碼_objectness不超過門檻的列被丟棄() {
        val out = flat(
            row(10f, 10f, 5f, 5f, 0.25f, 0, 1f),
            row(30f, 30f, 5f, 5f, 0.2f, 0, 1f),
        )
        assertTrue(decodeYolo(out, 2).isEmpty())
    }

    @Test
    fun 解碼_joint低於0點0625被丟棄() {
        // 0.3 * 0.2 = 0.06 < 0.0625
        assertTrue(decodeYolo(flat(row(10f, 10f, 5f, 5f, 0.3f, 0, 0.2f)), 1).isEmpty())
        // 0.5 * 0.125 = 0.0625，剛好達門檻
        assertEquals(1, decodeYolo(flat(row(10f, 10f, 5f, 5f, 0.5f, 0, 0.125f)), 1).size)
    }

    @Test
    fun 解碼_類別取argmax() {
        val r = row(10f, 10f, 5f, 5f, 0.9f, 1, 0.8f)
        r[5] = 0.1f
        val b = decodeYolo(flat(r), 1).single()
        assertEquals(1, b.cls)
        assertEquals("PLANE_SATELLITE", YOLO_CLASSES[b.cls])
    }

    @Test
    fun NMS_同類別高重疊抑制低分_不同類別互不抑制() {
        val a = YoloBox(0f, 0f, 100f, 100f, 0, 0.9f)
        val b = YoloBox(5f, 5f, 105f, 105f, 0, 0.5f)
        val c = YoloBox(5f, 5f, 105f, 105f, 1, 0.4f)
        val kept = nms(listOf(b, c, a), 0.45f)
        assertEquals(listOf(a, c), kept)
    }

    @Test
    fun NMS_低重疊都保留且依分數排序() {
        val a = YoloBox(0f, 0f, 10f, 10f, 0, 0.3f)
        val b = YoloBox(50f, 50f, 60f, 60f, 0, 0.7f)
        assertEquals(listOf(b, a), nms(listOf(a, b), 0.45f))
    }

    @Test
    fun NMS_IoU剛好等於門檻不抑制() {
        // 兩個 10x10 框，重疊寬 x：IoU = 10x / (200 - 10x)；x = 3.1034 ... 改用 IoU = 1/3：x = 5 → 50/150
        val a = YoloBox(0f, 0f, 10f, 10f, 0, 0.9f)
        val b = YoloBox(5f, 0f, 15f, 10f, 0, 0.8f)
        assertEquals(2, nms(listOf(a, b), 1f / 3f).size)
        assertEquals(1, nms(listOf(a, b), 0.3f).size)
    }

    @Test
    fun 候選對應_取第一個有交集的框() {
        val far = YoloBox(500f, 500f, 600f, 600f, 0, 0.99f)
        val hit1 = YoloBox(90f, 90f, 150f, 150f, 1, 0.8f)
        val hit2 = YoloBox(95f, 95f, 140f, 140f, 0, 0.7f)
        val m = matchCandidate(listOf(far, hit1, hit2), 100f, 100f, 200f, 120f)
        assertSame(hit1, m)
    }

    @Test
    fun 候選對應_只有邊相接不算交集_沒有則回傳null() {
        val touch = YoloBox(0f, 0f, 100f, 100f, 0, 0.9f)
        assertNull(matchCandidate(listOf(touch), 100f, 0f, 200f, 100f))
        assertNull(matchCandidate(emptyList(), 0f, 0f, 1f, 1f))
        assertNotNull(matchCandidate(listOf(touch), 99f, 0f, 200f, 100f))
    }

    @Test
    fun 輸入規劃_16比9的960x540不轉置不補邊() {
        val p = planYoloInput(960, 540, 960, 544)
        assertFalse(p.transpose)
        assertFalse(p.padded)
        assertEquals(960, p.canvasW)
        assertEquals(540, p.canvasH)
    }

    @Test
    fun 輸入規劃_直式轉置() {
        val p = planYoloInput(540, 960, 960, 544)
        assertTrue(p.transpose)
        assertEquals(960, p.tw)
        assertEquals(540, p.th)
        assertFalse(p.padded)
    }

    @Test
    fun 輸入規劃_比例差太多時補邊到模型比例() {
        // 960x960 正方形：ratio 1.0，與 0.5667 差 0.43 > 0.2；不轉置（(1-1)*(…)=0）；高比例偏大 → 加寬
        val sq = planYoloInput(960, 960, 960, 544)
        assertFalse(sq.transpose)
        assertTrue(sq.padded)
        assertEquals(960, sq.canvasH)
        assertEquals(Math.round(960 / (544f / 960)), sq.canvasW)
        // 極寬 960x200：ratio 0.208，差 0.358 > 0.2；偏小 → 加高
        val wide = planYoloInput(960, 200, 960, 544)
        assertFalse(wide.transpose)
        assertEquals(960, wide.canvasW)
        assertEquals(Math.round(960 * (544f / 960)), wide.canvasH)
    }

    @Test
    fun 框換算_無轉置縮放() {
        val plan = planYoloInput(960, 540, 960, 544)
        val b = mapYoloBoxToStack(YoloBox(96f, 54.4f, 192f, 108.8f, 0, 0.5f), plan, 960, 544)
        assertEquals(96f, b.x1, 1e-3f)
        assertEquals(54f, b.y1, 1e-3f)
        assertEquals(192f, b.x2, 1e-3f)
        assertEquals(108f, b.y2, 1e-3f)
    }

    @Test
    fun 框換算_轉置後還原() {
        val plan = planYoloInput(540, 960, 960, 544) // 轉置成 960x540
        val b = mapYoloBoxToStack(YoloBox(100f, 0f, 300f, 272f, 0, 0.5f), plan, 960, 544)
        // 畫布 960x540：x 乘 1，y 乘 540/544；轉置還原後 x↔y
        assertEquals(0f, b.x1, 1e-3f)
        assertEquals(100f, b.y1, 1e-3f)
        assertEquals(272f * 540f / 544f, b.x2, 1e-3f)
        assertEquals(300f, b.y2, 1e-3f)
    }

    @Test
    fun 框換算_補邊的畫布尺度() {
        val plan = planYoloInput(960, 960, 960, 544) // 畫布 1694x960（補在右側）
        val b = mapYoloBoxToStack(YoloBox(0f, 0f, 960f, 544f, 0, 0.5f), plan, 960, 544)
        assertEquals(plan.canvasW.toFloat(), b.x2, 1e-2f)
        assertEquals(960f, b.y2, 1e-2f)
    }
}
