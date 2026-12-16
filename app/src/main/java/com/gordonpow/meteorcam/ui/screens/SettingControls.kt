package com.gordonpow.meteorcam.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.pow
import kotlin.math.roundToInt

/** 滑桿：拖曳時只更新本地狀態，放開後才呼叫 [onCommit] 寫入設定。[label] 依目前值產生。 */
@Composable
fun SettingSlider(
    label: @Composable (Float) -> String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onCommit: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    enabled: Boolean = true,
) {
    var local by remember(value) { mutableFloatStateOf(value.coerceIn(range)) }
    Column(modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label(local), style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onCommit(local) },
            valueRange = range,
            steps = steps,
            enabled = enabled,
            colors = SliderDefaults.colors(),
        )
    }
}

/** 整數滑桿，以 [step] 為間隔。 */
@Composable
fun IntSlider(
    label: @Composable (Int) -> String,
    value: Int,
    range: IntRange,
    onCommit: (Int) -> Unit,
    step: Int = 1,
    enabled: Boolean = true,
) {
    val count = (range.last - range.first) / step
    SettingSlider(
        label = { label(snap(it, range, step)) },
        value = value.toFloat(),
        range = range.first.toFloat()..range.last.toFloat(),
        steps = (count - 1).coerceAtLeast(0),
        enabled = enabled,
        onCommit = { onCommit(snap(it, range, step)) },
    )
}

private fun snap(v: Float, range: IntRange, step: Int): Int =
    (range.first + ((v - range.first) / step).roundToInt() * step).coerceIn(range)

/** 對數刻度滑桿（曝光時間、ISO）：滑桿位置 0..1 對應 [min]..[max]。 */
@Composable
fun LogSlider(
    label: @Composable (Double) -> String,
    value: Double,
    min: Double,
    max: Double,
    onCommit: (Double) -> Unit,
    enabled: Boolean = true,
) {
    fun toPos(v: Double) = (Math.log(v.coerceIn(min, max) / min) / Math.log(max / min)).toFloat()
    fun fromPos(p: Float) = min * (max / min).pow(p.toDouble())
    SettingSlider(
        label = { label(fromPos(it)) },
        value = toPos(value),
        range = 0f..1f,
        enabled = enabled,
        onCommit = { onCommit(fromPos(it)) },
    )
}

@Composable
fun SwitchRow(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** 曝光時間顯示：1 秒以上為「N 秒」，否則為「1/N 秒」。 */
fun formatExposure(ns: Long): String =
    if (ns >= 1_000_000_000L) {
        "%.1f 秒".format(ns / 1e9)
    } else {
        "1/${(1e9 / ns).roundToInt()} 秒"
    }

/**
 * 設定範圍 [min]..[max] 與裝置範圍 [deviceMin]..[deviceMax] 的交集；
 * 裝置範圍為 null、交集為空或只剩一點（滑桿無法拖動）時回傳設定範圍。
 */
internal fun intersectSliderRange(min: Double, max: Double, deviceMin: Double?, deviceMax: Double?): Pair<Double, Double> {
    if (deviceMin == null || deviceMax == null) return min to max
    val lo = maxOf(min, deviceMin)
    val hi = minOf(max, deviceMax)
    return if (lo < hi) lo to hi else min to max
}
