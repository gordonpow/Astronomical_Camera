package com.gordonpow.meteorcam.ui.screens

import android.net.Uri
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.camera.CameraCapabilities
import com.gordonpow.meteorcam.camera.CameraMath
import com.gordonpow.meteorcam.detect.MeteorClassifier
import com.gordonpow.meteorcam.detect.ModelSource
import com.gordonpow.meteorcam.engine.MeteorEngine
import com.gordonpow.meteorcam.settings.AppSettings
import com.gordonpow.meteorcam.settings.SettingsRepository
import com.gordonpow.meteorcam.ui.UpdatePanel
import com.gordonpow.meteorcam.update.DownloadState
import com.gordonpow.meteorcam.update.shouldShowBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import androidx.compose.ui.platform.LocalLocale
import kotlin.math.roundToInt

/** 設定畫面：AppSettings 全部欄位，寫入一律經 [SettingsRepository.update]。 */
@Composable
fun SettingsScreen(repo: SettingsRepository, engine: MeteorEngine) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val settings by repo.settings.collectAsState(initial = AppSettings())
    val status by engine.status.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var caps by remember { mutableStateOf<CameraCapabilities?>(null) }
    var showLicense by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { caps = withContext(Dispatchers.IO) { engine.capabilities } }

    fun update(transform: (AppSettings) -> AppSettings) {
        scope.launch { repo.update(transform) }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) { MeteorClassifier.importModel(context, uri) }
            val msg = result.fold(
                onSuccess = {
                    engine.reloadModel()
                    resources.getString(R.string.settings_import_ok)
                },
                onFailure = { resources.getString(R.string.settings_import_fail, it.message ?: it.javaClass.simpleName) },
            )
            snackbar.showSnackbar(msg)
        }
    }

    val manager = (context.applicationContext as MeteorApp).updateManager
    val updateState by manager.state.collectAsState()
    val showUpdateBadge = shouldShowBadge(
        updateState.available, manager.currentVersion, settings.skippedVersion,
        needsAction = updateState.installIssue != null || updateState.download is DownloadState.Failed,
    )
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var categoryName by rememberSaveable { mutableStateOf(SettingsCategory.CAMERA.name) }
    var inDetail by rememberSaveable { mutableStateOf(false) }
    val category = SettingsCategory.valueOf(categoryName)

    // 直向子頁按返回鍵回到分類清單；橫向沒有子頁，不攔截
    BackHandler(enabled = !landscape && inDetail) { inDetail = false }

    val camera = cameraSummary(settings)
    val onText = stringResource(R.string.pro_on)
    val offText = stringResource(R.string.pro_off)
    val summaries = SettingsCategory.entries.associateWith { c ->
        when (c) {
            SettingsCategory.CAMERA -> camera
            SettingsCategory.RECORDING -> stringResource(
                R.string.settings_summary_recording, settings.segmentMinutes, settings.preSeconds, settings.postSeconds,
            )
            SettingsCategory.DETECTION -> stringResource(
                R.string.settings_summary_detection, settings.analysisWidth, settings.aiThreshold,
            )
            SettingsCategory.UPDATE -> {
                val v = updateState.target ?: updateState.available
                if (v != null) {
                    stringResource(R.string.update_available_title, v.version)
                } else {
                    stringResource(R.string.update_settings_current, manager.currentVersion)
                }
            }
            SettingsCategory.MODEL -> stringResource(if (status.modelAvailable) R.string.model_loaded else R.string.model_missing)
            SettingsCategory.OTHER -> stringResource(R.string.settings_summary_other, if (settings.developerMode) onText else offText)
        }
    }

    val categoryList: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.verticalScroll(rememberScrollState())) {
            SettingsCategory.entries.forEach { c ->
                SettingsCategoryRow(
                    title = stringResource(c.title),
                    summary = summaries.getValue(c),
                    showBadge = c == SettingsCategory.UPDATE && showUpdateBadge,
                    selected = landscape && c == category,
                    onClick = {
                        categoryName = c.name
                        if (!landscape) inDetail = true
                    },
                )
                HorizontalDivider()
            }
        }
    }
    val detail: @Composable (Modifier, Boolean) -> Unit = { modifier, showBack ->
        Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showBack) {
                    TextButton(onClick = { inDetail = false }) { Text(stringResource(R.string.settings_back)) }
                }
                Text(stringResource(category.title), style = MaterialTheme.typography.titleLarge)
            }
            when (category) {
                SettingsCategory.CAMERA -> CameraSection(settings, caps)
                SettingsCategory.RECORDING -> RecordingSection(settings, ::update)
                SettingsCategory.DETECTION -> DetectionSection(settings, ::update)
                SettingsCategory.UPDATE -> UpdateSection(settings.autoUpdateCheck, settings.skippedVersion) { v ->
                    update { it.copy(autoUpdateCheck = v) }
                }
                SettingsCategory.MODEL -> ModelSection(status) { importLauncher.launch(arrayOf("*/*")) }
                SettingsCategory.OTHER -> OtherSection(settings, ::update) { showLicense = true }
            }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (landscape) {
            Row(Modifier.padding(padding).fillMaxSize()) {
                categoryList(Modifier.width(240.dp).fillMaxHeight())
                detail(Modifier.weight(1f).fillMaxHeight(), false)
            }
        } else if (inDetail) {
            detail(Modifier.padding(padding).fillMaxSize(), true)
        } else {
            categoryList(Modifier.padding(padding).fillMaxSize())
        }
    }
    if (showLicense) LicenseDialog { showLicense = false }
}

