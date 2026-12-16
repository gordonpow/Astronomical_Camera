package com.gordonpow.meteorcam.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.engine.EngineStatus

/** 引擎狀態列（AC-3）：模式、幀率、計數、模型狀態、洪水提示、（開發者模式）YOLO 推論毫秒數、錯誤與停止原因。 */
@Composable
fun StatusPanel(status: EngineStatus, modifier: Modifier = Modifier, developerMode: Boolean = false) {
    val modeText = stringResource(
        when (status.mode) {
            EngineMode.IDLE -> R.string.mode_idle
            EngineMode.PREVIEW -> R.string.mode_preview
            EngineMode.DETECTING -> R.string.mode_detecting
            EngineMode.RECONNECTING -> R.string.mode_reconnecting
            EngineMode.ERROR -> R.string.mode_error
        },
    )
    Column(modifier.padding(vertical = 4.dp)) {
        Text(stringResource(R.string.status_mode, modeText), style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(
                R.string.status_counts,
                status.processingFps, status.framesAnalyzed, status.framesDropped,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(R.string.status_events, status.candidates, status.clipsSaved),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(if (status.modelAvailable) R.string.model_loaded else R.string.model_missing),
            style = MaterialTheme.typography.bodySmall,
        )
        if (status.floodActive) {
            Text(
                stringResource(R.string.status_flood),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
        if (developerMode) {
            Text(stringResource(R.string.status_yolo_ms, status.lastYoloMs), style = MaterialTheme.typography.bodySmall)
        }
        status.errorMessage?.let {
            Text(stringResource(R.string.status_error, it), color = MaterialTheme.colorScheme.secondary)
        }
        status.lastStopReason?.let {
            Text(stringResource(R.string.status_last_stop, it), style = MaterialTheme.typography.bodySmall)
        }
        if (!status.manualSupported) {
            Text(stringResource(R.string.manual_unsupported), style = MaterialTheme.typography.bodySmall)
        }
    }
}
