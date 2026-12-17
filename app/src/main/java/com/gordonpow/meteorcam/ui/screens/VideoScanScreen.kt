package com.gordonpow.meteorcam.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.Surface
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.offline.ExportState
import com.gordonpow.meteorcam.offline.OfflineEvent
import com.gordonpow.meteorcam.offline.ScanEvent
import com.gordonpow.meteorcam.offline.ScanVideo
import com.gordonpow.meteorcam.offline.VideoStatus
import kotlinx.coroutines.flow.first
import java.util.Locale

/** 「影片」分頁：選擇影片、依序偵測、勾選候選事件並匯出成片段。 */
@Composable
fun VideoScanScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as MeteorApp
    val controller = app.videoScan
    val state by controller.state.collectAsState()
    val engineStatus by app.engine.status.collectAsState()
    val live = engineStatus.mode == EngineMode.DETECTING || engineStatus.mode == EngineMode.RECONNECTING
    val busy = state.analyzing || state.exporting

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) controller.addAndScan(uris)
    }

    val view = LocalView.current
    DisposableEffect(busy) {
        view.keepScreenOn = busy
        onDispose { view.keepScreenOn = false }
    }

    val checkedCount = state.videos.sumOf { v ->
        v.events.count { it.checked && it.export != ExportState.DONE }
    }

    var previewKey by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    val previewVideo = previewKey?.let { k -> state.videos.firstOrNull { it.key == k.first } }
    val previewEvent = previewKey?.let { k -> previewVideo?.events?.firstOrNull { it.event.id == k.second } }
    if (previewVideo != null && previewEvent != null) {
        EventPreviewDialog(
            video = previewVideo,
            ev = previewEvent,
            onToggle = { controller.toggle(previewEvent.videoKey, previewEvent.event.id) },
            onDismiss = { previewKey = null },
        )
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { picker.launch(arrayOf("video/*")) },
                        enabled = !busy && !live,
                    ) { Text(stringResource(R.string.video_pick)) }
                    if (busy) {
                        OutlinedButton(onClick = { controller.cancel() }) { Text(stringResource(R.string.video_cancel)) }
                    } else if (state.videos.isNotEmpty()) {
                        OutlinedButton(onClick = { controller.clear() }) { Text(stringResource(R.string.video_clear)) }
                    }
                }
                if (live) {
                    Text(stringResource(R.string.video_blocked), color = MaterialTheme.colorScheme.error)
                }
                state.note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.videos.any { it.events.isNotEmpty() }) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { controller.exportChecked() },
                            enabled = !busy && !live && checkedCount > 0,
                        ) { Text(stringResource(R.string.video_export, checkedCount)) }
                        TextButton(onClick = { controller.setAll(true) }, enabled = !state.exporting) {
                            Text(stringResource(R.string.video_select_all))
                        }
                        TextButton(onClick = { controller.setAll(false) }, enabled = !state.exporting) {
                            Text(stringResource(R.string.video_select_none))
                        }
                    }
                }
                if (state.exporting) {
                    Text(stringResource(R.string.video_exporting, state.exportIndex, state.exportTotal))
                    LinearProgressIndicator(
                        progress = {
                            if (state.exportTotal > 0) (state.exportIndex - 1).coerceAtLeast(0).toFloat() / state.exportTotal
                            else 0f
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        for (video in state.videos) {
            item(key = "v${video.key}") { VideoHeader(video) }
            if (video.status == VideoStatus.DONE && video.events.isEmpty()) {
                item(key = "v${video.key}-empty") { Text(stringResource(R.string.video_no_candidates)) }
            }
            items(video.events, key = { "e${it.videoKey}-${it.event.id}" }) { ev ->
                EventRow(
                    ev,
                    onToggle = { controller.toggle(ev.videoKey, ev.event.id) },
                    onPreview = { previewKey = ev.videoKey to ev.event.id },
                )
            }
        }
    }
}

@Composable
private fun EventPreviewDialog(video: ScanVideo, ev: ScanEvent, onToggle: () -> Unit, onDismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext as MeteorApp
    val settings by produceState<com.gordonpow.meteorcam.settings.AppSettings?>(null) {
        value = app.settingsRepository.settings.first()
    }
    val s = settings
    val e = ev.event
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp), shape = MaterialTheme.shapes.medium) {
            // 橫向時內容可能超出螢幕高度，允許捲動以保持控制列可見
            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                Text(stringResource(R.string.video_preview_title), style = MaterialTheme.typography.titleSmall)
                if (s != null) {
                    val range = remember(video.key, e.id, s.preSeconds, s.postSeconds) {
                        previewRangeMs(e.startSec, e.endSec, s.preSeconds, s.postSeconds, video.report?.durationUs ?: 0L)
                    }
                    VideoPlayerPane(video.uri, range.first, range.last, stringResource(R.string.video_preview_error))
                }
                Text(
                    stringResource(R.string.video_event_line, formatTime(e.startSec), e.durationMs),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    when {
                        e.mlScore == null -> stringResource(R.string.video_ai_unjudged)
                        e.accepted == true -> stringResource(R.string.video_ai_meteor, e.mlScore)
                        else -> stringResource(R.string.video_ai_rejected, e.mlScore)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = ev.checked,
                        onCheckedChange = { onToggle() },
                        enabled = ev.export != ExportState.DONE && ev.export != ExportState.EXPORTING,
                    )
                    Text(stringResource(R.string.video_preview_select), Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.video_preview_close)) }
                }
            }
        }
    }
}

