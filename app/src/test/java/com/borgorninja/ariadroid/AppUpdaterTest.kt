package com.borgorninja.ariadroid

import com.borgorninja.ariadroid.update.compareSemver
import com.borgorninja.ariadroid.update.parseLatestRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun compareSemver_handlesPrefixesAndPatchBumps() {
        assertTrue(compareSemver("1.0.2", "1.0.3") < 0)
        assertTrue(compareSemver("v1.0.2", "v1.1.0") < 0)
        assertTrue(compareSemver("1.0.3", "2.0.0") < 0)
        assertEquals(0, compareSemver("v1.0.3", "1.0.3"))
        assertEquals(0, compareSemver("1.2", "1.2.0"))
        assertTrue(compareSemver("1.0.3", "1.0.2") > 0)
        assertTrue(compareSemver("1.0.3-beta1", "1.0.4") < 0)
    }

    @Test
    fun parseLatestRelease_prefersNamedReleaseApk() {
        val json = """
            {
              "tag_name": "v1.0.3",
              "draft": false,
              "prerelease": false,
              "body": "Added in-app updater",
              "html_url": "https://github.com/BorgorNinja/AriaDroid/releases/tag/v1.0.3",
              "assets": [
                {
                  "name": "AriaDroid-debug.apk",
                  "size": 12345,
                  "browser_download_url": "https://example.com/debug.apk"
                },
                {
                  "name": "AriaDroid-release.apk",
                  "size": 54321,
                  "browser_download_url": "https://example.com/AriaDroid-release.apk"
                }
              ]
            }
        """.trimIndent()

        val release = parseLatestRelease(json)
        assertNotNull(release)
        assertEquals("v1.0.3", release!!.tagName)
        assertEquals("1.0.3", release.versionName)
        assertEquals("AriaDroid-release.apk", release.assetName)
        assertEquals(54321L, release.assetSize)
        assertEquals("https://example.com/AriaDroid-release.apk", release.downloadUrl)
        assertEquals("Added in-app updater", release.releaseNotes)
    }

    @Test
    fun parseLatestRelease_fallsBackToFirstApkAsset() {
        val json = """
            {
              "tag_name": "v1.0.4",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "checksums.txt",
                  "size": 100,
                  "browser_download_url": "https://example.com/checksums.txt"
                },
                {
                  "name": "app-arm64.apk",
                  "size": 22222,
                  "browser_download_url": "https://example.com/app-arm64.apk"
                }
              ]
            }
        """.trimIndent()

        val release = parseLatestRelease(json)
        assertNotNull(release)
        assertEquals("app-arm64.apk", release!!.assetName)
        assertEquals("https://example.com/app-arm64.apk", release.downloadUrl)
    }

    @Test
    fun parseLatestRelease_ignoresDraftPrereleaseAndMissingApk() {
        val draftJson = """{"tag_name":"v1.0.4","draft":true,"assets":[{"name":"AriaDroid-release.apk","browser_download_url":"https://example.com/a.apk"}]}"""
        val preJson = """{"tag_name":"v1.0.4","prerelease":true,"assets":[{"name":"AriaDroid-release.apk","browser_download_url":"https://example.com/a.apk"}]}"""
        val noApkJson = """{"tag_name":"v1.0.4","draft":false,"prerelease":false,"assets":[{"name":"source.zip","browser_download_url":"https://example.com/s.zip"}]}"""

        assertNull(parseLatestRelease(draftJson))
        assertNull(parseLatestRelease(preJson))
        assertNull(parseLatestRelease(noApkJson))
    }
}
