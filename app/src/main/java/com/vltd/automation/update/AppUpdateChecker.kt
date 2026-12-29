package com.vltd.automation.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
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
    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val VERSION_JSON_RAW_URL =
        "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/main/version.json"
    private const val VERSION_JSON_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/contents/version.json"

    private const val MAX_APK_BYTES = 80L * 1024L * 1024L
    private const val MIN_APK_BYTES = 1024L
    private const val MAX_REDIRECTS = 5
    private val downloadInProgress = AtomicBoolean(false)
    private val VERSION_TAG_REGEX = Regex("^[vV]?\\d+(\\.\\d+){0,3}$")
    private val TRUSTED_GITHUB_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    internal fun isTrustedDownloadUrl(urlStr: String): Boolean = runCatching {
        if (urlStr.any { it == '\\' || it.code < 32 }) return@runCatching false
        val url = URL(urlStr.trim())
        val host = url.host.lowercase()
        url.protocol.equals("https", ignoreCase = true) &&
            url.userInfo == null &&
            (url.port == -1 || url.port == 443) &&
            host in TRUSTED_GITHUB_HOSTS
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
        val rawTag = obj.optString("tag_name").trim()
        if (rawTag.isBlank() || !VERSION_TAG_REGEX.matches(rawTag)) return null

        val name = obj.optString("name").trim().ifBlank { "VLTD Automation $rawTag" }
        val body = obj.optString("body").trim().take(1500)
            .ifBlank { "New update available on GitHub Releases." }
        val htmlUrl = obj.optString("html_url").trim().ifBlank { RELEASES_HTML_URL }

        var apkDownloadUrl = ""
        var apiAssetUrl = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name")
                if (assetName.endsWith(".apk", ignoreCase = true)) {
                    val dlCandidate = asset.optString("browser_download_url").trim()
                    val apiCandidate = asset.optString("url").trim()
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
        val versionName = normalizeVersion(obj.optString("versionName"))
        val versionCode = obj.optInt("versionCode", 0)
        if (versionName.isBlank() && versionCode <= 0) return null

        val title = obj.optString("title").trim()
            .ifBlank { "VLTD Automation v$versionName" }
        val changelog = obj.optString("changelog").trim().take(1500)
            .ifBlank { "Bug fixes and automation improvements." }
        val apkCandidate = obj.optString("apkUrl").trim()
        val apkUrl = if (isTrustedDownloadUrl(apkCandidate)) apkCandidate else ""
        val releaseUrl = obj.optString("releaseUrl").trim().ifBlank { REPO_HTML_URL }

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

    suspend fun downloadUpdateApk(
        context: Context,
        info: AppUpdateInfo,
        githubToken: String = "",
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!downloadInProgress.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("An update download is already in progress."))
        }

        try {
            runCatching {
                val token = githubToken.trim()
                val targetUrl = when {
                    token.isNotBlank() && info.apiAssetUrl.isNotBlank() -> info.apiAssetUrl
                    info.apkDownloadUrl.isNotBlank() -> info.apkDownloadUrl
                    else -> error("No APK download link provided in this update.")
                }
                if (!isTrustedDownloadUrl(targetUrl)) {
                    throw SecurityException("Untrusted update download URL blocked.")
                }

                val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
                val safeVer = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val partFile = File(updatesDir, "VLTD-Automation-v$safeVer.apk.part")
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
                    if (totalBytes > MAX_APK_BYTES) {
                        error("Update file exceeds maximum allowed size (80 MB).")
                    }

                    var downloaded = 0L
                    var lastPct = -1
                    val buffer = ByteArray(16_384)

                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            while (true) {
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
                        error("Incomplete APK download ($downloaded/$totalBytes bytes). Please retry.")
                    }
                    if (downloaded < MIN_APK_BYTES || !hasZipMagicHeader(partFile) || !hasAndroidManifestInApk(partFile)) {
                        error("Downloaded file is not a valid APK package (check repo visibility or token).")
                    }
                    verifyDownloadedApkIdentity(context, partFile)

                    if (outFile.exists() && !outFile.delete()) {
                        error("Unable to replace previous update file.")
                    }
                    if (!partFile.renameTo(outFile)) {
                        partFile.copyTo(outFile, overwrite = true)
                        partFile.delete()
                    }
                    onProgress(100)
                    outFile
                } catch (t: Throwable) {
                    runCatching { partFile.delete() }
                    throw t
                } finally {
                    conn.disconnect()
                }
            }
        } finally {
            downloadInProgress.set(false)
        }
    }

    private fun openRedirectAwareConnection(
        urlStr: String,
        token: String,
        isGitHubAssetApi: Boolean
    ): HttpURLConnection {
        var currentUrl = urlStr.trim()
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            if (!isTrustedDownloadUrl(currentUrl)) {
                throw SecurityException("Untrusted update redirect URL blocked.")
            }
            val parsed = URL(currentUrl)
            val host = parsed.host.lowercase()
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "VLTD-Automation-Android")
                // Never forward Authorization header to CDN redirects!
                if (token.isNotBlank() && (host == "api.github.com" || host == "github.com" || host == "raw.githubusercontent.com")) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (isGitHubAssetApi && host == "api.github.com") {
                    setRequestProperty("Accept", "application/octet-stream")
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (loc.isEmpty()) error("Redirect without Location header")
                currentUrl = URL(parsed, loc).toString()
                redirects++
            } else {
                return conn
            }
        }
        error("Too many redirects while downloading APK")
    }

    private fun verifyDownloadedApkIdentity(context: Context, apkFile: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: error("Downloaded APK metadata could not be read.")
        if (archive.packageName != context.packageName) {
            throw SecurityException("Downloaded APK package mismatch (${archive.packageName}).")
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull() ?: return
        val expectedDigests = signingCertDigests(installed)
        val actualDigests = signingCertDigests(archive)
        if (expectedDigests.isNotEmpty() && (actualDigests.isEmpty() || expectedDigests != actualDigests)) {
            throw SecurityException("Downloaded APK signing certificate does not match installed app.")
        }
    }

    private fun signingCertDigests(info: PackageInfo): Set<String> {
        val md = MessageDigest.getInstance("SHA-256")
        val sigBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            val sigs = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            sigs?.map { it.toByteArray() }.orEmpty()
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
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        require(apkFile.exists() && apkFile.length() >= MIN_APK_BYTES) {
            "APK file is missing or incomplete."
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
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

    private fun httpGetString(urlStr: String, token: String): HttpResult {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "VLTD-Automation-Android")
                setRequestProperty("Accept", "application/vnd.github+json")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            try {
                val code = conn.responseCode
                val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.trim().orEmpty()
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val sb = StringBuilder()
                    val buf = CharArray(4096)
                    while (sb.length < 512 * 1024) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                }.orEmpty()
                HttpResult(code, body, remaining)
            } finally {
                conn.disconnect()
            }
        } catch (ex: Exception) {
            HttpResult(-1, "", "", ex.message ?: "Connection failed")
        }
    }

    private fun decodeGitHubContentsBase64(apiResponse: String): String = runCatching {
        val obj = JSONObject(apiResponse)
        val b64 = obj.optString("content").replace("\n", "").replace("\r", "")
        String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")
}
