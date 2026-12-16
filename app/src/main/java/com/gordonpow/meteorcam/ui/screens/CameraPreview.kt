package com.gordonpow.meteorcam.ui.screens

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.camera.PreviewTextureInfo
import com.gordonpow.meteorcam.engine.OverlayFrame
import com.gordonpow.meteorcam.engine.PreviewFrame
import kotlin.math.cos
import kotlin.math.sin

/**
 * TextureView 的變換矩陣（3×3，列優先，與 [Matrix.setValues] 的順序相同）。
 *
 * TextureView 預設把緩衝（[bufW]×[bufH]，感光元件方向）拉伸填滿整個視圖（[viewW]×[viewH]）。
 * 這個矩陣先還原成不變形的緩衝座標，順時針旋轉 [rotationDegrees]（90 的倍數），
 * 再等比例縮放置中（fit-center）。任何輸入無效時回傳單位矩陣。
 */
internal fun previewTransform(
    viewW: Float,
    viewH: Float,
    bufW: Float,
    bufH: Float,
    rotationDegrees: Int,
): FloatArray {
    val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    if (viewW <= 0f || viewH <= 0f || bufW <= 0f || bufH <= 0f) return identity
    val s = fitScale(viewW, viewH, bufW, bufH, rotationDegrees)
    if (s <= 0f) return identity
    val rad = Math.toRadians(((rotationDegrees % 360) + 360) % 360.0)
    // 90 的倍數時 cos／sin 取精確值，避免浮點誤差
    val c = Math.round(cos(rad)).toFloat()
    val sn = Math.round(sin(rad)).toFloat()
    val kx = bufW / viewW
    val ky = bufH / viewH
    val tx = viewW / 2f - s * c * bufW / 2f + s * sn * bufH / 2f
    val ty = viewH / 2f - s * sn * bufW / 2f - s * c * bufH / 2f
    return floatArrayOf(
        s * c * kx, -s * sn * ky, tx,
        s * sn * kx, s * c * ky, ty,
        0f, 0f, 1f,
    )
}

/**
 * 預覽區：彩色預覽（TextureView）可用時顯示彩色，否則退回灰階 [PreviewPane]。
 * 偵測中退回灰階時顯示提示。
 */
@Composable
fun PreviewArea(
    frame: PreviewFrame?,
    overlay: OverlayFrame?,
    textureInfo: PreviewTextureInfo?,
    colorPreview: Boolean,
    detecting: Boolean,
    rotationDegrees: Int,
    onAttached: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (colorPreview && textureInfo != null) {
        CameraPreview(textureInfo, overlay, rotationDegrees, onAttached, modifier)
    } else {
        Box(modifier) {
            PreviewPane(frame, rotationDegrees, Modifier.fillMaxSize())
            if (detecting) {
                Text(
                    stringResource(R.string.pro_gray_only_detecting),
                    color = Color(0xFFB08A8A),
                    modifier = Modifier.align(Alignment.TopCenter).padding(8.dp),
                )
            }
        }
    }
}

/** TextureView 目前要顯示的內容，供監聽器與更新區塊共用。 */
private class PreviewState {
    var info: PreviewTextureInfo? = null
    var rotation: Int = 0
}

private fun TextureView.applyState(state: PreviewState) {
    val info = state.info ?: return
    if (surfaceTexture !== info.texture) setSurfaceTexture(info.texture)
    // 掛上 TextureView 後可能被改回視圖大小，所以每次都重設
    info.texture.setDefaultBufferSize(info.width, info.height)
    // 相機服務已依感光元件方向替預覽緩衝設定轉向（SurfaceTexture 的 transform），
    // TextureView 顯示的內容已轉到裝置自然方向，所以這裡只補償顯示旋轉，
    // 緩衝寬高也要依感光元件方向對調（2026-12-16 實機發現畫面被轉了兩次）。
    val sensor = info.sensorOrientation
    val swapped = sensor % 180 != 0
    val bufW = if (swapped) info.height else info.width
    val bufH = if (swapped) info.width else info.height
    val extraRotation = ((state.rotation - sensor) % 360 + 360) % 360
    val m = Matrix()
    m.setValues(
        previewTransform(width.toFloat(), height.toFloat(), bufW.toFloat(), bufH.toFloat(), extraRotation),
    )
    setTransform(m)
}

/** 彩色預覽：TextureView 使用控制器擁有的 SurfaceTexture，加上線段疊圖。 */
@Composable
fun CameraPreview(
    info: PreviewTextureInfo,
    overlay: OverlayFrame?,
    rotationDegrees: Int,
    onAttached: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = remember { PreviewState() }
    state.info = info
    state.rotation = rotationDegrees

    DisposableEffect(Unit) { onDispose { onAttached(false) } }

    Box(modifier.background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                            applyState(state)
                            onAttached(true)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                            applyState(state)
                        }

                        // SurfaceTexture 由控制器擁有，不可被 TextureView 釋放
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = false

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                    // 掛到視窗前先交出 SurfaceTexture，避免 TextureView 自己建立一個
                    setSurfaceTexture(info.texture)
                    info.texture.setDefaultBufferSize(info.width, info.height)
                    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(v: View) {
                            onAttached(true)
                        }

                        override fun onViewDetachedFromWindow(v: View) {
                            onAttached(false)
                        }
                    })
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyState(state) }
                }
            },
            update = { it.applyState(state) },
        )
        if (overlay != null && overlay.segments.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                val bw = info.width.toFloat()
                val bh = info.height.toFloat()
                val scale = fitScale(size.width, size.height, bw, bh, rotationDegrees)
                if (scale <= 0f || overlay.analysisWidth <= 0 || overlay.analysisHeight <= 0) return@Canvas
                val dw = bw * scale
                val dh = bh * scale
                val ox = (size.width - dw) / 2f
                val oy = (size.height - dh) / 2f
                val sx = dw / overlay.analysisWidth
                val sy = dh / overlay.analysisHeight
                withTransform({ rotate(rotationDegrees.toFloat(), center) }) {
                    for (s in overlay.segments) {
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
