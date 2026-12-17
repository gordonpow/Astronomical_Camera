package com.gordonpow.meteorcam.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateLogicTest {

    private fun rel(version: String) = ReleaseInfo(version, "v$version", "n", "b", "u", "a.apk", "x", 1)

    private fun json(
        tag: String = "v0.2.0", draft: Boolean = false, prerelease: Boolean = false,
        assets: String = """[{"name":"MeteorCam-v0.2.0.apk","browser_download_url":"https://github.com/x.apk","size":123,"digest":"sha256:ABCDEF"}]""",
        body: String = "\"notes\"",
    ) = """{"tag_name":"$tag","name":"V","body":$body,"html_url":"https://h","draft":$draft,"prerelease":$prerelease,"assets":$assets,"other":1}"""

    @Test fun compare_basic() {
        assertTrue(compareVersions("0.1.0", "0.2.0") < 0)
        assertTrue(compareVersions("0.10.0", "0.9.0") > 0)
        assertEquals(0, compareVersions("v1.0.0", "1.0.0"))
        assertEquals(0, compareVersions("V1.0", "1.0.0"))
        assertTrue(compareVersions("0.2.0-beta", "0.2.0") < 0)
        assertTrue(compareVersions("0.2.0", "0.2.0-beta") > 0)
        assertTrue(compareVersions("1", "1.0.1") < 0)
        assertEquals(0, compareVersions("1.0.0+abc", "1.0.0+def"))
    }

    @Test fun compare_prerelease() {
        assertTrue(compareVersions("1.0.0-beta.2", "1.0.0-beta.10") < 0)
        assertTrue(compareVersions("1.0.0-alpha", "1.0.0-beta") < 0)
        assertTrue(compareVersions("1.0.0-1", "1.0.0-alpha") < 0)
        assertTrue(compareVersions("1.0.0-beta", "1.0.0-beta.1") < 0)
    }

    @Test fun parse_ok() {
        val r = parseRelease(json())!!
        assertEquals("0.2.0", r.version)
        assertEquals("v0.2.0", r.tag)
        assertEquals("notes", r.body)
        assertEquals(123L, r.apkSize)
        assertEquals("abcdef", r.apkSha256)
        assertEquals("https://h", r.htmlUrl)
    }

    @Test fun parse_picksApkAmongAssets() {
        val a = """[{"name":"a.txt","browser_download_url":"u1","size":1},{"name":"B.APK","browser_download_url":"u2","size":2}]"""
        val r = parseRelease(json(assets = a))!!
        assertEquals("B.APK", r.apkName)
        assertEquals("u2", r.apkUrl)
        assertNull(r.apkSha256)
    }

    @Test fun parse_rejects() {
        assertNull(parseRelease(json(assets = "[]")))
        assertNull(parseRelease(json(assets = """[{"name":"a.zip","browser_download_url":"u","size":1}]""")))
        assertNull(parseRelease(json(prerelease = true)))
        assertNull(parseRelease(json(draft = true)))
        assertNull(parseRelease("not json"))
        assertNull(parseRelease("""{"assets":[]}"""))
    }

    @Test fun parse_nullBody() {
        assertEquals("", parseRelease(json(body = "null"))!!.body)
        assertNotNull(parseRelease(json(body = "null")))
    }

    private fun badge(
        available: ReleaseInfo?, current: String = "0.1.0", skipped: String = "", needsAction: Boolean = false,
    ) = shouldShowBadge(available, current, skipped, needsAction)

    @Test fun isNewer_rules() {
        assertTrue(isNewer("0.2.0", "0.1.0"))
        assertFalse(isNewer("0.1.0", "0.1.0"))
        assertFalse(isNewer("v0.1.0", "0.1.0"))
        assertFalse(isNewer("0.0.9", "0.1.0"))
    }

    @Test fun badge_rules() {
        assertTrue(badge(rel("0.2.0")))
        assertFalse(badge(null))
        assertFalse(badge(rel("0.1.0")))
        assertFalse(badge(rel("0.0.9")))
        assertFalse(badge(rel("0.2.0"), skipped = "0.2.0"))
        assertFalse(badge(rel("0.2.0"), skipped = "v0.2.0"))
        assertTrue(badge(rel("0.3.0"), skipped = "0.2.0"))
        assertTrue(badge(rel("0.2.0"), skipped = ""))
    }

    @Test fun badge_needsActionAlwaysShows() {
        assertTrue(badge(null, needsAction = true))
        assertTrue(badge(rel("0.2.0"), skipped = "0.2.0", needsAction = true))
    }

    @Test fun rateLimit_pause() {
        val now = 1_000_000_000L
        assertEquals(now + 600_000, rateLimitPauseUntil(now / 1000 + 600, null, now))
        assertEquals(now + 120_000, rateLimitPauseUntil(null, 120, now))
        assertEquals(now + 15 * 60_000, rateLimitPauseUntil(null, null, now))
        assertEquals(now + 3_600_000, rateLimitPauseUntil(now / 1000 + 86_400, null, now))
        assertEquals(now + 3_600_000, rateLimitPauseUntil(null, 99_999, now))
        assertEquals(now + 60_000, rateLimitPauseUntil(now / 1000 - 100, null, now))
        assertEquals(now + 60_000, rateLimitPauseUntil(null, 0, now))
    }

    @Test fun truncate() {
        assertEquals("abc", truncateBody("abc", 5))
        assertEquals("ab…", truncateBody("abcdef", 2))
        val s = "a" + "😀" + "b"
        assertEquals("a…", truncateBody(s, 2))
    }
}
