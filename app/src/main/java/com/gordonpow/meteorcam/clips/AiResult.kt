package com.gordonpow.meteorcam.clips

import com.gordonpow.meteorcam.encode.ClipMetadata

/** 片段的 AI 判斷結果。 */
enum class AiVerdict { METEOR, REJECTED, UNJUDGED }

/** @property bestScore 片段內事件的最高流星分數；沒有分數為 null。 */
data class AiResult(val verdict: AiVerdict, val bestScore: Float?)

/**
 * 由中繼資料算出片段的 AI 結果：
 * 任一事件 `accepted && !ml_skipped` 為流星；沒有中繼資料、沒有事件或全部 `ml_skipped` 為未判斷；其他為否決。
 */
fun aiResultOf(metadata: ClipMetadata?): AiResult {
    val events = metadata?.events.orEmpty()
    val best = events.mapNotNull { it.mlScore }.maxOrNull()
    val verdict = when {
        events.any { it.accepted && !it.mlSkipped } -> AiVerdict.METEOR
        events.all { it.mlSkipped } -> AiVerdict.UNJUDGED
        else -> AiVerdict.REJECTED
    }
    return AiResult(verdict, best)
}
