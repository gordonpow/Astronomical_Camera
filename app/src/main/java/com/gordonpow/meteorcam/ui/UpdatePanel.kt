package com.gordonpow.meteorcam.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gordonpow.meteorcam.R
import com.gordonpow.meteorcam.update.DownloadState
import com.gordonpow.meteorcam.update.InstallCheck
import com.gordonpow.meteorcam.update.ReleaseInfo
import com.gordonpow.meteorcam.update.UpdateManager
import com.gordonpow.meteorcam.update.normalizeVersion
import com.gordonpow.meteorcam.update.truncateBody
import kotlin.math.roundToInt

/** 下載完成後自動開啟安裝畫面（每個檔案只觸發一次）。放在 AppRoot，使用者切到其他分頁也會觸發。 */
@Composable
fun UpdateAutoInstall(manager: UpdateManager) {
    val state by manager.state.collectAsState()
    val context = LocalContext.current
    val download = state.download
    if (download is DownloadState.Ready) {
        LaunchedEffect(download.file.path) { manager.install(context) }
    }
}

/** 設定頁的更新卡片：新版說明、更新與略過，以及下載、權限、簽章、失敗等狀態都在卡片內顯示。 */
@Composable
fun UpdatePanel(manager: UpdateManager, skippedVersion: String) {
    val state by manager.state.collectAsState()
    val context = LocalContext.current
    val download = state.download
    val issue = state.installIssue
    val release = state.target ?: state.available
    if (release == null || (state.available == null && download is DownloadState.Idle && issue == null)) return

    val skipped = normalizeVersion(release.version) == normalizeVersion(skippedVersion)

    OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.update_available_title, release.version),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!skipped) Badge()
            }
            Text(
                stringResource(R.string.update_download_size, release.apkSize / 1_048_576.0),
                style = MaterialTheme.typography.bodySmall,
            )
            if (skipped) {
                Text(
                    stringResource(R.string.update_skipped_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                Text(truncateBody(release.body), style = MaterialTheme.typography.bodyMedium)
            }

            when {
                issue == InstallCheck.NEED_PERMISSION -> {
                    Text(stringResource(R.string.update_permission_text))
                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { manager.openPermissionSettings(context) }) {
                            Text(stringResource(R.string.update_go_settings))
                        }
                        TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.cancel)) }
                    }
                }
                issue == InstallCheck.SIGNATURE_MISMATCH -> {
                    Text(stringResource(R.string.update_signature_text))
                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { openPage(context, release) }) {
                            Text(stringResource(R.string.update_open_page))
                        }
                        TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.update_close)) }
                    }
                }
                else -> when (download) {
                    is DownloadState.Idle -> Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        if (!skipped) {
                            TextButton(onClick = manager::skip) { Text(stringResource(R.string.update_action_skip)) }
                        }
                        TextButton(onClick = manager::startDownload) { Text(stringResource(R.string.update_action_update)) }
                    }
                    is DownloadState.Running -> {
                        Text(stringResource(R.string.update_downloading))
                        LinearProgressIndicator(progress = { download.progress }, modifier = Modifier.fillMaxWidth())
                        Text("${(download.progress * 100).roundToInt()}%", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = manager::cancelDownload) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                    is DownloadState.Ready -> {
                        Text(stringResource(R.string.update_preparing))
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                    is DownloadState.Installing -> {
                        Text(stringResource(R.string.update_installing_text))
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { manager.install(context) }) { Text(stringResource(R.string.update_reinstall)) }
                            TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.update_close)) }
                        }
                    }
                    is DownloadState.Failed -> {
                        Text(
                            stringResource(R.string.update_failed_title) + "：" + download.message,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = manager::dismissDownload) { Text(stringResource(R.string.update_close)) }
                        }
                    }
                }
            }
        }
    }
}

private fun openPage(context: Context, release: ReleaseInfo?) {
    val url = release?.htmlUrl?.takeIf { it.startsWith("https://") } ?: return
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
