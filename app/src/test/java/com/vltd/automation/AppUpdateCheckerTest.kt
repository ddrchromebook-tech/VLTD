package com.vltd.automation

import com.vltd.automation.update.AppUpdateChecker
import com.vltd.automation.update.AppUpdateInfo
import com.vltd.automation.update.UpdateCheckResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class AppUpdateCheckerTest {

    @Test
    fun normalizesAndComparesSemanticVersions() {
        assertEquals("1.2.0", AppUpdateChecker.normalizeVersion(" v1.2.0 "))
        assertEquals("2.0.1", AppUpdateChecker.normalizeVersion("V2.0.1"))

        assertTrue(AppUpdateChecker.compareSemver("v1.1.0", "1.0.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("1.10.0", "1.2.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("2.0.0", "1.9.9") > 0)
        assertTrue(AppUpdateChecker.compareSemver("1.2.0.1", "1.2.0") > 0)
        assertEquals(0, AppUpdateChecker.compareSemver("v1.2", "1.2.0.0"))
        assertEquals(0, AppUpdateChecker.compareSemver("1.2.0-rc1", "1.2.0"))
        assertTrue(AppUpdateChecker.compareSemver("1.0.0", "1.1.0") < 0)
    }

    @Test
    fun evaluatesVersionCodeSemverEqualAndDowngrade() {
        val base = AppUpdateInfo(
            versionCode = 3,
            versionName = "1.2.0",
            title = "VLTD Automation v1.2.0",
            changelog = "Improved UX",
            apkDownloadUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/VLTD-Automation-v1.2.0.apk",
            apiAssetUrl = "",
            releaseHtmlUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/tag/v1.2.0"
        )

        // Code-only bump
        assertTrue(AppUpdateChecker.evaluateVersion("1.2.0", 2, base) is UpdateCheckResult.UpdateAvailable)
        // Semver-only bump when remote versionCode is 0 (GitHub Release API)
        assertTrue(
            AppUpdateChecker.evaluateVersion("1.1.0", 2, base.copy(versionCode = 0)) is UpdateCheckResult.UpdateAvailable
        )
        // Same version -> UpToDate
        assertTrue(
            AppUpdateChecker.evaluateVersion("1.2.0", 3, base) is UpdateCheckResult.UpToDate
        )
        // Downgrade -> UpToDate (never prompts rollback)
        assertTrue(
            AppUpdateChecker.evaluateVersion("1.3.0", 4, base) is UpdateCheckResult.UpToDate
        )
        // Same or older versionCode with bumped semver -> UpToDate (consistent with verifyDownloadedApkIdentity)
        assertTrue(
            AppUpdateChecker.evaluateVersion("1.1.0", 3, base.copy(versionCode = 3, versionName = "1.4.0")) is UpdateCheckResult.UpToDate
        )
        assertTrue(
            AppUpdateChecker.evaluateVersion("1.1.0", 4, base.copy(versionCode = 3, versionName = "2.0.0")) is UpdateCheckResult.UpToDate
        )
    }

    @Test
    fun parsesGitHubReleaseJsonAndPicksApkAssetWithTruncation() {
        val longBody = "X".repeat(2000)
        val raw = """
            {
              "tag_name": "v1.2.0",
              "name": "",
              "body": "$longBody",
              "html_url": "https://github.com/ddrchromebook-tech/VLTD/releases/tag/v1.2.0",
              "assets": [
                {
                  "name": "checksums.txt",
                  "browser_download_url": "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/checksums.txt",
                  "url": "https://api.github.com/repos/ddrchromebook-tech/VLTD/releases/assets/1"
                },
                {
                  "name": "VLTD-Automation-v1.2.0.apk",
                  "browser_download_url": "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/VLTD-Automation-v1.2.0.apk",
                  "url": "https://api.github.com/repos/ddrchromebook-tech/VLTD/releases/assets/2"
                }
              ]
            }
        """.trimIndent()

        val info = AppUpdateChecker.parseGitHubReleaseJson(raw)
        assertNotNull(info)
        info!!
        assertEquals("1.2.0", info.versionName)
        assertEquals("VLTD Automation v1.2.0", info.title)
        assertEquals(1500, info.changelog.length)
        assertEquals(
            "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/VLTD-Automation-v1.2.0.apk",
            info.apkDownloadUrl
        )
        assertEquals(
            "https://api.github.com/repos/ddrchromebook-tech/VLTD/releases/assets/2",
            info.apiAssetUrl
        )
        assertEquals(
            "https://github.com/ddrchromebook-tech/VLTD/releases/tag/v1.2.0",
            info.releaseHtmlUrl
        )
    }

    @Test
    fun rejectsInvalidTagsAndSanitizesUntrustedUrlsInReleaseJson() {
        assertNull(AppUpdateChecker.parseGitHubReleaseJson("""{"tag_name":"not-a-version"}"""))
        assertNull(AppUpdateChecker.parseGitHubReleaseJson("{broken json"))

        val untrusted = """
            {
              "tag_name": "v1.3.0",
              "html_url": "https://evil.example.com/phish",
              "assets": [
                {
                  "name": "fake.apk",
                  "browser_download_url": "https://github.com/attacker/evil/releases/download/v1.3.0/fake.apk",
                  "url": "https://api.github.com/repos/attacker/evil/releases/assets/99"
                }
              ]
            }
        """.trimIndent()

        val info = AppUpdateChecker.parseGitHubReleaseJson(untrusted)
        assertNotNull(info)
        info!!
        assertEquals("", info.apkDownloadUrl)
        assertEquals("", info.apiAssetUrl)
        assertEquals(AppUpdateChecker.RELEASES_HTML_URL, info.releaseHtmlUrl)
    }

    @Test
    fun parsesVersionJsonAndEnforcesValidation() {
        val valid = """
            {
              "versionCode": 3,
              "versionName": "1.2.0",
              "apkUrl": "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/app.apk",
              "releaseUrl": "https://github.com/ddrchromebook-tech/VLTD/releases/latest"
            }
        """.trimIndent()

        val info = AppUpdateChecker.parseVersionJson(valid)
        assertNotNull(info)
        info!!
        assertEquals(3, info.versionCode)
        assertEquals("1.2.0", info.versionName)
        assertEquals("VLTD Automation v1.2.0", info.title)
        assertTrue(info.changelog.isNotBlank())
        assertEquals(
            "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/app.apk",
            info.apkDownloadUrl
        )
        assertEquals(
            "https://github.com/ddrchromebook-tech/VLTD/releases/latest",
            info.releaseHtmlUrl
        )

        val badUrls = """
            {
              "versionCode": 4,
              "versionName": "1.3.0",
              "apkUrl": "https://github.com/other/repo/raw/main/evil.apk",
              "releaseUrl": "intent://evil#Intent;end"
            }
        """.trimIndent()
        val info2 = AppUpdateChecker.parseVersionJson(badUrls)
        assertNotNull(info2)
        assertEquals("", info2!!.apkDownloadUrl)
        assertEquals(AppUpdateChecker.REPO_HTML_URL, info2.releaseHtmlUrl)

        assertNull(AppUpdateChecker.parseVersionJson("""{"versionCode":4,"versionName":"1.2.0/../../bad"}"""))
        assertNull(AppUpdateChecker.parseVersionJson("""{"versionCode":0,"versionName":""}"""))
        assertNull(AppUpdateChecker.parseVersionJson("not-json"))
    }

    @Test
    fun validatesTrustedGitHubDownloadUrlsStrictly() {
        assertTrue(
            AppUpdateChecker.isTrustedDownloadUrl(
                "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/app.apk"
            )
        )
        assertTrue(
            AppUpdateChecker.isTrustedDownloadUrl(
                "https://github.com:443/ddrchromebook-tech/VLTD/raw/main/app.apk"
            )
        )
        assertTrue(
            AppUpdateChecker.isTrustedDownloadUrl(
                "https://api.github.com/repos/ddrchromebook-tech/VLTD/releases/assets/123"
            )
        )
        assertTrue(
            AppUpdateChecker.isTrustedDownloadUrl(
                "https://raw.githubusercontent.com/ddrchromebook-tech/VLTD/main/app.apk"
            )
        )
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://objects.githubusercontent.com/some/asset.apk"))
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset-1/app.apk?X-Amz-Signature=abc+123&sv=2024"))
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/some/asset.apk"))

        // Reject arbitrary other GitHub repos & path traversal (literal, partial, double-encoded, matrix)
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/other-owner/other-repo/releases/download/v1/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://api.github.com/repos/other-owner/other-repo/releases/assets/1"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://raw.githubusercontent.com/other-owner/other-repo/main/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/../../other/evil/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/%2e%2e/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/%2e./%2e./other/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/.%2e/.%2e/other/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/..%2f..%2fother/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/%2f../other/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/%252e%252e/other/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/..;/other/evil.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/releases/./download/v1/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://objects.githubusercontent.com/"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://objects.githubusercontent.com/../evil.apk"))

        // Reject non-HTTPS, userInfo, non-443 ports, empty port colon, control chars, backslashes, lookalike domains
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("http://github.com/ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://user:pass@github.com/ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com:8443/ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com:/ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com\\ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/app.apk\n"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://github.com.evil.example/ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://evil.example.com/app.apk"))
    }

    @Test
    fun validatesTrustedReleaseHtmlUrls() {
        assertTrue(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/ddrchromebook-tech/VLTD"))
        assertTrue(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/ddrchromebook-tech/VLTD/releases/latest"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/other/repo/releases"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/ddrchromebook-tech/VLTD/../../other/repo"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/ddrchromebook-tech/VLTD/%2e./%2e./other/repo"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/ddrchromebook-tech/VLTD/..%2f..%2fother/repo"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("https://github.com/ddrchromebook-tech/VLTD/..;/other/repo"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("http://github.com/ddrchromebook-tech/VLTD/releases"))
        assertFalse(AppUpdateChecker.isTrustedReleaseHtmlUrl("tel:9999999999"))
    }

    @Test
    fun enforcesStrictRepoAuthEligibility() {
        assertTrue(AppUpdateChecker.isRepoAuthEligible(URL("https://api.github.com/repos/ddrchromebook-tech/VLTD/releases/latest")))
        assertTrue(AppUpdateChecker.isRepoAuthEligible(URL("https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.3.3/app.apk")))
        assertTrue(AppUpdateChecker.isRepoAuthEligible(URL("https://raw.githubusercontent.com/ddrchromebook-tech/VLTD/main/version.json")))

        // Never send Authorization header to CDN redirect hosts, other repos, non-HTTPS, non-443, or traversal paths
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://objects.githubusercontent.com/some/asset.apk")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://release-assets.githubusercontent.com/some/asset.apk")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://api.github.com/repos/other/repo/releases/latest")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://github.com/ddrchromebook-tech/VLTD/%2e./%2e./other/repo")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://api.github.com/repos/ddrchromebook-tech/VLTD/..%2fother")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("http://api.github.com/repos/ddrchromebook-tech/VLTD/releases/latest")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://api.github.com:8443/repos/ddrchromebook-tech/VLTD/releases/latest")))
        assertFalse(AppUpdateChecker.isRepoAuthEligible(URL("https://user@api.github.com/repos/ddrchromebook-tech/VLTD/releases/latest")))
    }

    @Test
    fun handlesExplicitJsonNullFieldsCleanly() {
        val releaseWithNulls = """
            {
              "tag_name": "v1.4.0",
              "name": null,
              "body": null,
              "html_url": null,
              "assets": []
            }
        """.trimIndent()
        val relInfo = AppUpdateChecker.parseGitHubReleaseJson(releaseWithNulls)
        assertNotNull(relInfo)
        relInfo!!
        assertEquals("VLTD Automation v1.4.0", relInfo.title)
        assertEquals("New update available on GitHub Releases.", relInfo.changelog)
        assertEquals(AppUpdateChecker.RELEASES_HTML_URL, relInfo.releaseHtmlUrl)

        val versionWithNulls = """
            {
              "versionCode": 11,
              "versionName": "1.4.0",
              "title": null,
              "changelog": null,
              "apkUrl": null,
              "releaseUrl": null
            }
        """.trimIndent()
        val verInfo = AppUpdateChecker.parseVersionJson(versionWithNulls)
        assertNotNull(verInfo)
        verInfo!!
        assertEquals("VLTD Automation v1.4.0", verInfo.title)
        assertEquals("Bug fixes and automation improvements.", verInfo.changelog)
        assertEquals("", verInfo.apkDownloadUrl)
        assertEquals(AppUpdateChecker.REPO_HTML_URL, verInfo.releaseHtmlUrl)
    }

    @Test
    fun resolvesSafeBrowserDownloadUrlWithFallbacks() {
        val direct = AppUpdateInfo(
            versionCode = 15,
            versionName = "1.3.8",
            title = "VLTD Automation v1.3.8",
            changelog = "Security hardening",
            apkDownloadUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.3.8/VLTD-Automation-v1.3.8.apk",
            apiAssetUrl = "",
            releaseHtmlUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/tag/v1.3.8"
        )
        assertEquals(direct.apkDownloadUrl, AppUpdateChecker.resolveBrowserDownloadUrl(direct))

        // Untrusted APK URL falls back to trusted releaseHtmlUrl
        val badApk = direct.copy(apkDownloadUrl = "https://evil.example.com/app.apk")
        assertEquals(direct.releaseHtmlUrl, AppUpdateChecker.resolveBrowserDownloadUrl(badApk))

        // Untrusted both falls back to RELEASES_HTML_URL
        val badBoth = direct.copy(
            apkDownloadUrl = "http://github.com/ddrchromebook-tech/VLTD/releases/download/v1.3.8/app.apk",
            releaseHtmlUrl = "https://evil.example.com/releases"
        )
        assertEquals(AppUpdateChecker.RELEASES_HTML_URL, AppUpdateChecker.resolveBrowserDownloadUrl(badBoth))
    }
}
