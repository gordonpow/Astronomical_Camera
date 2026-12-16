package com.gordonpow.meteorcam.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.update.DownloadState
import com.gordonpow.meteorcam.update.InstallCheck
import com.gordonpow.meteorcam.update.ReleaseInfo
import com.gordonpow.meteorcam.update.UpdateManager
import com.gordonpow.meteorcam.update.truncateBody
import kotlin.math.roundToInt

/** 更新相關對話框：提醒、下載進度、安裝前說明與失敗。放在 AppRoot 內。 */
@Composable
fun UpdateDialog(manager: UpdateManager) {
    val state by manager.state.collectAsState()
    val context = LocalContext.current
    val download = state.download

    // 下載完成後自動開啟安裝畫面（每個檔案只觸發一次）
    if (download is DownloadState.Ready) {
        LaunchedEffect(download.file.path) { manager.install(context) }
    }

    state.prompt?.let { release ->
        AlertDialog(
            onDismissRequest = manager::snooze,
            title = { Text(stringResource(R.string.update_available_title, release.version)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.update_current_version, manager.currentVersion), style = MaterialTheme.typography.bodySmall)
                    Text(
                        stringResource(R.string.update_download_size, release.apkSize / 1_048_576.0),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(truncateBody(release.body), modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = { TextButton(onClick = manager::startDownload) { Text(stringResource(R.string.update_action_update)) } },
            dismissButton = {
                Column {
                    TextButton(onClick = manager::snooze) { Text(stringResource(R.string.update_action_later)) }
                    TextButton(onClick = manager::skip) { Text(stringResource(R.string.update_action_skip)) }
                }
            },
        )
    }

    when (download) {
        is DownloadState.Running -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.update_downloading)) },
            text = {
                Column {
                    LinearProgressIndicator(progress = { download.progress }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "${(download.progress * 100).roundToInt()}%",
                        modifier = Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton(onClick = manager::cancelDownload) { Text(stringResource(R.string.cancel)) } },
        )
        is DownloadState.Installing -> AlertDialog(
            onDismissRequest = manager::dismissDownload,
            title = { Text(stringResource(R.string.update_installing_title)) },
            text = { Text(stringResource(R.string.update_installing_text)) },
            confirmButton = { TextButton(onClick = { manager.install(context) }) { Text(stringResource(R.string.update_reinstall)) } },
            dismissButton = { TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.update_close)) } },
        )
        is DownloadState.Failed -> AlertDialog(
            onDismissRequest = manager::dismissDownload,
            title = { Text(stringResource(R.string.update_failed_title)) },
            text = { Text(download.message) },
            confirmButton = { TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.update_close)) } },
        )
        else -> Unit
    }

    when (state.installIssue) {
        InstallCheck.NEED_PERMISSION -> AlertDialog(
            onDismissRequest = manager::dismissDownload,
            title = { Text(stringResource(R.string.update_permission_title)) },
            text = { Text(stringResource(R.string.update_permission_text)) },
            confirmButton = {
                TextButton(onClick = { manager.openPermissionSettings(context) }) {
                    Text(stringResource(R.string.update_go_settings))
                }
            },
            dismissButton = { TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.cancel)) } },
        )
        InstallCheck.SIGNATURE_MISMATCH -> {
            val release = (download as? DownloadState.Ready)?.release ?: (download as? DownloadState.Installing)?.release
            AlertDialog(
                onDismissRequest = manager::dismissDownload,
                title = { Text(stringResource(R.string.update_signature_title)) },
                text = { Text(stringResource(R.string.update_signature_text)) },
                confirmButton = {
                    TextButton(onClick = { openPage(context, release) }) { Text(stringResource(R.string.update_open_page)) }
                },
                dismissButton = { TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.update_close)) } },
            )
        }
        else -> Unit
    }
}

private fun openPage(context: android.content.Context, release: ReleaseInfo?) {
    val url = release?.htmlUrl?.takeIf { it.startsWith("https://") } ?: return
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
