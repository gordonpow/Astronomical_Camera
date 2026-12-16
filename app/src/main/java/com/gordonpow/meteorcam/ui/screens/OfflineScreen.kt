package com.gordonpow.meteorcam.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.offline.OfflineAnalyzer
import com.gordonpow.meteorcam.offline.OfflineEvent
import com.gordonpow.meteorcam.offline.OfflineReport
import com.gordonpow.meteorcam.offline.SyntheticVideoGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 離線測試畫面：選影片或產生合成影片，跑偵測流程並顯示事件清單與效能。 */
@Composable
fun OfflineScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as MeteorApp
    val status by app.engine.status.collectAsState()
    val blocked = status.mode == EngineMode.DETECTING || status.mode == EngineMode.RECONNECTING
    val scope = rememberCoroutineScope()

    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var phase by remember { mutableStateOf<Int?>(null) }
    var report by remember { mutableStateOf<OfflineReport?>(null) }
    var note by remember { mutableStateOf<Int?>(null) }
    val running = job != null

    fun start(synthetic: Boolean, picked: Uri?) {
        if (job != null || blocked) return
        report = null
        note = null
        progress = 0f
        job = scope.launch {
            try {
                var uri = picked
                if (synthetic) {
                    phase = R.string.offline_generating
                    val file = SyntheticVideoGenerator.generate(context).getOrElse {
                        report = failed(it.message ?: it.javaClass.simpleName)
                        return@launch
                    }
                    uri = file.toUri()
                }
                phase = R.string.offline_analyzing
                val settings = app.settingsRepository.settings.first()
                report = OfflineAnalyzer(context).analyze(uri!!, settings, onProgress = { progress = it })
            } catch (e: CancellationException) {
                note = R.string.offline_cancelled
                throw e
            } finally {
                job = null
                phase = null
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) start(false, uri)
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { picker.launch(arrayOf("video/*")) },
                    enabled = !running && !blocked,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.offline_pick)) }
                OutlinedButton(
                    onClick = { start(true, null) },
                    enabled = !running && !blocked,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.offline_synthetic)) }
                Text(stringResource(R.string.offline_expectation), style = MaterialTheme.typography.bodySmall)
                if (blocked) {
                    Text(stringResource(R.string.offline_blocked), color = MaterialTheme.colorScheme.error)
                }
                if (running) {
                    phase?.let { Text(stringResource(it)) }
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.offline_cancel)) }
                }
                note?.let { Text(stringResource(it)) }
            }
        }
        report?.let { r ->
            item { ReportCard(r) }
            if (r.error == null) {
                item { Text(stringResource(R.string.offline_events_title), style = MaterialTheme.typography.titleMedium) }
                if (r.events.isEmpty()) item { Text(stringResource(R.string.offline_no_events)) }
                items(r.events, key = { it.id }) { EventRow(it, r) }
            }
        }
    }
}

private fun failed(message: String) = OfflineReport(
    events = emptyList(), framesProcessed = 0, videoFps = 0.0, avgFrameMs = 0.0, p95FrameMs = 0.0,
    processingFps = 0.0, meetsRealtime = false, modelAvailable = false, error = message,
)

@Composable
private fun ReportCard(r: OfflineReport) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (r.error != null) {
                Text(r.error, color = MaterialTheme.colorScheme.error)
                return@Column
            }
            Text(stringResource(R.string.offline_frames, r.framesProcessed))
            Text(stringResource(R.string.offline_video_fps, r.videoFps))
            Text(stringResource(R.string.offline_frame_time, r.avgFrameMs, r.p95FrameMs))
            Text(stringResource(R.string.offline_proc_fps, r.processingFps))
            Text(
                stringResource(if (r.meetsRealtime) R.string.offline_realtime_yes else R.string.offline_realtime_no),
                color = if (r.meetsRealtime) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
            Text(stringResource(if (r.modelAvailable) R.string.offline_model_loaded else R.string.offline_model_missing))
            Text(stringResource(R.string.offline_candidates, r.candidateCount))
        }
    }
}

@Composable
private fun EventRow(e: OfflineEvent, r: OfflineReport) {
    val score = e.mlScore?.let { "%.2f".format(it) } ?: stringResource(R.string.offline_dash)
    val result = when {
        e.accepted == true && e.mlScore == null -> stringResource(R.string.offline_ai_unjudged)
        e.accepted == true -> stringResource(R.string.offline_ai_meteor)
        e.accepted == false -> stringResource(R.string.offline_ai_rejected)
        else -> stringResource(R.string.offline_track_rejected, e.rejectReason ?: "")
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.offline_event_line, e.startSec, e.durationMs, e.frameCount, score))
            Text(result, style = MaterialTheme.typography.titleSmall)
        }
    }
}
