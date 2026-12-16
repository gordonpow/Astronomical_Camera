package com.gordonpow.meteorcam.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed interface CheckResult {
    /** [release] 為 null 表示最新正式版沒有 apk，或還沒有正式版。 */
    data class Ok(val release: ReleaseInfo?) : CheckResult
    data object NotModified : CheckResult
    data class RateLimited(val untilMillis: Long) : CheckResult
    /** [message] 為繁體中文。 */
    data class Failed(val message: String) : CheckResult
}

/** 向 GitHub 查詢最新正式版（只回傳正式版，不含預發行與草稿）。 */
class UpdateChecker {

    /** 回傳結果與新的 ETag（沒有或 404 時為 null）。 */
    suspend fun check(etag: String?): Pair<CheckResult, String?> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", USER_AGENT)
                if (etag != null) setRequestProperty("If-None-Match", etag)
            }
            when (val code = conn.responseCode) {
                200 -> {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    CheckResult.Ok(parseRelease(body)) to conn.getHeaderField("ETag")
                }
                304 -> CheckResult.NotModified to etag
                404 -> CheckResult.Ok(null) to null
                403, 429 -> {
                    val reset = conn.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()
                    val retry = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                    CheckResult.RateLimited(rateLimitPauseUntil(reset, retry, System.currentTimeMillis())) to etag
                }
                else -> CheckResult.Failed("伺服器回應 $code") to etag
            }
        } catch (e: IOException) {
            CheckResult.Failed("無法連線：${e.message ?: e.javaClass.simpleName}") to etag
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        const val REPO_URL_PREFIX = "https://github.com/gordonpow/Astronomical_Camera/releases/download/"
        const val LATEST_URL = "https://api.github.com/repos/gordonpow/Astronomical_Camera/releases/latest"
        const val USER_AGENT = "MeteorCam-updater"
        private const val TIMEOUT_MS = 10_000
    }
}
