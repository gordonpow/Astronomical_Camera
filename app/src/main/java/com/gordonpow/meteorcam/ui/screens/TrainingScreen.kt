package com.gordonpow.meteorcam.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import com.gordonpow.meteorcam.settings.AppSettings
import com.gordonpow.meteorcam.settings.SettingsRepository
import com.gordonpow.meteorcam.training.SampleLabel
import com.gordonpow.meteorcam.training.TrainingExporter
import com.gordonpow.meteorcam.training.TrainingSample
import com.gordonpow.meteorcam.training.TrainingSampleStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private const val THUMB_TARGET_PX = 320

/** 訓練資料畫面（AC-10）：計數、樣本格狀清單、標記、匯出與全部刪除。 */
@Composable
fun TrainingScreen(store: TrainingSampleStore, settingsRepository: SettingsRepository) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val settings by settingsRepository.settings.collectAsState(initial = AppSettings())
    val snackbar = remember { SnackbarHostState() }
    var samples by remember { mutableStateOf<List<TrainingSample>>(emptyList()) }
    var confirmDeleteAll by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch { samples = store.list() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val msg = TrainingExporter.export(store, uri, context).fold(
                onSuccess = { resources.getString(R.string.training_exported, it) },
                onFailure = { resources.getString(R.string.training_export_fail, it.message ?: it.javaClass.simpleName) },
            )
            snackbar.showSnackbar(msg)
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 12.dp)) {
            val count = { l: SampleLabel -> samples.count { it.meta.label == l } }
            Text(
                stringResource(
                    R.string.training_counts,
                    count(SampleLabel.METEOR), count(SampleLabel.NOT_METEOR), count(SampleLabel.UNLABELED),
                ),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
            if (!settings.collectTrainingData) {
                Text(stringResource(R.string.training_collect_off_hint), color = MaterialTheme.colorScheme.secondary)
            }
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    exportLauncher.launch("meteorcam_training_${LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)}.zip")
                }, enabled = samples.isNotEmpty()) { Text(stringResource(R.string.training_export)) }
                OutlinedButton(onClick = { confirmDeleteAll = true }, enabled = samples.isNotEmpty()) {
                    Text(stringResource(R.string.training_delete_all))
                }
            }
            if (samples.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                    Text(stringResource(R.string.training_empty))
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(220.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(samples, key = { it.meta.id }) { sample ->
                        SampleCard(sample) { label ->
                            scope.launch {
                                store.setLabel(sample.meta.id, label)
                                samples = store.list()
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text(stringResource(R.string.training_delete_all_title)) },
            text = { Text(stringResource(R.string.training_delete_all_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAll = false
                    scope.launch { store.deleteAll(); refresh() }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteAll = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun SampleCard(sample: TrainingSample, onLabel: (SampleLabel) -> Unit) {
    val thumb by produceState<Bitmap?>(null, sample.stackFile) {
        value = withContext(Dispatchers.IO) { decodeSampled(sample.stackFile, THUMB_TARGET_PX) }
    }
    Column(Modifier.background(MaterialTheme.colorScheme.surface).padding(4.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.5f).background(Color.Black)) {
            thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        }
        val score = sample.meta.mlScore?.let { "%.2f".format(it) } ?: stringResource(R.string.training_score_none)
        Text(stringResource(R.string.training_score, score), style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LabelChip(R.string.label_meteor, sample.meta.label == SampleLabel.METEOR) { onLabel(SampleLabel.METEOR) }
            LabelChip(R.string.label_not_meteor, sample.meta.label == SampleLabel.NOT_METEOR) { onLabel(SampleLabel.NOT_METEOR) }
            LabelChip(R.string.label_unlabeled, sample.meta.label == SampleLabel.UNLABELED) { onLabel(SampleLabel.UNLABELED) }
        }
    }
}

@Composable
private fun LabelChip(textRes: Int, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(stringResource(textRes), style = MaterialTheme.typography.labelSmall, maxLines = 1) },
    )
}

/** 以 inSampleSize 縮小解碼，長邊約 [targetPx]。 */
private fun decodeSampled(file: File, targetPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetPx) sample *= 2
    return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
}
