package com.gordonpow.meteorcam.ui.screens

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.clips.AiResult
import com.gordonpow.meteorcam.clips.AiVerdict
import com.gordonpow.meteorcam.clips.ClipItem
import com.gordonpow.meteorcam.clips.ClipRepository
import com.gordonpow.meteorcam.clips.DeleteResult
import com.gordonpow.meteorcam.clips.aiResultOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dateFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

/** 片段列表：縮圖、時間、長度、AI 判斷與最高分、事件數；可只看 AI 判為流星的片段；點擊在頁內預覽播放，可刪除。 */
@Composable
fun ClipsScreen() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val repo = remember { ClipRepository(context) }
    val thumbs = remember { LruCache<String, Bitmap>(64) }
    val snackbar = remember { SnackbarHostState() }
    var items by remember { mutableStateOf<List<ClipItem>?>(null) }
    // 篩選只是畫面狀態，不存設定
    var onlyMeteor by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<ClipItem?>(null) }
    var consentItem by remember { mutableStateOf<ClipItem?>(null) }
    // 目前在頁內預覽的片段
    var previewItem by remember { mutableStateOf<ClipItem?>(null) }

    fun refresh() {
        scope.launch { items = repo.list() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    val consentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val item = consentItem
        consentItem = null
        if (r.resultCode == Activity.RESULT_OK) {
            scope.launch {
                if (item != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) repo.deleteJsonFor(item)
                refresh()
            }
        }
    }

    fun delete(item: ClipItem) {
        scope.launch {
            when (val r = repo.delete(listOf(item))) {
                is DeleteResult.Deleted -> {
                    refresh()
                    snackbar.showSnackbar(resources.getString(R.string.clips_deleted))
                }
                is DeleteResult.NeedsUserConsent -> {
                    consentItem = item
                    consentLauncher.launch(IntentSenderRequest.Builder(r.intentSender).build())
                }
            }
        }
    }

    fun openExternal(item: ClipItem) {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(item.uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.clips_open_fail)) }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val all = items
        val list = if (onlyMeteor) {
            all?.filter { aiResultOf(it.metadata).verdict == AiVerdict.METEOR }
        } else all
        Column(Modifier.padding(padding).fillMaxSize()) {
            FilterChip(
                selected = onlyMeteor,
                onClick = { onlyMeteor = !onlyMeteor },
                label = { Text(stringResource(R.string.clips_filter_meteor_only)) },
                modifier = Modifier.padding(horizontal = 12.dp),
            )
            if (list != null && list.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(stringResource(if (onlyMeteor) R.string.clips_empty_filtered else R.string.clips_empty))
                }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(list.orEmpty(), key = { it.uri.toString() }) { item ->
                        ClipRow(item, repo, thumbs, onPlay = { previewItem = item }, onDelete = { confirmDelete = item })
                    }
                }
            }
        }
    }

    previewItem?.let { item ->
        ClipPlayerDialog(
            item = item,
            onOpenExternal = { openExternal(item) },
            onDismiss = { previewItem = null },
        )
    }

    confirmDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.clips_delete_title)) },
            text = { Text(stringResource(R.string.clips_delete_message, item.fileName)) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = null; delete(item) }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun ClipRow(
    item: ClipItem,
    repo: ClipRepository,
    thumbs: LruCache<String, Bitmap>,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
) {
    val key = item.thumbnailKey
    val thumb by produceState(thumbs.get(key), key) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { repo.loadThumbnail(item, Size(240, 135)) }
                ?.also { thumbs.put(key, it) }
        }
    }
    val events = item.metadata?.events.orEmpty()
    val ai = aiResultOf(item.metadata)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onPlay).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = 120.dp, height = 68.dp).background(Color.Black)) {
            thumb?.let {
                Image(
                    it.asImageBitmap(), null,
                    Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                )
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(dateFormat.format(Instant.ofEpochMilli(item.dateTakenMillis)), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.clips_duration, item.durationMs / 1000.0),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                aiVerdictText(ai),
                style = MaterialTheme.typography.bodySmall,
                color = if (ai.verdict == AiVerdict.REJECTED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
            )
            item.metadata?.source?.let {
                Text(stringResource(R.string.clips_source, it.file), style = MaterialTheme.typography.bodySmall)
            }
            if (item.metadata != null) {
                Text(stringResource(R.string.clips_events, events.size), style = MaterialTheme.typography.bodySmall)
            }
        }
        TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
    }
}

/** AI 判斷的顯示文字（片段列與預覽對話框共用）。 */
@Composable
internal fun aiVerdictText(ai: AiResult): String = when (ai.verdict) {
    AiVerdict.METEOR -> stringResource(R.string.clips_ai_meteor, ai.bestScore ?: 0f)
    AiVerdict.REJECTED -> stringResource(R.string.clips_ai_rejected, ai.bestScore ?: 0f)
    AiVerdict.UNJUDGED -> stringResource(R.string.clips_ai_unjudged)
}