private enum class SettingsCategory(@StringRes val title: Int) {
    CAMERA(R.string.settings_cat_camera),
    RECORDING(R.string.settings_cat_recording),
    DETECTION(R.string.settings_cat_detection),
    UPDATE(R.string.settings_cat_update),
    MODEL(R.string.settings_cat_model),
    OTHER(R.string.settings_cat_other),
}

@Composable
private fun SettingsCategoryRow(title: String, summary: String, showBadge: Boolean, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showBadge) Badge()
        Text("›", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun LicenseDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val failText = stringResource(R.string.settings_license_load_fail)
    val text by produceState<String?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                // 依序顯示：本 APP 的授權（AGPL-3.0）、MetDetPy 的授權（MPL-2.0）
                listOf("licenses/AGPL-3.0.txt", "licenses/MetDetPy-LICENSE.txt").joinToString("\n\n----------\n\n") { name ->
                    context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
            }.getOrDefault(failText)
        }
    }
    val notice = stringResource(R.string.settings_license_notice)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_license_title)) },
        text = {
            Text(
                notice + "\n\n" + (text ?: ""),
                modifier = Modifier.verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodySmall,
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
private fun cameraSummary(s: AppSettings): String {
    val auto = stringResource(R.string.pro_auto)
    val shutter = if (s.shutterAuto) auto else CameraMath.shutterLabel(s.exposureTimeNs)
    val iso = if (s.isoAuto) auto else "ISO ${s.iso}"
    val wb = when {
        s.wbAuto -> auto
        s.wbPreset != 0 -> stringResource(R.string.pro_wb_preset)
        else -> "${s.wbKelvin}K"
    }
    val focus = if (s.focusAuto) auto else CameraMath.focusLabel(s.focusDiopters)
    val hdr = stringResource(if (s.hdr) R.string.pro_on else R.string.pro_off)
    return stringResource(R.string.pro_summary, shutter, iso, wb, focus, s.fps, hdr)
}

@Composable
private fun CameraSection(s: AppSettings, caps: CameraCapabilities?) {
    // 曝光、白平衡、對焦、FPS、HDR 都改到相機頁調整，這裡只顯示目前值
    Text(cameraSummary(s))
    Text(
        stringResource(R.string.pro_adjust_on_camera_page),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.secondary,
    )
    if (caps?.manualSensorSupported == false) {
        Text(stringResource(R.string.manual_unsupported), color = MaterialTheme.colorScheme.secondary)
    }
}

@Composable
private fun RecordingSection(s: AppSettings, update: ((AppSettings) -> AppSettings) -> Unit) {
    IntSlider(
        label = { stringResource(R.string.settings_segment, it) },
        value = s.segmentMinutes, range = AppSettings.SEGMENT_MINUTES_RANGE,
        onCommit = { v -> update { it.copy(segmentMinutes = v) } },
    )
    // 事件前後保留秒數上限為 30 秒，且不可超過分段長度（validated 會再夾一次）
    IntSlider(
        label = { stringResource(R.string.settings_pre, it) },
        value = s.preSeconds, range = AppSettings.PRE_SECONDS_RANGE,
        onCommit = { v -> update { it.copy(preSeconds = v) } },
    )
    IntSlider(
        label = { stringResource(R.string.settings_post, it) },
        value = s.postSeconds, range = AppSettings.POST_SECONDS_RANGE,
        onCommit = { v -> update { it.copy(postSeconds = v) } },
    )
    IntSlider(
        label = { stringResource(R.string.settings_bitrate, it / 1_000_000.0) },
        value = s.bitrate, range = AppSettings.MIN_BITRATE..AppSettings.MAX_BITRATE, step = 1_000_000,
        onCommit = { v -> update { it.copy(bitrate = v) } },
    )
    Text(stringResource(R.string.settings_apply_next), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DetectionSection(s: AppSettings, update: ((AppSettings) -> AppSettings) -> Unit) {
    Text(stringResource(R.string.settings_analysis_width), modifier = Modifier.padding(top = 8.dp))
    val widths = AppSettings.ANALYSIS_WIDTHS
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        widths.forEachIndexed { i, w ->
            SegmentedButton(
                selected = s.analysisWidth == w,
                onClick = { update { it.copy(analysisWidth = w) } },
                shape = SegmentedButtonDefaults.itemShape(i, widths.size),
            ) { Text("$w") }
        }
    }
    SettingSlider(
        label = { stringResource(R.string.settings_min_line, (it * 100).roundToInt()) },
        value = s.minLineFraction,
        range = AppSettings.MIN_LINE_FRACTION_MIN..AppSettings.MIN_LINE_FRACTION_MAX,
        onCommit = { v -> update { it.copy(minLineFraction = v) } },
    )
    IntSlider(
        label = { stringResource(R.string.settings_max_event, it) },
        value = s.maxEventMs, range = AppSettings.MAX_EVENT_MS_RANGE, step = 100,
        onCommit = { v -> update { it.copy(maxEventMs = v) } },
    )
    IntSlider(
        label = { stringResource(R.string.settings_min_frames, it) },
        value = s.minFrames, range = AppSettings.MIN_FRAMES_RANGE,
        onCommit = { v -> update { it.copy(minFrames = v) } },
    )
    SettingSlider(
        label = { stringResource(R.string.settings_ai_threshold, it) },
        value = s.aiThreshold, range = 0f..1f,
        onCommit = { v -> update { it.copy(aiThreshold = v) } },
    )
    SwitchRow(stringResource(R.string.settings_keep_rejected), s.keepRejectedClips) { v ->
        update { it.copy(keepRejectedClips = v) }
    }
    Text(stringResource(R.string.settings_keep_rejected_hint), style = MaterialTheme.typography.bodySmall)
    IntSlider(
        label = { stringResource(R.string.settings_battery_stop, it) },
        value = s.batteryStopPercent, range = AppSettings.BATTERY_STOP_RANGE,
        onCommit = { v -> update { it.copy(batteryStopPercent = v) } },
    )
    IntSlider(
        label = { stringResource(R.string.settings_storage_stop, it) },
        value = s.storageStopMb, range = AppSettings.STORAGE_STOP_MB_RANGE, step = 100,
        onCommit = { v -> update { it.copy(storageStopMb = v) } },
    )
}

@Composable
private fun UpdateSection(autoCheck: Boolean, skippedVersion: String, onAutoCheckChange: (Boolean) -> Unit) {
    val manager = (LocalContext.current.applicationContext as MeteorApp).updateManager
    val st by manager.state.collectAsState()
    UpdatePanel(manager, skippedVersion)
    Text(stringResource(R.string.update_settings_current, manager.currentVersion))
    val last = if (st.lastCheckMillis == 0L) {
        stringResource(R.string.update_never_checked)
    } else {
        SimpleDateFormat("yyyy-MM-dd HH:mm", LocalLocale.current.platformLocale).format(Date(st.lastCheckMillis))
    }
    Text(stringResource(R.string.update_settings_last_check, last), style = MaterialTheme.typography.bodySmall)
    st.lastError?.let {
        Text(
            stringResource(R.string.update_last_error, it),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Button(onClick = manager::manualCheck, enabled = !st.checking, modifier = Modifier.padding(top = 8.dp)) {
        Text(stringResource(if (st.checking) R.string.update_checking else R.string.update_check_now))
    }
    st.manualResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    SwitchRow(stringResource(R.string.update_auto_check), autoCheck, onChange = onAutoCheckChange)
}

@Composable
private fun ModelSection(status: com.gordonpow.meteorcam.engine.EngineStatus, onImport: () -> Unit) {
    Text(stringResource(if (status.modelAvailable) R.string.model_loaded else R.string.model_missing))
    Text(
        if (status.yoloAvailable) {
            stringResource(R.string.settings_yolo_loaded)
        } else {
            stringResource(R.string.settings_yolo_missing, status.yoloError ?: stringResource(R.string.settings_yolo_no_reason))
        },
        color = if (status.yoloAvailable) Color.Unspecified else MaterialTheme.colorScheme.error,
    )
    Text(
        stringResource(
            when (status.modelSource) {
                ModelSource.BUNDLED -> R.string.settings_model_source_bundled
                ModelSource.IMPORTED -> R.string.settings_model_source_imported
                ModelSource.NONE -> R.string.settings_model_source_none
            },
        ),
        style = MaterialTheme.typography.bodySmall,
    )
    status.modelError?.let {
        Text(
            stringResource(R.string.settings_model_error, it),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Text(stringResource(R.string.settings_import_model_hint), style = MaterialTheme.typography.bodySmall)
    Button(onClick = onImport, modifier = Modifier.padding(top = 8.dp)) {
        Text(stringResource(R.string.settings_import_model))
    }
}

@Composable
private fun OtherSection(s: AppSettings, update: ((AppSettings) -> AppSettings) -> Unit, onShowLicense: () -> Unit) {
    SwitchRow(stringResource(R.string.settings_collect_training), s.collectTrainingData) { v ->
        update { it.copy(collectTrainingData = v) }
    }
    SwitchRow(stringResource(R.string.settings_developer_mode), s.developerMode) { v ->
        update { it.copy(developerMode = v) }
    }
    TextButton(onClick = onShowLicense) {
        Text(stringResource(R.string.settings_license_button))
    }
}
