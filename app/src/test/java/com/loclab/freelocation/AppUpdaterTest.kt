package com.loclab.freelocation

import com.loclab.freelocation.util.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun versionComparisonIsNumericPerSegment() {
        assertTrue(AppUpdater.isNewer("1.6.1", "1.6.0"))
        assertTrue(AppUpdater.isNewer("v1.6.10", "1.6.9"))
        assertTrue(AppUpdater.isNewer("1.7", "1.6.9"))
        assertTrue(AppUpdater.isNewer("2.0.0", "1.99.99"))
        assertFalse(AppUpdater.isNewer("1.6.0", "1.6.0"))
        assertFalse(AppUpdater.isNewer("1.6", "1.6.0"))
        assertFalse(AppUpdater.isNewer("1.5.9", "1.6.0"))
        assertFalse(AppUpdater.isNewer("1.6.0-beta", "1.6.0"))
    }

    private fun release(assets: String, extra: String = "") = """
        {"tag_name":"v1.6.1","html_url":"https://github.com/${AppUpdater.REPO}/releases/tag/v1.6.1",
         "body":"## LocLab 1.6.1\n- fix","draft":false,"prerelease":false $extra,
         "assets":[$assets]}
    """.trimIndent()

    @Test
    fun parsesApkAssetWithDigest() {
        val json = release(
            """{"name":"LocLab-1.6.1.apk","size":3263577,
                "browser_download_url":"https://github.com/${AppUpdater.REPO}/releases/download/v1.6.1/LocLab-1.6.1.apk",
                "digest":"sha256:0BEC2CA5"}"""
        )
        val info = AppUpdater.parseRelease(json)
        assertNotNull(info)
        requireNotNull(info)
        assertEquals("1.6.1", info.versionName)
        assertEquals("LocLab-1.6.1.apk", info.apkName)
        assertEquals(3263577L, info.apkSize)
        assertEquals("0bec2ca5", info.sha256)
    }

    @Test
    fun ignoresNonApkAndForeignUrls() {
        val zipOnly = release(
            """{"name":"source.zip","browser_download_url":"https://github.com/${AppUpdater.REPO}/releases/download/v1.6.1/source.zip"}"""
        )
        assertNull(AppUpdater.parseRelease(zipOnly))
        val foreign = release(
            """{"name":"LocLab.apk","browser_download_url":"https://example.com/LocLab.apk"}"""
        )
        assertNull(AppUpdater.parseRelease(foreign))
    }

    @Test
    fun missingDigestIsAllowedButNull() {
        val json = release(
            """{"name":"LocLab-1.6.1.apk","browser_download_url":"https://github.com/${AppUpdater.REPO}/releases/download/v1.6.1/LocLab-1.6.1.apk"}"""
        )
        assertNull(AppUpdater.parseRelease(json)!!.sha256)
    }

    @Test
    fun prereleaseIsIgnored() {
        val json = release(
            """{"name":"LocLab-1.6.1.apk","browser_download_url":"https://github.com/${AppUpdater.REPO}/releases/download/v1.6.1/LocLab-1.6.1.apk"}""",
            extra = ""
        ).replace("\"prerelease\":false", "\"prerelease\":true")
        assertNull(AppUpdater.parseRelease(json))
    }
}
