package com.vltd.automation.update

import android.content.Context
import android.util.Base64
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.util.NetworkResilience
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val title: String,
    val changelog: String,
    val apkDownloadUrl: String,
    val apiAssetUrl: String,
    val releaseHtmlUrl: String,
    val source: String = "GitHub Release"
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
    private const val REPO_PATH_PREFIX = "/$GITHUB_OWNER/$GITHUB_REPO/"
    private const val API_REPO_PATH_PREFIX = "/repos/$GITHUB_OWNER/$GITHUB_REPO/"
    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val VERSION_JSON_RAW_URL =
        "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/main/version.json"
    private const val VERSION_JSON_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/contents/version.json"

    private const val MAX_HTTP_RETRIES = 3
    private val VERSION_TAG_REGEX = Regex("^[vV]?\\d+(\\.\\d+){0,3}$")
    private val TRUSTED_CDN_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    private fun hasUnsafePathTraversal(rawPath: String): Boolean {
        val lower = rawPath.lowercase(Locale.ROOT)
        if (lower.contains('\\') ||
            lower.contains(';') ||
            lower.contains("%2e") ||
            lower.contains("%2f") ||
            lower.contains("%5c") ||
            lower.contains("%25") ||
            lower.contains("%00")
        ) {
            return true
        }
        val segments = rawPath.split('/')
        for (seg in segments) {
            if (seg == "." || seg == "..") return true
            if (seg.contains('%')) {
                val decoded = runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrNull() ?: return true
                if (decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) {
                    return true
                }
            }
        }
        return false
    }

    private fun normalizedPathOrNull(trimmedUrl: String, url: URL): String? {
        val rawPath = url.path.orEmpty()
        if (hasUnsafePathTraversal(rawPath)) return null
        val urlWithoutQueryOrFrag = trimmedUrl.substringBefore('#').substringBefore('?')
        val normalized = runCatching { URI(urlWithoutQueryOrFrag).normalize().rawPath.orEmpty() }.getOrNull()
            ?: return null
        if (hasUnsafePathTraversal(normalized)) return null
        return normalized
    }

    internal fun isTrustedDownloadUrl(urlStr: String): Boolean = runCatching {
        if (urlStr.any { it == '\\' || it.code < 32 || it.code == 127 }) return@runCatching false
        val trimmed = urlStr.trim()
        if (trimmed.isEmpty()) return@runCatching false
        val url = URL(trimmed)
        if (!url.protocol.equals("https", ignoreCase = true)) return@runCatching false
        val authority = url.authority.orEmpty()
        if (url.userInfo != null || authority.contains('@') || authority.endsWith(':')) return@runCatching false
        if (url.port != -1 && url.port != 443) return@runCatching false

        val host = url.host.lowercase(Locale.ROOT)
        val normalizedPath = normalizedPathOrNull(trimmed, url) ?: return@runCatching false

        when (host) {
            "github.com", "raw.githubusercontent.com" ->
                normalizedPath.startsWith(REPO_PATH_PREFIX, ignoreCase = true)
            "api.github.com" ->
                normalizedPath.startsWith(API_REPO_PATH_PREFIX, ignoreCase = true)
            in TRUSTED_CDN_HOSTS ->
                normalizedPath.startsWith("/") && normalizedPath.length > 1
            else -> false
        }
    }.getOrDefault(false)

    internal fun isTrustedReleaseHtmlUrl(urlStr: String): Boolean = runCatching {
        if (!UrlValidator.isSafeExternalHttpsUrl(urlStr)) return@runCatching false
        val trimmed = urlStr.trim()
        val url = URL(trimmed)
        val host = url.host.lowercase(Locale.ROOT)
        val normalizedPath = normalizedPathOrNull(trimmed, url) ?: return@runCatching false
        host == "github.com" && (
            normalizedPath.equals("/$GITHUB_OWNER/$GITHUB_REPO", ignoreCase = true) ||
                normalizedPath.startsWith(REPO_PATH_PREFIX, ignoreCase = true)
            )
    }.getOrDefault(false)

    internal fun isRepoAuthEligible(url: URL): Boolean = runCatching {
        if (!url.protocol.equals("https", ignoreCase = true)) return@runCatching false
        val authority = url.authority.orEmpty()
        if (url.userInfo != null || authority.contains('@') || authority.endsWith(':')) return@runCatching false
        if (url.port != -1 && url.port != 443) return@runCatching false
        val normalizedPath = normalizedPathOrNull(url.toString(), url) ?: return@runCatching false
        val host = url.host.lowercase(Locale.ROOT)
        (host == "api.github.com" && normalizedPath.startsWith(API_REPO_PATH_PREFIX, ignoreCase = true)) ||
            ((host == "github.com" || host == "raw.githubusercontent.com") &&
                normalizedPath.startsWith(REPO_PATH_PREFIX, ignoreCase = true))
    }.getOrDefault(false)

    suspend fun checkForUpdate(
        currentVersionName: String,
        currentVersionCode: Int,
        githubToken: String = ""
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val token = githubToken.trim()

        // 1. Primary: GitHub Releases Latest API
        val releaseResp = httpGetString(RELEASES_LATEST_API, token)
        if (releaseResp.code == 403 && releaseResp.rateLimitRemaining == "0") {
            return@withContext UpdateCheckResult.Error(
                "GitHub API rate limit reached (60/hr). Try later, add a token in Settings, or tap GitHub Releases."
            )
        }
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

        // 2. Fallback: version.json on main branch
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
        val isNewer = if (remote.versionCode > 0) {
            // Authoritative monotonic Android versionCode check (consistent with verifyDownloadedApkIdentity)
            remote.versionCode > currentVersionCode
        } else {
            compareSemver(remote.versionName, currentVersionName) > 0
        }
        return if (isNewer) {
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

    private fun JSONObject.optCleanString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    internal fun parseGitHubReleaseJson(rawJson: String): AppUpdateInfo? = runCatching {
        val obj = JSONObject(rawJson)
        val rawTag = obj.optCleanString("tag_name").trim()
        if (rawTag.isBlank() || !VERSION_TAG_REGEX.matches(rawTag)) return null

        val name = obj.optCleanString("name").trim().ifBlank { "VLTD Automation $rawTag" }
        val body = obj.optCleanString("body").trim().take(1500)
            .ifBlank { "New update available on GitHub Releases." }
        val htmlCandidate = obj.optCleanString("html_url").trim()
        val htmlUrl = if (isTrustedReleaseHtmlUrl(htmlCandidate)) htmlCandidate else RELEASES_HTML_URL

        var apkDownloadUrl = ""
        var apiAssetUrl = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optCleanString("name")
                if (assetName.endsWith(".apk", ignoreCase = true)) {
                    val dlCandidate = asset.optCleanString("browser_download_url").trim()
                    val apiCandidate = asset.optCleanString("url").trim()
                    if (isTrustedDownloadUrl(dlCandidate)) apkDownloadUrl = dlCandidate
                    if (isTrustedDownloadUrl(apiCandidate)) apiAssetUrl = apiCandidate
                    if (apkDownloadUrl.isNotBlank() || apiAssetUrl.isNotBlank()) break
                }
            }
        }

        AppUpdateInfo(
            versionCode = 0,
            versionName = normalizeVersion(rawTag),
            title = name,
            changelog = body,
            apkDownloadUrl = apkDownloadUrl,
            apiAssetUrl = apiAssetUrl,
            releaseHtmlUrl = htmlUrl,
            source = "GitHub Release"
        )
    }.getOrNull()

    internal fun parseVersionJson(rawJson: String): AppUpdateInfo? = runCatching {
        val obj = JSONObject(rawJson)
        val rawVersionName = obj.optCleanString("versionName").trim()
        if (rawVersionName.isNotBlank() && !VERSION_TAG_REGEX.matches(rawVersionName)) return null
        val versionName = normalizeVersion(rawVersionName)
        val versionCode = obj.optInt("versionCode", 0)
        if (versionName.isBlank() && versionCode <= 0) return null

        val title = obj.optCleanString("title").trim()
            .ifBlank { "VLTD Automation v$versionName" }
        val changelog = obj.optCleanString("changelog").trim().take(1500)
            .ifBlank { "Bug fixes and automation improvements." }
        val apkCandidate = obj.optCleanString("apkUrl").trim()
        val apkUrl = if (isTrustedDownloadUrl(apkCandidate)) apkCandidate else ""
        val releaseCandidate = obj.optCleanString("releaseUrl").trim()
        val releaseUrl = if (isTrustedReleaseHtmlUrl(releaseCandidate)) releaseCandidate else REPO_HTML_URL

        AppUpdateInfo(
            versionCode = versionCode,
            versionName = versionName,
            title = title,
            changelog = changelog,
            apkDownloadUrl = apkUrl,
            apiAssetUrl = "",
            releaseHtmlUrl = releaseUrl,
            source = "version.json"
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

    /**
     * Resolves the safest HTTPS download target to open in the user's browser so updates install
     * via the system browser/installer without declaring REQUEST_INSTALL_PACKAGES.
     */
    fun resolveBrowserDownloadUrl(info: AppUpdateInfo): String {
        val directApk = info.apkDownloadUrl.trim()
        if (directApk.isNotEmpty() &&
            isTrustedDownloadUrl(directApk) &&
            UrlValidator.isSafeExternalHttpsUrl(directApk)
        ) {
            return directApk
        }
        val releaseHtml = info.releaseHtmlUrl.trim()
        if (releaseHtml.isNotEmpty() && isTrustedReleaseHtmlUrl(releaseHtml)) {
            return releaseHtml
        }
        return RELEASES_HTML_URL
    }

    /**
     * Removes any leftover APK update cache files created by older versions (< v1.3.8).
     */
    fun cleanupStaleUpdates(context: Context) {
        runCatching {
            val updatesDir = File(context.applicationContext.cacheDir, "updates")
            if (!updatesDir.exists()) return
            updatesDir.listFiles().orEmpty().forEach { file ->
                if (file.isFile) runCatching { file.delete() }
            }
            if (updatesDir.listFiles().isNullOrEmpty()) {
                runCatching { updatesDir.delete() }
            }
        }
    }

    private data class HttpResult(
        val code: Int,
        val body: String,
        val rateLimitRemaining: String = "",
        val error: String? = null
    )

    private suspend fun httpGetString(urlStr: String, token: String): HttpResult {
        val activeConnection = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { activeConnection.getAndSet(null)?.disconnect() }
            }
        }
        try {
            var lastResult = HttpResult(-1, "", "", "Connection failed")
            for (attempt in 0 until MAX_HTTP_RETRIES) {
                currentCoroutineContext().ensureActive()
                lastResult = try {
                    val parsed = URL(urlStr)
                    val conn = (parsed.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10_000
                        readTimeout = 12_000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "VLTD-Automation-Android")
                        setRequestProperty("Accept", "application/vnd.github+json")
                        if (token.isNotBlank() && isRepoAuthEligible(parsed)) {
                            setRequestProperty("Authorization", "Bearer $token")
                        }
                    }
                    activeConnection.set(conn)
                    try {
                        val code = conn.responseCode
                        val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.trim().orEmpty()
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                            val sb = StringBuilder()
                            val buf = CharArray(4096)
                            while (sb.length < 512 * 1024) {
                                currentCoroutineContext().ensureActive()
                                val n = reader.read(buf)
                                if (n <= 0) break
                                sb.append(buf, 0, n)
                            }
                            sb.toString()
                        }.orEmpty()
                        HttpResult(code, body, remaining)
                    } finally {
                        activeConnection.compareAndSet(conn, null)
                        runCatching { conn.disconnect() }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    currentCoroutineContext().ensureActive()
                    HttpResult(-1, "", "", ex.message ?: "Connection failed")
                }

                val shouldRetry = (lastResult.code == -1 ||
                    (lastResult.code != 429 && NetworkResilience.isTransientHttpStatus(lastResult.code))) &&
                    attempt + 1 < MAX_HTTP_RETRIES
                if (!shouldRetry) return lastResult
                delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_000L))
            }
            return lastResult
        } finally {
            cancelHandle?.dispose()
            runCatching { activeConnection.getAndSet(null)?.disconnect() }
        }
    }

    internal fun decodeGitHubContentsBase64(apiResponse: String): String = runCatching {
        val obj = JSONObject(apiResponse)
        val b64 = obj.optCleanString("content").replace("\n", "").replace("\r", "")
        if (b64.isEmpty()) return@runCatching ""
        String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")
}
