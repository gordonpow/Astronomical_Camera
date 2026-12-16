package com.gordonpow.meteorcam.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.engine.PreviewFrame
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 影像旋轉 [rotationDegrees]（90 的倍數）後要放進 [boxW]×[boxH] 的等比例縮放倍率。
 * 90／270 度時影像寬高對調。
 */
internal fun fitScale(boxW: Float, boxH: Float, bmpW: Float, bmpH: Float, rotationDegrees: Int): Float {
    val swapped = rotationDegrees % 180 != 0
    val w = if (swapped) bmpH else bmpW
    val h = if (swapped) bmpW else bmpH
    if (w <= 0f || h <= 0f) return 0f
    return min(boxW / w, boxH / h)
}

/**
 * 預覽影像（等比例置中）與線段疊圖；沒有影格時顯示提示文字。
 * 影像為感光元件方向，[rotationDegrees] 為順時針需旋轉的角度，影像與疊圖一起以中心旋轉。
 */
@Composable
fun PreviewPane(frame: PreviewFrame?, rotationDegrees: Int, modifier: Modifier = Modifier) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        if (frame == null) {
            Text(stringResource(R.string.preview_placeholder), color = Color(0xFF8A5A5A))
        } else {
            val image = remember(frame) { frame.bitmap.asImageBitmap() }
            Canvas(Modifier.fillMaxSize()) {
                val bw = frame.bitmap.width.toFloat()
                val bh = frame.bitmap.height.toFloat()
                val scale = fitScale(size.width, size.height, bw, bh, rotationDegrees)
                val dw = bw * scale
                val dh = bh * scale
                val ox = (size.width - dw) / 2f
                val oy = (size.height - dh) / 2f
                withTransform({ rotate(rotationDegrees.toFloat(), center) }) {
                    drawImage(
                        image,
                        dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()),
                        dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
                    )
                    // 線段座標為分析影像像素，換算到實際繪製範圍
                    val sx = dw / frame.analysisWidth
                    val sy = dh / frame.analysisHeight
                    for (s in frame.segments) {
                        drawLine(
                            Color(0xFFFF5252),
                            Offset(ox + s.x1 * sx, oy + s.y1 * sy),
                            Offset(ox + s.x2 * sx, oy + s.y2 * sy),
                            strokeWidth = 3f,
                        )
                    }
                }
            }
        }
    }
}
