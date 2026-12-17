package com.gordonpow.meteorcam.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.clips.ClipItem
import com.gordonpow.meteorcam.clips.aiResultOf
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
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp), shape = MaterialTheme.shapes.medium) {
            // 橫向時內容可能超出螢幕高度，允許捲動以保持控制列可見
            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                VideoPlayerPane(item.uri, null, null, stringResource(R.string.clips_player_error))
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
