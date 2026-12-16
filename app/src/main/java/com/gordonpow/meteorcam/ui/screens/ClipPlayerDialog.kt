package com.gordonpow.meteorcam.ui.screens

import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.clips.ClipItem
import com.gordonpow.meteorcam.clips.aiResultOf
import kotlinx.coroutines.delay
import java.util.Locale

/** 播放進度的時間文字：`m:ss`（負值視為 0）。 */
fun formatPlayerTime(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1000L)
    return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
}

/**
 * 片段預覽對話框：全寬、循環播放；自繪控制列（播放／暫停、進度條可拖動、時間），
 * 下方顯示檔名、AI 判斷與來源，並提供「以其他 APP 開啟」與「關閉」。
 */
@Composable
fun ClipPlayerDialog(item: ClipItem, onOpenExternal: () -> Unit, onDismiss: () -> Unit) {
    var videoView by remember { mutableStateOf<VideoView?>(null) }
    var playing by remember { mutableStateOf(true) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    // 每 250 ms 從播放器更新進度與播放狀態；拖動中不覆寫
    LaunchedEffect(videoView) {
        while (true) {
            delay(PROGRESS_INTERVAL_MS)
            val v = videoView ?: continue
            if (!dragging) positionMs = v.currentPosition.toFloat()
            playing = v.isPlaying
        }
    }
    DisposableEffect(videoView) {
        val v = videoView
        onDispose { v?.stopPlayback() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp), shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(12.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                setOnPreparedListener { mp ->
                                    mp.isLooping = true
                                    durationMs = mp.duration.toLong()
                                    start()
                                    playing = true
                                }
                                setOnErrorListener { _, _, _ ->
                                    failed = true
                                    true
                                }
                                setVideoURI(item.uri)
                                videoView = this
                            }
                        },
                    )
                    if (failed) {
                        Text(
                            stringResource(R.string.clips_player_error),
                            color = Color.White,
                            modifier = Modifier.align(Alignment.Center),
                        )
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
                        value = positionMs.coerceIn(0f, durationMs.coerceAtLeast(1L).toFloat()),
                        onValueChange = {
                            dragging = true
                            positionMs = it
                        },
                        onValueChangeFinished = {
                            videoView?.seekTo(positionMs.toInt())
                            dragging = false
                        },
                        valueRange = 0f..durationMs.coerceAtLeast(1L).toFloat(),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${formatPlayerTime(positionMs.toLong())} / ${formatPlayerTime(durationMs)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val ai = aiResultOf(item.metadata)
                Text(item.fileName, style = MaterialTheme.typography.bodyMedium)
                Text(aiVerdictText(ai), style = MaterialTheme.typography.bodySmall)
                item.metadata?.source?.let {
                    Text(stringResource(R.string.clips_source, it.file), style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onOpenExternal) { Text(stringResource(R.string.clips_open_external)) }
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.clips_player_close)) }
                }
            }
        }
    }
}

private const val PROGRESS_INTERVAL_MS = 250L
