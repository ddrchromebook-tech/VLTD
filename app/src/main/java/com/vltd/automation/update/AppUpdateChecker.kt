package com.vltd.automation.update

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val title: String,
    val changelog: String,
    val apkDownloadUrl: String,
    val apiAssetUrl: String,
    val releaseHtmlUrl: String
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult()
    data class PrivateRepoAuthRequired(val repoUrl: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdateChecker {

    const val GITHUB_OWNER = "ddrchromebook-tech"
    const val GITHUB_REPO = "VLTD"
    const val REPO_HTML_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO"
    const val RELEASES_HTML_URL = "$REPO_HTML_URL/releases"
    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val VERSION_JSON_RAW_URL =
        "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/main/version.json"
    private const val VERSION_JSON_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/contents/version.json"

    suspend fun checkForUpdate(
        currentVersionName: String,
        currentVersionCode: Int,
        githubToken: String = ""
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val token = githubToken.trim()

        // 1. Primary: GitHub Releases Latest API
        val releaseResp = httpGetString(RELEASES_LATEST_API, token)
        if (releaseResp.code == 200 && releaseResp.body.isNotBlank()) {
            val info = parseGitHubReleaseJson(releaseResp.body)
            if (info != null) {
                return@withContext evaluateVersion(
                    currentVersionName,
                    currentVersionCode,
                    info
                )
            }
        }

        // 2. Fallback: version.json on main branch (Contents API when token provided, else raw URL)
        val versionResp = if (token.isNotBlank()) {
            httpGetString(VERSION_JSON_API_URL, token)
        } else {
            httpGetString(VERSION_JSON_RAW_URL, "")
        }

        if (versionResp.code == 200 && versionResp.body.isNotBlank()) {
            val jsonText = if (token.isNotBlank()) {
                decodeGitHubContentsBase64(versionResp.body)
            } else {
                versionResp.body
            }
            val info = parseVersionJson(jsonText)
            if (info != null) {
                return@withContext evaluateVersion(
                    currentVersionName,
                    currentVersionCode,
                    info
                )
            }
        }

        // Handle private repo / unauthorized cleanly
        if ((releaseResp.code == 404 || releaseResp.code == 401 || releaseResp.code == 403) &&
            (versionResp.code == 404 || versionResp.code == 401 || versionResp.code == 403) &&
            token.isBlank()
        ) {
            return@withContext UpdateCheckResult.PrivateRepoAuthRequired(REPO_HTML_URL)
        }

        if (releaseResp.error != null && versionResp.error != null) {
            return@withContext UpdateCheckResult.Error(
                "Network error: ${releaseResp.error}"
            )
        }

        return@withContext UpdateCheckResult.Error(
            "Unable to fetch update info (Releases HTTP ${releaseResp.code}, version.json HTTP ${versionResp.code})."
        )
    }

    internal fun evaluateVersion(
        currentVersionName: String,
        currentVersionCode: Int,
        remote: AppUpdateInfo
    ): UpdateCheckResult {
        val newerByCode = remote.versionCode > 0 && remote.versionCode > currentVersionCode
        val newerBySemver = compareSemver(remote.versionName, currentVersionName) > 0
        return if (newerByCode || newerBySemver) {
            UpdateCheckResult.UpdateAvailable(remote)
        } else {
            UpdateCheckResult.UpToDate(
                currentVersion = normalizeVersion(currentVersionName),
                latestVersion = normalizeVersion(remote.versionName).ifBlank {
                    normalizeVersion(currentVersionName)
                }
            )
        }
    }

    internal fun parseGitHubReleaseJson(rawJson: String): AppUpdateInfo? = runCatching {
        val obj = JSONObject(rawJson)
        val tagName = obj.optString("tag_name").trim()
        if (tagName.isBlank()) return null

        val name = obj.optString("name").trim().ifBlank { "VLTD Automation $tagName" }
        val body = obj.optString("body").trim().ifBlank { "New update available on GitHub Releases." }
        val htmlUrl = obj.optString("html_url").trim().ifBlank { RELEASES_HTML_URL }

        var apkDownloadUrl = ""
        var apiAssetUrl = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val assetName = asset.optString("name")
                if (assetName.endsWith(".apk", ignoreCase = true)) {
                    apkDownloadUrl = asset.optString("browser_download_url").trim()
                    apiAssetUrl = asset.optString("url").trim()
                    break
                }
            }
        }

        AppUpdateInfo(
            versionCode = 0,
            versionName = normalizeVersion(tagName),
            title = name,
            changelog = body,
            apkDownloadUrl = apkDownloadUrl,
            apiAssetUrl = apiAssetUrl,
            releaseHtmlUrl = htmlUrl
        )
    }.getOrNull()

    internal fun parseVersionJson(rawJson: String): AppUpdateInfo? = runCatching {
        val obj = JSONObject(rawJson)
        val versionName = normalizeVersion(obj.optString("versionName"))
        val versionCode = obj.optInt("versionCode", 0)
        if (versionName.isBlank() && versionCode <= 0) return null

        val title = obj.optString("title").trim()
            .ifBlank { "VLTD Automation v$versionName" }
        val changelog = obj.optString("changelog").trim()
            .ifBlank { "Bug fixes and automation improvements." }
        val apkUrl = obj.optString("apkUrl").trim()
        val releaseUrl = obj.optString("releaseUrl").trim().ifBlank { REPO_HTML_URL }

        AppUpdateInfo(
            versionCode = versionCode,
            versionName = versionName,
            title = title,
            changelog = changelog,
            apkDownloadUrl = apkUrl,
            apiAssetUrl = "",
            releaseHtmlUrl = releaseUrl
        )
    }.getOrNull()

    fun normalizeVersion(version: String): String =
        version.trim().removePrefix("v").removePrefix("V")

    /**
     * Returns > 0 if [remote] > [current], 0 if equal, < 0 if older.
     */
    fun compareSemver(remote: String, current: String): Int {
        val rParts = parseVersionParts(remote)
        val cParts = parseVersionParts(current)
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv.compareTo(cv)
        }
        return 0
    }

    private fun parseVersionParts(version: String): List<Int> {
        val core = normalizeVersion(version).substringBefore('-').substringBefore('+')
        if (core.isBlank()) return emptyList()
        return core.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    suspend fun downloadUpdateApk(
        context: Context,
        info: AppUpdateInfo,
        githubToken: String = "",
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val token = githubToken.trim()
            val targetUrl = when {
                token.isNotBlank() && info.apiAssetUrl.isNotBlank() -> info.apiAssetUrl
                info.apkDownloadUrl.isNotBlank() -> info.apkDownloadUrl
                else -> error("No APK download link provided in this update.")
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val safeVer = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val outFile = File(updatesDir, "VLTD-Automation-v$safeVer.apk")

            val conn = openRedirectAwareConnection(
                urlStr = targetUrl,
                token = token,
                isGitHubAssetApi = token.isNotBlank() && targetUrl == info.apiAssetUrl
            )

            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    error("Download failed with HTTP $code")
                }

                val totalBytes = conn.contentLengthLong
                var downloaded = 0L
                val buffer = ByteArray(8192)

                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        var read: Int
                        var lastPct = -1
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }

                if (outFile.length() < 4) error("Downloaded APK is empty or corrupted.")
                val header = outFile.inputStream().use {
                    ByteArray(4).also { b -> it.read(b) }
                }
                val isZipApk = header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
                if (!isZipApk) {
                    outFile.delete()
                    error("Downloaded file is not a valid APK (check repo visibility or token).")
                }

                onProgress(100)
                outFile
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun openRedirectAwareConnection(
        urlStr: String,
        token: String,
        isGitHubAssetApi: Boolean
    ): HttpURLConnection {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "VLTD-Automation-Android")
                // Only send Authorization header to github.com / api.github.com (never to S3 redirect!)
                val host = URL(currentUrl).host.lowercase()
                if (token.isNotBlank() && (host == "api.github.com" || host == "github.com" || host == "raw.githubusercontent.com")) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (isGitHubAssetApi && host == "api.github.com") {
                    setRequestProperty("Accept", "application/octet-stream")
                }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) error("Redirect without Location header")
                currentUrl = URL(URL(currentUrl), loc).toString()
                redirects++
            } else {
                return conn
            }
        }
        error("Too many redirects while downloading APK")
    }

    private data class HttpResult(val code: Int, val body: String, val error: String? = null)

    private fun httpGetString(urlStr: String, token: String): HttpResult {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "VLTD-Automation-Android")
                setRequestProperty("Accept", "application/vnd.github+json")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                HttpResult(code, body)
            } finally {
                conn.disconnect()
            }
        } catch (ex: Exception) {
            HttpResult(-1, "", ex.message ?: "Connection failed")
        }
    }

    private fun decodeGitHubContentsBase64(apiResponse: String): String = runCatching {
        val obj = JSONObject(apiResponse)
        val b64 = obj.optString("content").replace("\n", "").replace("\r", "")
        String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")
}
