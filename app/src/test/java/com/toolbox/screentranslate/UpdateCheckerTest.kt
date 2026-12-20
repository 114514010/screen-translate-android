package com.toolbox.screentranslate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun semverParsesAndCompares() {
        assertEquals(listOf(1, 2, 3), UpdateChecker.verTuple("v1.2.3"))
        assertEquals(listOf(0, 2, 0), UpdateChecker.verTuple("0.2"))
        assertTrue(UpdateChecker.isNewer("0.2.0", "0.1.1"))
        assertFalse(UpdateChecker.isNewer("0.1.1", "0.1.1"))
        assertFalse(UpdateChecker.isNewer("0.1.0", "0.1.1"))
        assertTrue(UpdateChecker.isNewer("0.10.0", "0.9.9"))
    }

    @Test
    fun assetNameIsStrict() {
        assertEquals("screentranslate-0.2.0-arm64.apk", UpdateChecker.assetName("0.2.0"))
        assertEquals(
            "screentranslate-0.2.0-arm64.apk",
            UpdateChecker.pickAsset(
                listOf("screentranslate-0.2.0-arm64.apk.sha256", "screentranslate-0.2.0-arm64.apk"),
                "0.2.0",
            ),
        )
        // 名字不完全一致就不挑（防止挂错包）
        assertNull(UpdateChecker.pickAsset(listOf("screentranslate-0.2.0.apk"), "0.2.0"))
    }

    @Test
    fun shaFromDigestOrBody() {
        assertEquals("abc123", UpdateChecker.expectSha("sha256:ABC123", null))
        assertEquals("def456", UpdateChecker.expectSha(null, "改动说明\nsha256: def456\n"))
        assertEquals("789", UpdateChecker.expectSha(null, "sha256=789"))
        assertNull(UpdateChecker.expectSha(null, "没有校验和"))
        assertNull(UpdateChecker.expectSha("", ""))
    }

    @Test
    fun onlyGithubHttpsAllowed() {
        assertTrue(UpdateChecker.urlAllowed(
            "https://github.com/114514010/screen-translate-android/releases/download/v0.2.0/x.apk"))
        assertTrue(UpdateChecker.urlAllowed("https://objects.githubusercontent.com/a.apk"))
        assertFalse(UpdateChecker.urlAllowed("http://github.com/a.apk"))
        assertFalse(UpdateChecker.urlAllowed("https://evil.example.com/a.apk"))
        assertFalse(UpdateChecker.urlAllowed("https://github.com.evil.com/a.apk"))
        assertFalse(UpdateChecker.urlAllowed("ftp://github.com/a.apk"))
    }

    @Test
    fun sha256MatchesFile() {
        val f = java.io.File.createTempFile("apk", ".bin")
        try {
            f.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertEquals(
                "9f64a747e1b97f131fabb6b447296c9b6f0201e79fb3c5356e6c77e89b6a806a",
                UpdateChecker.sha256(f),
            )
        } finally {
            f.delete()
        }
    }
}
