package com.gordonpow.meteorcam.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** GitHub 最新正式版的資訊（[version] 已去掉開頭的 v）。 */
data class ReleaseInfo(
    val version: String,
    val tag: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    /** asset 的 SHA-256（小寫十六進位）；GitHub 沒提供時為 null。 */
    val apkSha256: String? = null,
)

@Serializable
private data class GhAsset(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0,
    val digest: String? = null,
)

@Serializable
private data class GhRelease(
    @SerialName("tag_name") val tagName: String? = null,
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GhAsset> = emptyList(),
)

private val releaseJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** 去掉前後空白與開頭的 v／V，作為版本的正規化形式。 */
fun normalizeVersion(v: String): String = v.trim().removePrefix("v").removePrefix("V")

/**
 * 解析 GitHub releases/latest JSON：取 tag_name、name、body、html_url，
 * assets 中第一個名稱以 .apk 結尾（不分大小寫）者；沒有 apk、draft、prerelease 或格式錯誤時回傳 null。
 */
fun parseRelease(json: String): ReleaseInfo? {
    val r = runCatching { releaseJson.decodeFromString<GhRelease>(json) }.getOrNull() ?: return null
    if (r.draft || r.prerelease) return null
    val tag = r.tagName?.trim().orEmpty()
    if (tag.isEmpty()) return null
    val apk = r.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) } ?: return null
    val sha = apk.digest?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
        ?.substring(7)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    return ReleaseInfo(
        version = normalizeVersion(tag),
        tag = tag,
        name = r.name.orEmpty(),
        body = r.body.orEmpty(),
        htmlUrl = r.htmlUrl.orEmpty(),
        apkName = apk.name,
        apkUrl = apk.browserDownloadUrl,
        apkSize = apk.size,
        apkSha256 = sha,
    )
}

/**
 * 語意化版本比較，忽略開頭的 v／V 與 `+` 之後的 build metadata；數字逐段比較（缺段視為 0）。
 * 有 `-` 後綴（預發行）者小於同號無後綴；預發行後綴依 `.` 分段，數字段以數值比較，
 * 數字段小於文字段，文字段以字串比較。無法解析的核心段落視為 0。回傳負、0、正。
 */
fun compareVersions(a: String, b: String): Int {
    val (coreA, preA) = splitVersion(a)
    val (coreB, preB) = splitVersion(b)
    val n = maxOf(coreA.size, coreB.size)
    for (i in 0 until n) {
        val c = (coreA.getOrElse(i) { 0L }).compareTo(coreB.getOrElse(i) { 0L })
        if (c != 0) return c
    }
    if (preA == null && preB == null) return 0
    if (preA == null) return 1
    if (preB == null) return -1
    val ia = preA.split('.')
    val ib = preB.split('.')
    for (i in 0 until minOf(ia.size, ib.size)) {
        val x = ia[i]
        val y = ib[i]
        val nx = x.toLongOrNull()
        val ny = y.toLongOrNull()
        val c = when {
            nx != null && ny != null -> nx.compareTo(ny)
            nx != null -> -1
            ny != null -> 1
            else -> x.compareTo(y)
        }
        if (c != 0) return c
    }
    return ia.size.compareTo(ib.size)
}

private fun splitVersion(v: String): Pair<List<Long>, String?> {
    val s = normalizeVersion(v).substringBefore('+')
    val core = s.substringBefore('-')
    val pre = if (s.contains('-')) s.substringAfter('-') else null
    return core.split('.').map { it.trim().toLongOrNull() ?: 0L } to pre
}

enum class PromptDecision { SHOW, NONE }

/**
 * 決定是否跳出更新對話框。
 * - [release] 為 null 或不比 [currentVersion] 新 → NONE。
 * - [manual] → SHOW（忽略略過與稍後；偵測中也顯示）。
 * - 自動：偵測中、已略過、本次已稍後 → NONE；否則 SHOW。
 */
fun shouldPrompt(
    release: ReleaseInfo?,
    currentVersion: String,
    skippedVersion: String,
    snoozedVersion: String?,
    detecting: Boolean,
    manual: Boolean,
): PromptDecision {
    if (release == null || compareVersions(release.version, currentVersion) <= 0) return PromptDecision.NONE
    if (manual) return PromptDecision.SHOW
    if (detecting) return PromptDecision.NONE
    val v = normalizeVersion(release.version)
    if (v == normalizeVersion(skippedVersion) || v == snoozedVersion?.let(::normalizeVersion)) return PromptDecision.NONE
    return PromptDecision.SHOW
}

const val MIN_PAUSE_MS = 60_000L
const val DEFAULT_PAUSE_MS = 15 * 60_000L
const val MAX_PAUSE_MS = 60 * 60_000L

/**
 * 403／429 時的暫停截止時間（毫秒）：有 X-RateLimit-Reset（epoch 秒）用它；有 Retry-After（秒）用 now + 它；
 * 都沒有用 now + 15 分鐘。結果限制在 now + 60 秒 到 now + 1 小時之間。
 */
fun rateLimitPauseUntil(resetEpochSec: Long?, retryAfterSec: Long?, nowMillis: Long): Long {
    val raw = when {
        resetEpochSec != null -> resetEpochSec * 1000
        retryAfterSec != null -> nowMillis + retryAfterSec * 1000
        else -> nowMillis + DEFAULT_PAUSE_MS
    }
    return raw.coerceIn(nowMillis + MIN_PAUSE_MS, nowMillis + MAX_PAUSE_MS)
}

/** 取更新說明前 [max] 個字元；超過時加「…」，且不切斷 surrogate pair。 */
fun truncateBody(body: String, max: Int = 1000): String {
    if (body.length <= max) return body
    var end = max
    if (end > 0 && Character.isHighSurrogate(body[end - 1])) end--
    return body.substring(0, end) + "…"
}
