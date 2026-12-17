package com.gordonpow.meteorcam.ui.screens

import android.content.Context
import android.net.Uri
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.offline.clipRange
import com.gordonpow.meteorcam.ui.OrientationLock

/** 預覽範圍（毫秒）：事件前後各加 pre／post 秒，夾在 [0, 影片長度]；長度 <= 0 視為未知。 */
fun previewRangeMs(startSec: Double, endSec: Double, preSeconds: Int, postSeconds: Int, durationUs: Long): LongRange {
    val r = clipRange((startSec * 1_000_000).toLong(), (endSec * 1_000_000).toLong(), preSeconds, postSeconds, durationUs)
    return (r.first / 1000L)..(r.last / 1000L)
}

/**
 * 共用播放器：Media3 ExoPlayer 加 PlayerView（標準控制列，含全螢幕按鈕）。
 * 有範圍時只播放 [rangeStartMs, rangeEndMs] 並循環；沒有範圍時循環整支影片。
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerPane(uri: Uri, rangeStartMs: Long?, rangeEndMs: Long?, errorText: String) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var failed by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }

    DisposableEffect(uri, rangeStartMs, rangeEndMs) {
        failed = false
        val ranged = rangeStartMs != null && rangeEndMs != null
        val item = MediaItem.Builder().setUri(uri).apply {
            if (ranged) {
                setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(rangeStartMs)
                        .setEndPositionMs(rangeEndMs)
                        .build(),
                )
            }
        }.build()
        val p = ExoPlayer.Builder(context)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = true
                fullscreen = false
            }
        })
        p.setMediaItem(item)
        // 範圍長度為 0 時不循環，避免無限重播
        p.repeatMode = if (ranged && rangeEndMs <= rangeStartMs) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        p.playWhenReady = true
        p.prepare()
        player = p
        onDispose {
            player = null
            p.release()
        }
    }

    // App 進背景時暫停；回前景不自動恢復，由使用者按播放
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player?.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 播放區高度上限為螢幕高度的 55%（橫向時避免 16:9 全寬超出螢幕）；直向時 16:9 高度本來就較小，不受影響
    val maxPlayerHeight = (LocalConfiguration.current.screenHeightDp * 0.55f).dp
    BoxWithConstraints(Modifier.fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
        val playerWidth = minOf(maxWidth, maxPlayerHeight * (16f / 9f))
        Box(Modifier.width(playerWidth).aspectRatio(16f / 9f).background(Color.Black)) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                factory = { ctx -> inflatePlayerView(ctx) },
                update = { view ->
                    // 全螢幕時播放器交給全螢幕畫面
                    view.player = if (fullscreen) null else player
                    configurePlayerView(view, failed, fullscreen) { fullscreen = it }
                },
            )
            if (failed) {
                Text(errorText, color = Color.White, modifier = Modifier.align(Alignment.Center))
            }
        }
    }

    if (fullscreen) {
        FullscreenPlayerDialog(
            player = player,
            failed = failed,
            errorText = errorText,
            onFullscreenChange = { fullscreen = it },
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun FullscreenPlayerDialog(
    player: ExoPlayer?,
    failed: Boolean,
    errorText: String,
    onFullscreenChange: (Boolean) -> Unit,
) {
    // 全螢幕期間由 MainActivity 依計數鎖定方向（避免轉手機時 Activity 重建）；離開時釋放
    DisposableEffect(Unit) {
        OrientationLock.acquire()
        onDispose { OrientationLock.release() }
    }
    Dialog(
        onDismissRequest = { onFullscreenChange(false) },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        DisposableEffect(window) {
            if (window != null) {
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                val controller = WindowCompat.getInsetsController(window, view)
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {}
        }
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
            val w = constraints.maxWidth
            val h = constraints.maxHeight
            // 直向時把畫面轉 90 度，使用者橫拿手機即可正向觀看
            val rotate = h > w
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    FrameLayout(ctx).apply { addView(inflatePlayerView(ctx)) }
                },
                update = { frame ->
                    val pv = frame.getChildAt(0) as PlayerView
                    pv.layoutParams = if (rotate) {
                        FrameLayout.LayoutParams(h, w, Gravity.CENTER)
                    } else {
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                    pv.rotation = if (rotate) 90f else 0f
                    pv.player = player
                    configurePlayerView(pv, failed, true, onFullscreenChange)
                },
                // 離開全螢幕時解除綁定，避免舊 PlayerView 仍掛在播放器上
                onRelease = { frame -> (frame.getChildAt(0) as PlayerView).player = null },
            )
            if (failed) {
                Text(errorText, color = Color.White, modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun inflatePlayerView(ctx: Context): PlayerView =
    LayoutInflater.from(ctx).inflate(R.layout.media_player_view, FrameLayout(ctx), false) as PlayerView

/** 共用設定：隱藏不需要的按鈕；失敗時隱藏全螢幕按鈕，否則顯示並同步圖示。 */
@OptIn(UnstableApi::class)
private fun configurePlayerView(view: PlayerView, failed: Boolean, fullscreen: Boolean, onFullscreenChange: (Boolean) -> Unit) {
    view.setShowNextButton(false)
    view.setShowPreviousButton(false)
    view.setShowShuffleButton(false)
    view.setShowSubtitleButton(false)
    view.setFullscreenButtonClickListener(if (failed) null else PlayerView.FullscreenButtonClickListener { onFullscreenChange(it) })
    view.setFullscreenButtonState(fullscreen)
}

private const val SEEK_INCREMENT_MS = 2_000L
