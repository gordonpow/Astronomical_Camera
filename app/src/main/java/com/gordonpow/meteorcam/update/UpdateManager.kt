package com.gordonpow.meteorcam.update

import android.content.Context
import com.gordonpow.meteorcam.MeteorApp
import com.gordonpow.meteorcam.engine.EngineMode
import com.gordonpow.meteorcam.engine.MeteorEngine
import com.gordonpow.meteorcam.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Running(val progress: Float) : DownloadState
    data class Ready(val file: File, val release: ReleaseInfo) : DownloadState
    /** 已開啟系統安裝畫面。 */
    data class Installing(val file: File, val release: ReleaseInfo) : DownloadState
    data class Failed(val message: String) : DownloadState
}

data class UpdateUiState(
    val lastCheckMillis: Long = 0,
    val lastError: String? = null,
    val checking: Boolean = false,
    /** 不為 null 時顯示更新提醒對話框。 */
    val prompt: ReleaseInfo? = null,
    /** 「已是最新版本」或失敗原因（設定頁顯示）。 */
    val manualResult: String? = null,
    val download: DownloadState = DownloadState.Idle,
    /** 安裝前檢查未通過時的原因（NEED_PERMISSION 或 SIGNATURE_MISMATCH）；沒有問題為 null。 */
    val installIssue: InstallCheck? = null,
)

/** etag 與對應的 release 必須一起更新。 */
private data class Cache(val etag: String? = null, val release: ReleaseInfo? = null)

/**
 * 程序層級的更新管理：檢查、提醒、下載與安裝。由 [MeteorApp] 持有。
 * 只在 APP 位於前景時檢查（見 [foregroundLoop]）。
 */
