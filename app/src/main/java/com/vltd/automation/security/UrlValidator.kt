package com.vltd.automation.security

import java.net.URL

object UrlValidator {

    private const val VAHAN_HOST = "vahan.parivahan.gov.in"
    private const val PARIVAHAN_ROOT_DOMAIN = "parivahan.gov.in"
    private const val GPSBULL_PORTAL_HOST = "iotportal.gpsbull.com"
    private const val GPSBULL_PORTAL_PORT = 8443
    private const val GPSBULL_API_HOST = "bullaws.gpsbull.com"
    private const val GPSBULL_API_PORT = 63443

    private val URL_QUERY_OR_FRAGMENT_REGEX =
        Regex("""(https?://[^\s?#]+)[?#][^\s]*""", RegexOption.IGNORE_CASE)
    private val BEARER_TOKEN_REGEX =
        Regex("""(?i)(Bearer\s+)[A-Za-z0-9._\-+/=]+""")
    private val GITHUB_TOKEN_REGEX =
        Regex("""\b(gh[pousr]_[A-Za-z0-9_]{10,}|github_pat_[A-Za-z0-9_]{10,})\b""")
    private val LONG_NUMERIC_ID_REGEX =
        Regex("""(?<![A-Za-z0-9])\d{10,24}(?![A-Za-z0-9])""")
    private val LABELED_ICCID_REGEX =
        Regex("""(?i)\b(ICCID\s*[:=]\s*)([A-Za-z0-9]{10,24})\b""")

    private fun parseSafeHttpsUrl(urlStr: String?): URL? {
        val raw = urlStr ?: return null
        if (raw.any { it == '\\' || it.code < 32 || it.code == 127 }) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val url = URL(trimmed)
            if (!url.protocol.equals("https", ignoreCase = true)) return null
            if (url.userInfo != null) return null
            if (url.authority.orEmpty().contains('@')) return null
            val host = url.host.orEmpty()
            if (host.isEmpty() || host.any { it.isWhitespace() }) return null
            url
        }.getOrNull()
    }

    private fun isParivahanHost(host: String): Boolean {
        val lower = host.lowercase()
        if (lower == VAHAN_HOST) return true
        val suffix = ".$PARIVAHAN_ROOT_DOMAIN"
        return lower.endsWith(suffix) &&
            lower.length > suffix.length &&
            !lower.startsWith(".") &&
            !lower.contains("..")
    }

    fun isTrustedVahanUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        val portOk = url.port == -1 || url.port == 443
        return portOk && isParivahanHost(url.host)
    }

    fun isTrustedVahanDownloadUrl(urlStr: String?): Boolean = isTrustedVahanUrl(urlStr)

    fun isTrustedGpsBullUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        val host = url.host.lowercase()
        return (host == GPSBULL_PORTAL_HOST && url.port == GPSBULL_PORTAL_PORT) ||
            (host == GPSBULL_API_HOST && url.port == GPSBULL_API_PORT)
    }

    fun isTrustedGpsBullLoginOrigin(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        return url.host.equals(GPSBULL_PORTAL_HOST, ignoreCase = true) &&
            url.port == GPSBULL_PORTAL_PORT
    }

    fun isSafeExternalHttpsUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        return url.port == -1 || url.port == 443
    }

    fun resolveAgainst(baseUrl: String?, candidate: String?): String {
        val raw = candidate ?: return ""
        if (raw.any { it.code < 32 || it.code == 127 }) return ""
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("blob:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true)
        ) {
            return trimmed
        }
        val base = baseUrl?.trim().orEmpty()
        if (base.isNotEmpty()) {
            val resolved = runCatching { URL(URL(base), trimmed).toString() }.getOrNull()
            if (!resolved.isNullOrBlank()) return resolved
        }
        return runCatching { URL(trimmed).toString() }.getOrDefault("")
    }

    fun maskIdentifier(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= 4) return "****"
        return "****${trimmed.takeLast(4)}"
    }

    fun sanitizeForLog(text: String): String {
        if (text.isBlank()) return text
        var sanitized = URL_QUERY_OR_FRAGMENT_REGEX.replace(text) { m ->
            "${m.groupValues[1]}?[redacted]"
        }
        sanitized = BEARER_TOKEN_REGEX.replace(sanitized) { m ->
            "${m.groupValues[1]}[redacted]"
        }
        sanitized = GITHUB_TOKEN_REGEX.replace(sanitized, "[redacted]")
        sanitized = LABELED_ICCID_REGEX.replace(sanitized) { m ->
            "${m.groupValues[1]}${maskIdentifier(m.groupValues[2])}"
        }
        sanitized = LONG_NUMERIC_ID_REGEX.replace(sanitized) { m ->
            maskIdentifier(m.value)
        }
        return sanitized
    }
}
