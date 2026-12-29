package com.vltd.automation

import com.vltd.automation.update.AppUpdateChecker
import com.vltd.automation.update.AppUpdateInfo
import com.vltd.automation.update.UpdateCheckResult
import com.vltd.automation.util.GpsBullBotHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsAccurately() {
        assertTrue(AppUpdateChecker.compareSemver("v1.1.0", "1.0.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("1.10.0", "1.2.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("2.0.0", "1.9.9") > 0)
        assertEquals(0, AppUpdateChecker.compareSemver("v1.1.0", "1.1.0"))
        assertTrue(AppUpdateChecker.compareSemver("1.0.0", "1.1.0") < 0)
    }

    @Test
    fun evaluatesVersionCodeAndSemverUpdateAvailability() {
        val remoteNewerCode = AppUpdateInfo(
            versionCode = 3,
            versionName = "1.2.0",
            title = "VLTD Automation v1.2.0",
            changelog = "Improved UX",
            apkDownloadUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.2.0/VLTD-Automation-v1.2.0.apk",
            apiAssetUrl = "",
            releaseHtmlUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/tag/v1.2.0"
        )
        val res1 = AppUpdateChecker.evaluateVersion("1.1.0", 2, remoteNewerCode)
        assertTrue(res1 is UpdateCheckResult.UpdateAvailable)

        val remoteSame = remoteNewerCode.copy(versionCode = 2, versionName = "1.1.0")
        val res2 = AppUpdateChecker.evaluateVersion("1.1.0", 2, remoteSame)
        assertTrue(res2 is UpdateCheckResult.UpToDate)
    }

    @Test
    fun validatesTrustedGitHubDownloadHosts() {
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.1.0/app.apk"))
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://api.github.com/repos/ddrchromebook-tech/VLTD/releases/assets/123"))
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://objects.githubusercontent.com/some/asset.apk"))
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/some/asset.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("http://github.com/ddrchromebook-tech/VLTD/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://evil.example.com/app.apk"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://user:pass@github.com/app.apk"))
    }

    @Test
    fun buildsValidGpsBullWhatsAppLookupUrl() {
        assertTrue(GpsBullBotHelper.isValidImei("864000082479879"))
        assertFalse(GpsBullBotHelper.isValidImei("123"))
        assertEquals(
            "https://wa.me/918796164767?text=864000082479879",
            GpsBullBotHelper.buildWhatsAppLookupUrl("864000082479879")
        )
    }
}