class UpdateManager(
    private val app: MeteorApp,
    private val engine: MeteorEngine,
    private val settings: SettingsRepository,
    private val checker: UpdateChecker = UpdateChecker(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val checkMutex = Mutex()
    private var cache = Cache()
    private var pausedUntil = 0L
    private var snoozedVersion: String? = null
    private var downloadJob: Job? = null
    @Volatile private var activeConn: HttpURLConnection? = null
    private var resumeInstallAfterPermission = false

    val currentVersion: String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull() ?: "0.0.0"

    private val updatesDir: File get() = File(app.cacheDir, "updates")

    init {
        scope.launch(Dispatchers.IO) {
            updatesDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        }
        scope.launch {
            var wasDetecting = isDetecting()
            engine.status.collect { st ->
                val now = st.mode == EngineMode.DETECTING || st.mode == EngineMode.RECONNECTING
                if (wasDetecting && !now) maybePromptFromCache()
                wasDetecting = now
            }
        }
    }

    private fun isDetecting(): Boolean {
        val mode = engine.status.value.mode
        return mode == EngineMode.DETECTING || mode == EngineMode.RECONNECTING
    }

    /** 由 MainActivity 在 STARTED 期間呼叫；離開 STARTED 時協程被取消，迴圈自然停止。 */
    suspend fun foregroundLoop() {
        while (true) {
            if (settings.settings.first().autoUpdateCheck) autoCheck()
            delay(CHECK_INTERVAL_MS)
        }
    }

    suspend fun autoCheck() {
        if (System.currentTimeMillis() < pausedUntil) return
        runCheck(manual = false)
    }

    fun manualCheck() {
        scope.launch {
            val now = System.currentTimeMillis()
            if (now < pausedUntil) {
                val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(pausedUntil))
                _state.update { it.copy(manualResult = "檢查太頻繁，請於 $hhmm 後再試") }
                return@launch
            }
            _state.update { it.copy(manualResult = null) }
            runCheck(manual = true)
        }
    }

    private suspend fun runCheck(manual: Boolean) = checkMutex.withLock {
        _state.update { it.copy(checking = true) }
        try {
            val (result, newEtag) = checker.check(cache.etag)
            val now = System.currentTimeMillis()
            when (result) {
                is CheckResult.Ok -> {
                    cache = Cache(newEtag, result.release)
                    _state.update { it.copy(lastCheckMillis = now, lastError = null) }
                }
                CheckResult.NotModified -> _state.update { it.copy(lastCheckMillis = now, lastError = null) }
                is CheckResult.RateLimited -> {
                    pausedUntil = result.untilMillis
                    val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(result.untilMillis))
                    val msg = "檢查太頻繁，請於 $hhmm 後再試"
                    _state.update {
                        it.copy(lastCheckMillis = now, lastError = msg, manualResult = if (manual) msg else it.manualResult)
                    }
                    return@withLock
                }
                is CheckResult.Failed -> {
                    _state.update {
                        it.copy(
                            lastCheckMillis = now,
                            lastError = result.message,
                            manualResult = if (manual) result.message else it.manualResult,
                        )
                    }
                    return@withLock
                }
            }
            evaluate(manual)
        } finally {
            _state.update { it.copy(checking = false) }
        }
    }

    /** 依快取的 release 判斷是否提醒；手動檢查沒有新版時寫入「已是最新版本」。 */
    private suspend fun evaluate(manual: Boolean) {
        val release = cache.release
        val skipped = settings.settings.first().skippedVersion
        val decision = shouldPrompt(release, currentVersion, skipped, snoozedVersion, isDetecting(), manual)
        _state.update { st ->
            val busy = st.download !is DownloadState.Idle && st.download !is DownloadState.Failed
            when {
                decision == PromptDecision.SHOW && !busy -> st.copy(prompt = release)
                decision == PromptDecision.NONE && manual -> st.copy(manualResult = "已是最新版本")
                else -> st
            }
        }
    }

    private fun maybePromptFromCache() {
        scope.launch {
            if (_state.value.prompt == null) evaluate(manual = false)
        }
    }

    fun snooze() {
        val p = _state.value.prompt ?: return
        snoozedVersion = normalizeVersion(p.version)
        _state.update { it.copy(prompt = null) }
    }

    fun skip() {
        val p = _state.value.prompt ?: return
        _state.update { it.copy(prompt = null) }
        scope.launch { settings.update { it.copy(skippedVersion = normalizeVersion(p.version)) } }
    }

    fun dismissPrompt() = snooze()

    // ---- 下載 ----

    fun startDownload() {
        val release = _state.value.prompt ?: return
        _state.update { it.copy(prompt = null, download = DownloadState.Running(0f), installIssue = null) }
        downloadJob = scope.launch {
            val target = File(updatesDir, "MeteorCam-${release.version}.apk")
            val part = File(updatesDir, "MeteorCam-${release.version}.apk.part")
            try {
                withContext(Dispatchers.IO) { download(release, target, part) }
                _state.update { it.copy(download = DownloadState.Ready(target, release)) }
            } catch (e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) { part.delete() }
                _state.update { it.copy(download = DownloadState.Idle) }
                throw e
            } catch (e: DownloadException) {
                part.delete()
                _state.update { it.copy(download = DownloadState.Failed(e.message ?: "下載失敗")) }
            } catch (e: IOException) {
                part.delete()
                _state.update { it.copy(download = DownloadState.Failed("下載失敗：${e.message ?: e.javaClass.simpleName}")) }
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        activeConn?.disconnect()
    }

    private class DownloadException(message: String) : IOException(message)

    private suspend fun download(release: ReleaseInfo, target: File, part: File) {
        if (!release.apkUrl.startsWith(UpdateChecker.REPO_URL_PREFIX)) throw DownloadException("下載網址不在官方儲存庫，已拒絕")
        val dir = target.parentFile!!
        if (!dir.exists() && !dir.mkdirs()) throw DownloadException("無法建立下載資料夾")
        dir.listFiles()?.filter { it != target && it != part }?.forEach { it.delete() }
        part.delete()
        target.delete()

        val conn = openWithRedirects(release.apkUrl)
        activeConn = conn
        try {
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.apkSize
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                part.outputStream().buffered().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val pct = (read * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPercent) {
                                lastPercent = pct
                                _state.update { it.copy(download = DownloadState.Running(pct / 100f)) }
                            }
                        }
                    }
                }
            }
            if (part.length() != release.apkSize) {
                part.delete()
                throw DownloadException("檔案大小不符，已刪除")
            }
            val expected = release.apkSha256
            if (expected != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expected, ignoreCase = true)) {
                    part.delete()
                    throw DownloadException("檔案驗證失敗，已刪除")
                }
            }
            if (!part.renameTo(target)) {
                part.delete()
                throw DownloadException("無法儲存下載的檔案")
            }
        } catch (e: IOException) {
            // 使用者取消時 disconnect 會造成 IOException，轉成取消
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            activeConn = null
            conn.disconnect()
        }
    }

    private fun openWithRedirects(startUrl: String): HttpURLConnection {
        var url = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!url.startsWith("https://")) throw DownloadException("轉址不是 https，已拒絕")
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = DOWNLOAD_TIMEOUT_MS
            c.readTimeout = DOWNLOAD_TIMEOUT_MS
            c.setRequestProperty("User-Agent", UpdateChecker.USER_AGENT)
            val code = c.responseCode
            when (code) {
                200 -> return c
                301, 302, 303, 307, 308 -> {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank()) throw DownloadException("轉址缺少目的地")
                    url = URL(URL(url), loc).toString()
                }
                else -> {
                    c.disconnect()
                    throw DownloadException("伺服器回應 $code")
                }
            }
        }
        throw DownloadException("轉址次數過多")
    }

    // ---- 安裝 ----

    /** [DownloadState.Ready] 或 [DownloadState.Installing]（重新安裝）時呼叫。 */
    fun install(context: Context) {
        val (file, release) = when (val d = _state.value.download) {
            is DownloadState.Ready -> d.file to d.release
            is DownloadState.Installing -> d.file to d.release
            else -> return
        }
        if (!file.exists()) {
            _state.update { it.copy(download = DownloadState.Failed("安裝檔已不存在，請重新下載")) }
            return
        }
        when (val check = ApkInstaller.check(context, file)) {
            InstallCheck.OK -> {
                if (ApkInstaller.launchInstall(context, file)) {
                    _state.update { it.copy(download = DownloadState.Installing(file, release), installIssue = null) }
                } else {
                    _state.update { it.copy(download = DownloadState.Failed("找不到可開啟安裝程式的元件")) }
                }
            }
            else -> _state.update { it.copy(installIssue = check) }
        }
    }

    /** 帶使用者到「安裝不明應用程式」設定頁；返回後 [onActivityResumed] 會自動再安裝一次。 */
    fun openPermissionSettings(context: Context) {
        resumeInstallAfterPermission = true
        _state.update { it.copy(installIssue = null) }
        ApkInstaller.openUnknownSourcesSettings(context)
    }

    /** 由 MainActivity.onResume 呼叫。 */
    fun onActivityResumed(context: Context) {
        if (!resumeInstallAfterPermission) return
        resumeInstallAfterPermission = false
        if (_state.value.download is DownloadState.Ready) install(context)
    }

    /** 關閉下載或安裝相關的對話框，回到閒置。 */
    fun dismissDownload() {
        resumeInstallAfterPermission = false
        _state.update { it.copy(download = DownloadState.Idle, installIssue = null) }
    }

    fun clearManualResult() = _state.update { it.copy(manualResult = null) }

    companion object {
        private const val CHECK_INTERVAL_MS = 60_000L
        private const val MAX_REDIRECTS = 5
        private const val DOWNLOAD_TIMEOUT_MS = 15_000
    }
}
