package com.gordonpow.meteorcam.ui.screens

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.offline.clipRange
import kotlinx.coroutines.delay

/** 預覽範圍（毫秒）：事件前後各加 pre／post 秒，夾在 [0, 影片長度]；長度 <= 0 視為未知。 */
fun previewRangeMs(startSec: Double, endSec: Double, preSeconds: Int, postSeconds: Int, durationUs: Long): LongRange {
    val r = clipRange((startSec * 1_000_000).toLong(), (endSec * 1_000_000).toLong(), preSeconds, postSeconds, durationUs)
    return (r.first / 1000L)..(r.last / 1000L)
}

/** 播放位置到達範圍結尾時需要跳回範圍開頭。 */
fun shouldLoopBack(positionMs: Long, rangeEndMs: Long): Boolean = positionMs >= rangeEndMs

/** 位置換算成相對於範圍起點的時間（毫秒，不小於 0）。 */
fun relativeToRange(positionMs: Long, rangeStartMs: Long): Long = (positionMs - rangeStartMs).coerceAtLeast(0L)

/**
 * 共用播放器：VideoView 加自繪控制列（播放／暫停、進度條、時間）。
 * 有範圍時只播放 [rangeStartMs, rangeEndMs] 並循環；沒有範圍時循環整支影片。
 */
@Composable
fun VideoPlayerPane(uri: Uri, rangeStartMs: Long?, rangeEndMs: Long?, errorText: String) {
    val ranged = rangeStartMs != null && rangeEndMs != null
    val rStart = if (ranged) rangeStartMs!! else 0L
    var videoView by remember { mutableStateOf<VideoView?>(null) }
    var playing by remember { mutableStateOf(true) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableFloatStateOf(rStart.toFloat()) }
    var dragging by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    // 每 250 ms 從播放器更新進度與播放狀態；拖動中不覆寫；到範圍結尾就跳回開頭
    LaunchedEffect(videoView) {
        while (true) {
            delay(PROGRESS_INTERVAL_MS)
            val v = videoView ?: continue
            var pos = v.currentPosition.toLong()
            if (ranged && v.isPlaying && !dragging && shouldLoopBack(pos, rangeEndMs!!)) {
                v.seekTo(rStart.toInt())
                pos = rStart
            }
            if (!dragging) positionMs = pos.toFloat()
            playing = v.isPlaying
        }
    }
    DisposableEffect(videoView) {
        val v = videoView
        onDispose { v?.stopPlayback() }
    }

    val lo = rStart.toFloat()
    val hi = if (ranged) maxOf(rangeEndMs!!, rStart + 1L).toFloat() else durationMs.coerceAtLeast(1L).toFloat()
    val totalMs = if (ranged) (rangeEndMs!! - rStart).coerceAtLeast(0L) else durationMs

    Column {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                factory = { ctx ->
                    VideoView(ctx).apply {
                        setOnPreparedListener { mp ->
                            mp.isLooping = !ranged
                            durationMs = mp.duration.toLong()
                            if (ranged) seekTo(rStart.toInt())
                            start()
                            playing = true
                        }
                        setOnCompletionListener {
                            if (ranged) {
                                seekTo(rStart.toInt())
                                start()
                            }
                        }
                        setOnErrorListener { _, _, _ ->
                            failed = true
                            true
                        }
                        setVideoURI(uri)
                        videoView = this
                    }
                },
            )
            if (failed) {
                Text(errorText, color = Color.White, modifier = Modifier.align(Alignment.Center))
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                val v = videoView ?: return@TextButton
                if (v.isPlaying) {
                    v.pause()
                    playing = false
                } else {
                    v.start()
                    playing = true
                }
            }) {
                Text(stringResource(if (playing) R.string.clips_player_pause else R.string.clips_player_play))
            }
            Slider(
                value = positionMs.coerceIn(lo, hi),
                onValueChange = {
                    dragging = true
                    positionMs = it
                },
                onValueChangeFinished = {
                    videoView?.seekTo(positionMs.toInt())
                    dragging = false
                },
                valueRange = lo..hi,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${formatPlayerTime(relativeToRange(positionMs.toLong(), rStart))} / ${formatPlayerTime(totalMs)}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private const val PROGRESS_INTERVAL_MS = 250L
