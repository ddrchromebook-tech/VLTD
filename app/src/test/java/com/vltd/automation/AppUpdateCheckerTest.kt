package com.vltd.automation

import com.vltd.automation.update.AppUpdateChecker
import com.vltd.automation.update.AppUpdateInfo
import com.vltd.automation.update.UpdateCheckResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsAccurately() {
        assertTrue(AppUpdateChecker.compareSemver("v1.0.1", "1.0.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("1.10.0", "1.2.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("2.0.0", "1.9.9") > 0)
        assertEquals(0, AppUpdateChecker.compareSemver("v1.0.0", "1.0.0"))
        assertTrue(AppUpdateChecker.compareSemver("1.0.0", "1.0.1") < 0)
    }

    @Test
    fun evaluatesVersionCodeAndSemverUpdateAvailability() {
        val remoteNewerCode = AppUpdateInfo(
            versionCode = 2,
            versionName = "1.0.1",
            title = "VLTD Automation v1.0.1",
            changelog = "Added update checker",
            apkDownloadUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/download/v1.0.1/VLTD-Automation-v1.0.1.apk",
            apiAssetUrl = "",
            releaseHtmlUrl = "https://github.com/ddrchromebook-tech/VLTD/releases/tag/v1.0.1"
        )
        val res1 = AppUpdateChecker.evaluateVersion("1.0.0", 1, remoteNewerCode)
        assertTrue(res1 is UpdateCheckResult.UpdateAvailable)

        val remoteSame = remoteNewerCode.copy(versionCode = 1, versionName = "1.0.0")
        val res2 = AppUpdateChecker.evaluateVersion("1.0.0", 1, remoteSame)
        assertTrue(res2 is UpdateCheckResult.UpToDate)
    }
}
