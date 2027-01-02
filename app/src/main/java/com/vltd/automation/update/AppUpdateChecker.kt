package com.vltd.automation.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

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

    private const val MAX_APK_BYTES = 80L * 1024L * 1024L
    private const val MIN_APK_BYTES = 1024L
    private const val MAX_REDIRECTS = 5
    private const val MAX_HTTP_RETRIES = 3
    private val REDIRECT_HTTP_CODES = setOf(301, 302, 303, 307, 308)
    private val downloadInProgress = AtomicBoolean(false)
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
     * Resolves the safest HTTPS fallback URL when a GitHub Release has no attached APK asset.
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
     * Removes previously downloaded APKs and partial files from cacheDir/updates.
     * Skips cleanup while an update download is actively running to avoid deleting `.part`/`.apk` files.
     */
    fun cleanupStaleUpdates(context: Context, keepFileName: String? = null) {
        if (downloadInProgress.get()) return
        cleanupStaleUpdatesUnchecked(context, keepFileName)
    }

    private fun cleanupStaleUpdatesUnchecked(context: Context, keepFileName: String? = null) {
        runCatching {
            val updatesDir = File(context.applicationContext.cacheDir, "updates")
            if (!updatesDir.exists() || !updatesDir.isDirectory) return
            updatesDir.listFiles().orEmpty().forEach { file ->
                if (file.isFile && (keepFileName == null || file.name != keepFileName)) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    suspend fun downloadUpdateApk(
        context: Context,
        info: AppUpdateInfo,
        githubToken: String = "",
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!downloadInProgress.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("An update download is already in progress."))
        }

        val appContext = context.applicationContext
        val activeConnection = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { activeConnection.getAndSet(null)?.disconnect() }
            }
        }

        var partFile: File? = null
        try {
            val token = githubToken.trim()
            val targetUrl = when {
                token.isNotBlank() && info.apiAssetUrl.isNotBlank() -> info.apiAssetUrl
                info.apkDownloadUrl.isNotBlank() -> info.apkDownloadUrl
                else -> error("No APK download link provided in this update.")
            }
            if (!isTrustedDownloadUrl(targetUrl)) {
                throw SecurityException("Untrusted update download URL blocked.")
            }

            cleanupStaleUpdatesUnchecked(appContext)

            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val safeVer = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "update" }
            val part = File(updatesDir, "VLTD-Automation-v$safeVer.apk.part")
            partFile = part
            val outFile = File(updatesDir, "VLTD-Automation-v$safeVer.apk")

            var lastFailure: Throwable? = null
            for (attempt in 0 until MAX_HTTP_RETRIES) {
                currentCoroutineContext().ensureActive()
                runCatching { part.delete() }
                var conn: HttpURLConnection? = null
                try {
                    conn = openRedirectAwareConnection(
                        urlStr = targetUrl,
                        token = token,
                        isGitHubAssetApi = token.isNotBlank() && targetUrl == info.apiAssetUrl,
                        activeConnection = activeConnection
                    )
                    currentCoroutineContext().ensureActive()
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        if (NetworkResilience.isTransientHttpStatus(code) && attempt + 1 < MAX_HTTP_RETRIES) {
                            lastFailure = IllegalStateException("Download failed with HTTP $code")
                            activeConnection.compareAndSet(conn, null)
                            runCatching { conn.disconnect() }
                            conn = null
                            delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_200L))
                            continue
                        }
                        error("Download failed with HTTP $code")
                    }
                    val totalBytes = conn.contentLengthLong
                    if (totalBytes > MAX_APK_BYTES) {
                        error("Update file exceeds maximum allowed size (80 MB).")
                    }
                    if (totalBytes <= 0L) {
                        onProgress(-1)
                    }

                    var downloaded = 0L
                    var lastPct = -1
                    val buffer = ByteArray(16_384)

                    conn.inputStream.use { input ->
                        FileOutputStream(part).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                downloaded += read
                                if (downloaded > MAX_APK_BYTES) {
                                    error("Update download exceeded maximum allowed size (80 MB).")
                                }
                                output.write(buffer, 0, read)
                                if (totalBytes > 0L) {
                                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }

                    if (totalBytes > 0L && downloaded != totalBytes) {
                        if (attempt + 1 < MAX_HTTP_RETRIES) {
                            lastFailure = IllegalStateException("Incomplete APK download ($downloaded/$totalBytes bytes).")
                            runCatching { part.delete() }
                            delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_200L))
                            continue
                        }
                        error("Incomplete APK download ($downloaded/$totalBytes bytes). Please retry.")
                    }
                    if (downloaded < MIN_APK_BYTES || !hasZipMagicHeader(part) || !hasAndroidManifestInApk(part)) {
                        error("Downloaded file is not a valid APK package (check repo visibility or token).")
                    }
                    verifyDownloadedApkIdentity(appContext, part)

                    if (!part.renameTo(outFile)) {
                        if (outFile.exists() && !outFile.delete()) {
                            error("Unable to replace previous update file.")
                        }
                        if (!part.renameTo(outFile)) {
                            try {
                                part.copyTo(outFile, overwrite = true)
                            } catch (t: Throwable) {
                                runCatching { outFile.delete() }
                                throw t
                            }
                            runCatching { part.delete() }
                        }
                    }
                    onProgress(100)
                    return@withContext Result.success(outFile)
                } catch (ce: CancellationException) {
                    runCatching { part.delete() }
                    throw ce
                } catch (t: Throwable) {
                    runCatching { part.delete() }
                    lastFailure = t
                    if (NetworkResilience.isTransientException(t) && attempt + 1 < MAX_HTTP_RETRIES) {
                        delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_200L))
                        continue
                    }
                    throw t
                } finally {
                    if (conn != null) {
                        activeConnection.compareAndSet(conn, null)
                        runCatching { conn.disconnect() }
                    }
                }
            }
            Result.failure(lastFailure ?: IllegalStateException("Update download failed after retries."))
        } catch (ce: CancellationException) {
            runCatching { partFile?.delete() }
            throw ce
        } catch (t: Throwable) {
            runCatching { partFile?.delete() }
            currentCoroutineContext().ensureActive()
            Result.failure(t)
        } finally {
            cancelHandle?.dispose()
            runCatching { activeConnection.getAndSet(null)?.disconnect() }
            downloadInProgress.set(false)
        }
    }

    private suspend fun openRedirectAwareConnection(
        urlStr: String,
        token: String,
        isGitHubAssetApi: Boolean,
        activeConnection: AtomicReference<HttpURLConnection?>
    ): HttpURLConnection {
        var currentUrl = urlStr.trim()
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            if (!isTrustedDownloadUrl(currentUrl)) {
                throw SecurityException("Untrusted update redirect URL blocked.")
            }
            val parsed = URL(currentUrl)
            val host = parsed.host.lowercase(Locale.ROOT)
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "VLTD-Automation-Android")
                // Strictly scope Authorization header to this repository's GitHub paths; never CDN redirects
                if (token.isNotBlank() && isRepoAuthEligible(parsed)) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (isGitHubAssetApi && host == "api.github.com") {
                    setRequestProperty("Accept", "application/octet-stream")
                }
            }
            activeConnection.set(conn)
            try {
                val code = conn.responseCode
                if (code in REDIRECT_HTTP_CODES) {
                    val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                    activeConnection.compareAndSet(conn, null)
                    conn.disconnect()
                    if (loc.isEmpty()) error("Redirect without Location header")
                    val resolved = UrlValidator.resolveAgainst(currentUrl, loc)
                    if (resolved.isBlank()) error("Invalid redirect Location header")
                    currentUrl = resolved
                    redirects++
                } else {
                    return conn
                }
            } catch (t: Throwable) {
                activeConnection.compareAndSet(conn, null)
                runCatching { conn.disconnect() }
                throw t
            }
        }
        error("Too many redirects while downloading APK")
    }

    private fun getInstalledPackageInfo(pm: PackageManager, packageName: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, flags)
        }

    private fun getArchivePackageInfo(pm: PackageManager, apkPath: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkPath, flags)
        }

    private fun verifyDownloadedApkIdentity(context: Context, apkFile: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Combine GET_SIGNING_CERTIFICATES and GET_SIGNATURES to work around AOSP #243324820
            // on Android 13/14 where getPackageArchiveInfo leaves signingInfo == null without GET_SIGNATURES.
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = getArchivePackageInfo(pm, apkFile.absolutePath, flags)
            ?: throw SecurityException("Downloaded APK metadata could not be read.")
        if (archive.packageName != context.packageName) {
            throw SecurityException("Downloaded APK package mismatch (${archive.packageName}).")
        }

        val installed = runCatching { getInstalledPackageInfo(pm, context.packageName, flags) }.getOrNull()
            ?: throw SecurityException("Unable to verify installed app signing identity.")

        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installed)
        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archive)
        if (archiveVersionCode <= installedVersionCode) {
            throw SecurityException(
                "Downloaded APK version ($archiveVersionCode) is not newer than installed ($installedVersionCode)."
            )
        }

        val expectedDigests = signingCertDigests(installed)
        val actualDigests = signingCertDigests(archive)
        if (expectedDigests.isEmpty() || actualDigests.isEmpty() || expectedDigests != actualDigests) {
            throw SecurityException("Downloaded APK signing certificate does not match installed app.")
        }
    }

    private fun signingCertDigests(info: PackageInfo): Set<String> {
        val md = MessageDigest.getInstance("SHA-256")
        val sigBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            val fromSigningInfo = if (signingInfo != null) {
                val sigs = if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() }
                        ?: signingInfo.signingCertificateHistory
                }
                sigs?.map { it.toByteArray() }.orEmpty()
            } else {
                emptyList()
            }
            if (fromSigningInfo.isNotEmpty()) {
                fromSigningInfo
            } else {
                @Suppress("DEPRECATION")
                info.signatures?.map { it.toByteArray() }.orEmpty()
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }.orEmpty()
        }
        return sigBytes.map { bytes ->
            md.reset()
            md.digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun hasAndroidManifestInApk(file: File): Boolean = runCatching {
        ZipFile(file).use { zip -> zip.getEntry("AndroidManifest.xml") != null }
    }.getOrDefault(false)

    private fun hasZipMagicHeader(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() < 4L) return@runCatching false
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(header) != 4) return@runCatching false
        }
        header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
    }.getOrDefault(false)

    fun canInstallPackages(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = "package:${context.packageName}".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val updatesDir = File(context.applicationContext.cacheDir, "updates").canonicalFile
        val canonicalApk = apkFile.canonicalFile
        val prefix = if (updatesDir.path.endsWith(File.separator)) updatesDir.path else "${updatesDir.path}${File.separator}"
        if (!canonicalApk.path.startsWith(prefix)) {
            throw SecurityException("APK file is outside updates cache directory.")
        }
        require(canonicalApk.exists() && canonicalApk.length() >= MIN_APK_BYTES) {
            "APK file is missing or incomplete."
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", canonicalApk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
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
