package com.gordonpow.meteorcam.ui.screens

import android.hardware.camera2.CameraMetadata
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.camera.CameraCapabilities
import com.gordonpow.meteorcam.camera.CameraMath
import com.gordonpow.meteorcam.engine.EngineStatus
import com.gordonpow.meteorcam.engine.NightOptUi
import com.gordonpow.meteorcam.settings.AppSettings
import kotlin.math.roundToInt

private enum class ProParam { SHUTTER, ISO, EV, WB, FOCUS, FPS, HDR }

/** 白平衡預設模式：AWB 模式值與字串。 */
private val WB_PRESETS = listOf(
    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to R.string.pro_wb_daylight,
    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to R.string.pro_wb_cloudy,
    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to R.string.pro_wb_incandescent,
    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to R.string.pro_wb_fluorescent,
)

/**
 * 專業模式控制：一排可橫向捲動的參數 chip，點選後在下方展開面板。
 * 設定一律經 [onUpdate] 寫入（離散級數，寫入次數有限）。
 */
@Composable
fun ProControls(
    settings: AppSettings,
    caps: CameraCapabilities?,
    status: EngineStatus,
    nightOpt: NightOptUi?,
    detecting: Boolean,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onNightStart: () -> Unit,
    onNightCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf<ProParam?>(null) }
    val manual = caps?.manualSensorSupported == true
    val shutterAuto = settings.shutterAuto || !manual
    val isoAuto = settings.isoAuto || !manual
    val auto = stringResource(R.string.pro_auto)

    fun toggle(p: ProParam) {
        expanded = if (expanded == p) null else p
    }

    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ParamChip(
                title = stringResource(R.string.pro_chip_shutter),
                value = if (shutterAuto) auto else CameraMath.shutterLabel(settings.exposureTimeNs),
                sub = if (shutterAuto) status.autoExposureNs?.let { CameraMath.shutterLabel(it) } else null,
                selected = expanded == ProParam.SHUTTER,
            ) { toggle(ProParam.SHUTTER) }
            ParamChip(
                title = stringResource(R.string.pro_chip_iso),
                value = if (isoAuto) auto else settings.iso.toString(),
                sub = if (isoAuto) status.autoIso?.toString() else null,
                selected = expanded == ProParam.ISO,
            ) { toggle(ProParam.ISO) }
            ParamChip(
                title = stringResource(R.string.pro_chip_ev),
                value = CameraMath.evLabel(settings.evCompensation),
                selected = expanded == ProParam.EV,
                enabled = caps?.evRange != null,
            ) { toggle(ProParam.EV) }
            ParamChip(
                title = stringResource(R.string.pro_chip_wb),
                value = when {
                    settings.wbAuto -> auto
                    caps?.manualPostProcessing == true -> "${settings.wbKelvin}K"
                    else -> WB_PRESETS.firstOrNull { it.first == settings.wbPreset }
                        ?.let { stringResource(it.second) } ?: auto
                },
                selected = expanded == ProParam.WB,
            ) { toggle(ProParam.WB) }
            ParamChip(
                title = stringResource(R.string.pro_chip_focus),
                value = if (settings.focusAuto && caps.supportsAutoFocus()) auto else CameraMath.focusLabel(settings.focusDiopters),
                selected = expanded == ProParam.FOCUS,
                enabled = caps != null && !caps.fixedFocus && caps.minFocusDiopters > 0f,
            ) { toggle(ProParam.FOCUS) }
            ParamChip(
                title = stringResource(R.string.pro_chip_fps),
                value = settings.fps.toString(),
                sub = if (!shutterAuto && status.effectiveFps <= settings.fps - 0.5f) {
                    stringResource(R.string.pro_fps_actual, status.effectiveFps.roundToInt())
                } else {
                    null
                },
                selected = expanded == ProParam.FPS,
            ) { toggle(ProParam.FPS) }
            ParamChip(
                title = stringResource(R.string.pro_chip_hdr),
                value = stringResource(if (settings.hdr && caps?.hdr?.available == true) R.string.pro_on else R.string.pro_off),
                selected = expanded == ProParam.HDR,
            ) { toggle(ProParam.HDR) }
            OutlinedButton(
                onClick = { if (nightOpt?.running == true) onNightCancel() else onNightStart() },
                enabled = nightOpt?.running == true || (!detecting && manual),
            ) {
                Text(stringResource(R.string.pro_night_optimize))
            }
        }

        NightOptSection(nightOpt, detecting, manual, onNightCancel)

        when (expanded) {
            ProParam.SHUTTER -> Panel {
                val stops = remember(caps) { CameraMath.shutterStops(caps?.exposureRangeNs) }
                AutoSwitch(shutterAuto, manual) { v -> onUpdate { it.copy(shutterAuto = v) } }
                if (stops.size >= 2) {
                    val idx = CameraMath.nearestIndex(stops, settings.exposureTimeNs)
                    SettingSlider(
                        label = { stringResource(R.string.pro_shutter_value, CameraMath.shutterLabel(stops[it.roundToInt().coerceIn(0, stops.lastIndex)])) },
                        value = idx.toFloat(),
                        range = 0f..stops.lastIndex.toFloat(),
                        steps = stops.size - 2,
                        enabled = manual && !shutterAuto,
                        onCommit = { v -> onUpdate { it.copy(exposureTimeNs = stops[v.roundToInt().coerceIn(0, stops.lastIndex)]) } },
                    )
                }
                if (!manual) Text(stringResource(R.string.manual_unsupported), style = MaterialTheme.typography.bodySmall)
            }

            ProParam.ISO -> Panel {
                val stops = remember(caps) { CameraMath.isoStops(caps?.isoRange) }
                AutoSwitch(isoAuto, manual) { v -> onUpdate { it.copy(isoAuto = v) } }
                if (stops.size >= 2) {
                    val idx = CameraMath.nearestIndex(stops, settings.iso)
                    SettingSlider(
                        label = { stringResource(R.string.pro_iso_value, stops[it.roundToInt().coerceIn(0, stops.lastIndex)]) },
                        value = idx.toFloat(),
                        range = 0f..stops.lastIndex.toFloat(),
                        steps = stops.size - 2,
                        enabled = manual && !isoAuto,
                        onCommit = { v -> onUpdate { it.copy(iso = stops[v.roundToInt().coerceIn(0, stops.lastIndex)]) } },
                    )
                }
                if (!manual) Text(stringResource(R.string.manual_unsupported), style = MaterialTheme.typography.bodySmall)
            }

            ProParam.EV -> Panel {
                val evEnabled = caps?.evRange != null && (shutterAuto || isoAuto)
                // 範圍 -3..+3，以 1/3 為級距，共 19 級
                val count = (AppSettings.MAX_EV * 6).roundToInt()
                SettingSlider(
                    label = { stringResource(R.string.pro_ev_value, CameraMath.evLabel(it)) },
                    value = settings.evCompensation,
                    range = -AppSettings.MAX_EV..AppSettings.MAX_EV,
                    steps = count - 1,
                    enabled = evEnabled,
                    onCommit = { v -> onUpdate { it.copy(evCompensation = v) } },
                )
                if (caps?.evRange == null) {
                    Text(stringResource(R.string.pro_ev_unsupported), style = MaterialTheme.typography.bodySmall)
                } else if (!evEnabled) {
                    Text(stringResource(R.string.pro_ev_disabled), style = MaterialTheme.typography.bodySmall)
                }
            }

            ProParam.WB -> Panel {
                AutoSwitch(settings.wbAuto, true) { v -> onUpdate { it.copy(wbAuto = v) } }
                if (caps?.manualPostProcessing == true) {
                    IntSlider(
                        label = { stringResource(R.string.pro_wb_kelvin, it) },
                        value = settings.wbKelvin,
                        range = AppSettings.MIN_KELVIN..AppSettings.MAX_KELVIN,
                        step = 100,
                        enabled = !settings.wbAuto,
                        onCommit = { v -> onUpdate { it.copy(wbKelvin = v, wbPreset = 0) } },
                    )
                } else {
                    val presets = WB_PRESETS.filter { p -> caps?.awbModes?.contains(p.first) == true }
                    Text(stringResource(R.string.pro_wb_preset), style = MaterialTheme.typography.bodyMedium)
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for ((mode, label) in presets) {
                            FilterChip(
                                selected = !settings.wbAuto && settings.wbPreset == mode,
                                enabled = !settings.wbAuto,
                                onClick = { onUpdate { it.copy(wbPreset = mode) } },
                                label = { Text(stringResource(label)) },
                            )
                        }
                    }
                }
            }

            ProParam.FOCUS -> Panel {
                val minD = caps?.minFocusDiopters ?: 0f
                val canAuto = caps.supportsAutoFocus()
                if (caps == null || caps.fixedFocus || minD <= 0f) {
                    Text(stringResource(R.string.pro_focus_fixed), style = MaterialTheme.typography.bodySmall)
                } else {
                    if (canAuto) AutoSwitch(settings.focusAuto, true) { v -> onUpdate { it.copy(focusAuto = v) } }
                    val manualFocus = !(settings.focusAuto && canAuto)
                    SettingSlider(
                        label = { stringResource(R.string.pro_focus_value, CameraMath.focusLabel(it)) },
                        value = settings.focusDiopters,
                        range = 0f..minD,
                        enabled = manualFocus,
                        onCommit = { v -> onUpdate { it.copy(focusDiopters = v) } },
                    )
                    OutlinedButton(
                        onClick = { onUpdate { it.copy(focusDiopters = 0f) } },
                        enabled = manualFocus,
                    ) { Text(stringResource(R.string.pro_focus_infinity)) }
                }
            }

            ProParam.FPS -> Panel {
                val options = caps?.fpsOptions?.takeIf { it.isNotEmpty() } ?: listOf(settings.fps)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    options.forEachIndexed { i, f ->
                        SegmentedButton(
                            selected = settings.fps == f,
                            onClick = { onUpdate { it.copy(fps = f) } },
                            shape = SegmentedButtonDefaults.itemShape(i, options.size),
                            enabled = !detecting,
                        ) { Text(f.toString()) }
                    }
                }
                if (detecting) Text(stringResource(R.string.pro_fps_detecting), style = MaterialTheme.typography.bodySmall)
            }

            ProParam.HDR -> Panel {
                val hdr = caps?.hdr
                val available = hdr?.available == true
                SwitchRow(
                    label = stringResource(R.string.pro_hdr_label),
                    checked = settings.hdr && available,
                    enabled = available && !detecting,
                ) { v -> onUpdate { it.copy(hdr = v) } }
                if (!available) hdr?.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (detecting) Text(stringResource(R.string.pro_hdr_detecting), style = MaterialTheme.typography.bodySmall)
                status.hdrMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }

            null -> Unit
        }
    }
}