@Composable
private fun VideoHeader(video: ScanVideo) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(video.name, style = MaterialTheme.typography.titleSmall)
            val statusText = when (video.status) {
                VideoStatus.WAITING -> stringResource(R.string.video_status_waiting)
                VideoStatus.ANALYZING -> stringResource(R.string.video_status_analyzing, (video.progress * 100).toInt())
                VideoStatus.DONE -> {
                    val meteors = video.events.count { it.event.accepted == true && it.event.mlScore != null }
                    // 清單只列 AI 判為流星的事件；候選數取分析報告的總數，讓使用者知道被濾掉幾個
                    stringResource(R.string.video_status_done, video.report?.candidateCount ?: video.events.size, meteors)
                }
                VideoStatus.FAILED -> stringResource(R.string.video_status_failed, video.error ?: "")
                VideoStatus.CANCELLED -> stringResource(R.string.video_status_cancelled)
            }
            Text(
                statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (video.status == VideoStatus.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
            )
            if (video.status == VideoStatus.ANALYZING) {
                LinearProgressIndicator(progress = { video.progress }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun EventRow(ev: ScanEvent, onToggle: () -> Unit, onPreview: () -> Unit) {
    val e = ev.event
    val thumb = remember(ev.videoKey, e.id) { previewBitmap(e) }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(64.dp).background(Color.Black).clickable(onClick = onPreview)) {
            thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
        }
        Column(Modifier.weight(1f).clickable(onClick = onPreview)) {
            Text(
                stringResource(R.string.video_event_line, formatTime(e.startSec), e.durationMs),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                when {
                    e.mlScore == null -> stringResource(R.string.video_ai_unjudged)
                    e.accepted == true -> stringResource(R.string.video_ai_meteor, e.mlScore)
                    else -> stringResource(R.string.video_ai_rejected, e.mlScore)
                },
                style = MaterialTheme.typography.bodySmall,
            )
            when (ev.export) {
                ExportState.DONE -> Text(
                    stringResource(if (ev.audioDropped) R.string.video_exported_silent else R.string.video_exported),
                    style = MaterialTheme.typography.bodySmall,
                )
                ExportState.EXPORTING -> Text(
                    stringResource(R.string.video_exporting_item), style = MaterialTheme.typography.bodySmall,
                )
                ExportState.FAILED -> Text(
                    stringResource(R.string.video_export_failed, ev.error ?: ""),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
                ExportState.NONE -> Unit
            }
        }
        Checkbox(
            checked = ev.checked,
            onCheckedChange = { onToggle() },
            enabled = ev.export != ExportState.DONE && ev.export != ExportState.EXPORTING,
        )
    }
}

/** 224x224 灰階位元組轉成點陣圖；沒有資料或大小不符回傳 null。 */
private fun previewBitmap(e: OfflineEvent): Bitmap? {
    val gray = e.preview ?: return null
    val side = kotlin.math.sqrt(gray.size.toDouble()).toInt()
    if (side <= 0 || side * side != gray.size) return null
    val pixels = IntArray(gray.size) {
        val v = gray[it].toInt() and 0xFF
        (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
    return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
}

private fun formatTime(sec: Double): String {
    val total = (sec * 100).toLong()
    val m = total / 6000
    val s = (total / 100) % 60
    val cs = total % 100
    return String.format(Locale.US, "%02d:%02d.%02d", m, s, cs)
}