private fun CameraCapabilities?.supportsAutoFocus(): Boolean =
    this != null && !fixedFocus && minFocusDiopters > 0f &&
        afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

@Composable
private fun ParamChip(
    title: String,
    value: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    sub: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val container = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val content = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Surface(
        modifier = modifier.clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = container,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = content)
            Text(value, style = MaterialTheme.typography.titleSmall, color = content)
            Text(sub ?: " ", style = MaterialTheme.typography.labelSmall, color = content.copy(alpha = 0.7f))
        }
    }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(Modifier.padding(12.dp)) { content() }
    }
}

@Composable
private fun AutoSwitch(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    SwitchRow(stringResource(R.string.pro_auto), checked, enabled, onChange)
}

@Composable
private fun NightOptSection(nightOpt: NightOptUi?, detecting: Boolean, manual: Boolean, onCancel: () -> Unit) {
    when {
        nightOpt?.running == true -> Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(nightOpt.message ?: stringResource(R.string.pro_night_running), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Button(onClick = onCancel) { Text(stringResource(R.string.pro_night_cancel)) }
            }
            LinearProgressIndicator(progress = { nightOpt.progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
        }

        nightOpt?.result != null -> {
            val (ns, iso) = nightOpt.result
            Text(
                stringResource(R.string.pro_night_result, CameraMath.shutterLabel(ns), iso),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF81C784),
            )
        }

        detecting || !manual -> Text(stringResource(R.string.pro_night_unavailable), style = MaterialTheme.typography.bodySmall)
    }
}
