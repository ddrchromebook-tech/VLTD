package com.vltd.automation.security

import java.net.URL
import java.util.Locale

object UrlValidator {

    private const val VAHAN_HOST = "vahan.parivahan.gov.in"
    private const val PARIVAHAN_ROOT_DOMAIN = "parivahan.gov.in"
    private const val GPSBULL_PORTAL_HOST = "iotportal.gpsbull.com"
    private const val GPSBULL_PORTAL_PORT = 8443
    private const val GPSBULL_API_HOST = "bullaws.gpsbull.com"
    private const val GPSBULL_API_PORT = 63443
    private const val MAX_PDF_DATA_URL_BASE64_CHARS = 21 * 1024 * 1024

    // Strict RFC 1123 ASCII DNS hostname (rejects %, ;, Unicode/IDN homographs, IPv6 brackets, empty/hyphen-bounded labels)
    private val VALID_DNS_HOSTNAME_REGEX =
        Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$""")
    private val ALL_DIGITS_REGEX = Regex("""^\d+$""")
    private val PDF_DATA_URL_HEADER_REGEX =
        Regex("""^data:application/pdf(?:;[a-z0-9_.+-]+=[a-z0-9_.+-]+)*;base64$""")

    private val URL_USERINFO_REGEX =
        Regex("""(https?://)([^/\s?#]+)@""", RegexOption.IGNORE_CASE)
    private val URL_QUERY_OR_FRAGMENT_REGEX =
        Regex("""(https?://[^\s?#]+)[?#][^\s]*""", RegexOption.IGNORE_CASE)
    private val BEARER_TOKEN_REGEX =
        Regex("""(?i)(Bearer\s+)[A-Za-z0-9._\-+/=]+""")
    private val GITHUB_TOKEN_REGEX =
        Regex("""\b(gh[pousr]_[A-Za-z0-9_]{10,}|github_pat_[A-Za-z0-9_]{10,})\b""")
    private val ACTV_CODE_REGEX =
        Regex("""(?i)\b(ACTV(?:[ \t]+(?:code|pin|otp))?[ \t]*[,:=][ \t]*|ACTV[ \t]+)(\d{6})(?![0-9])""")
    private val UNLABELED_HEX_ICCID_REGEX =
        Regex("""(?<![A-Za-z0-9])(89\d{16,20}[A-Fa-f])(?![A-Za-z0-9])""")
    private val LONG_NUMERIC_ID_REGEX =
        Regex("""(?<![A-Za-z0-9])\d{10,24}(?![A-Za-z0-9])""")
    private val LABELED_ICCID_REGEX =
        Regex("""(?i)\b(ICCID\s*[:=]\s*)([A-Za-z0-9]{10,24})\b""")

    private fun hasDisallowedUrlChars(raw: String): Boolean =
        raw.any { it == '\\' || it.code < 32 || it.code == 127 }

    private fun isValidAsciiDnsHost(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT)
        return lower.isNotEmpty() &&
            lower.length <= 253 &&
            VALID_DNS_HOSTNAME_REGEX.matches(lower)
    }

    private fun hasUnsafePathTraversal(path: String): Boolean {
        val lower = path.lowercase(Locale.ROOT)
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") ||
            lower.contains("%25") || lower.contains("%00") || lower.contains('\\')
        ) {
            return true
        }
        return lower.split('/').any { seg ->
            val cleanSeg = seg.substringBefore(';')
            cleanSeg == "." || cleanSeg == ".."
        }
    }

    private fun parseSafeHttpsUrl(urlStr: String?): URL? {
        val raw = urlStr ?: return null
        if (hasDisallowedUrlChars(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val url = URL(trimmed)
            if (!url.protocol.equals("https", ignoreCase = true)) return null
            if (url.userInfo != null) return null
            val authority = url.authority.orEmpty()
            if (authority.contains('@') || authority.endsWith(':')) return null
            val host = url.host.orEmpty()
            if (!isValidAsciiDnsHost(host)) return null
            url
        }.getOrNull()
    }

    private fun isParivahanHost(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT)
        if (!isValidAsciiDnsHost(lower)) return false
        if (lower == VAHAN_HOST) return true
        val suffix = ".$PARIVAHAN_ROOT_DOMAIN"
        return lower.endsWith(suffix) &&
            lower.length > suffix.length &&
            !lower.startsWith(".") &&
            !lower.contains("..")
    }

    fun isExactVahanOriginUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        val portOk = url.port == -1 || url.port == 443
        return portOk && url.host.equals(VAHAN_HOST, ignoreCase = true)
    }

    fun isTrustedVahanLoginUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        if ((url.port != -1 && url.port != 443) || !url.host.equals(VAHAN_HOST, ignoreCase = true)) {
            return false
        }
        val rawPath = url.path.orEmpty()
        if (hasUnsafePathTraversal(rawPath)) return false
        val cleanPath = rawPath.substringBefore(';').lowercase(Locale.ROOT)
        return cleanPath.endsWith("/welcome.xhtml")
    }

    fun isTrustedVahanUploadUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        if ((url.port != -1 && url.port != 443) || !url.host.equals(VAHAN_HOST, ignoreCase = true)) {
            return false
        }
        val rawPath = url.path.orEmpty()
        if (hasUnsafePathTraversal(rawPath)) return false
        val cleanPath = rawPath.substringBefore(';').lowercase(Locale.ROOT)
        return cleanPath.endsWith("/uploadretrofitmentletter.xhtml")
    }

    fun isTrustedVahanBlobUrl(urlStr: String?): Boolean {
        val raw = urlStr ?: return false
        if (hasDisallowedUrlChars(raw)) return false
        val trimmed = raw.trim()
        if (!trimmed.startsWith("blob:", ignoreCase = true)) return false
        val inner = parseSafeHttpsUrl(trimmed.substring(5)) ?: return false
        val portOk = inner.port == -1 || inner.port == 443
        val path = inner.path.orEmpty()
        return portOk &&
            inner.host.equals(VAHAN_HOST, ignoreCase = true) &&
            path.startsWith("/") &&
            path.length > 1 &&
            !hasUnsafePathTraversal(path)
    }

    fun isPdfDataUrl(urlStr: String?): Boolean {
        val raw = urlStr ?: return false
        if (hasDisallowedUrlChars(raw)) return false
        val trimmed = raw.trim()
        val commaIdx = trimmed.indexOf(',')
        if (commaIdx <= 0 || commaIdx >= trimmed.lastIndex) return false
        val header = trimmed.substring(0, commaIdx).lowercase(Locale.ROOT)
        if (!PDF_DATA_URL_HEADER_REGEX.matches(header)) return false
        val payload = trimmed.substring(commaIdx + 1)
        var nonSpaceChars = 0
        for (i in 0 until payload.length) {
            val c = payload[i]
            if (c == ' ') continue
            val isB64 = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
                c == '+' || c == '/' || c == '='
            if (!isB64) return false
            nonSpaceChars++
            if (nonSpaceChars > MAX_PDF_DATA_URL_BASE64_CHARS) return false
        }
        return nonSpaceChars >= 4
    }

    fun isTrustedVahanUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        val portOk = url.port == -1 || url.port == 443
        return portOk && isParivahanHost(url.host)
    }

    fun isTrustedVahanDownloadUrl(urlStr: String?): Boolean = isTrustedVahanUrl(urlStr)

    fun isTrustedGpsBullUrl(urlStr: String?): Boolean {
        val url = parseSafeHttpsUrl(urlStr) ?: return false
        val host = url.host.lowercase(Locale.ROOT)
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
        if (url.port != -1 && url.port != 443) return false
        val host = url.host.lowercase(Locale.ROOT)
        // Require a multi-label public DNS name (rejects localhost, single-label intranet hosts, and numeric IPv4/octal literals)
        if (!host.contains('.')) return false
        val tld = host.substringAfterLast('.')
        if (tld.length < 2 || ALL_DIGITS_REGEX.matches(tld)) return false
        if (host.endsWith(".localhost") || host.endsWith(".local") ||
            host.endsWith(".internal") || host.endsWith(".arpa")
        ) {
            return false
        }
        return true
    }

    fun resolveAgainst(baseUrl: String?, candidate: String?): String {
        val raw = candidate ?: return ""
        if (hasDisallowedUrlChars(raw)) return ""
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("blob:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true)
        ) {
            return trimmed
        }
        val base = baseUrl?.trim().orEmpty()
        if (base.isNotEmpty() && !hasDisallowedUrlChars(base)) {
            // RFC 3986 §5.2: preserve the base path on query-only (?...) or fragment-only (#...) references
            if (trimmed.startsWith("?")) {
                val baseNoQueryOrFrag = base.substringBefore('#').substringBefore('?')
                val resolved = runCatching { URL(baseNoQueryOrFrag + trimmed).toString() }.getOrNull()
                if (!resolved.isNullOrBlank()) return resolved
            } else if (trimmed.startsWith("#")) {
                val baseNoFrag = base.substringBefore('#')
                val resolved = runCatching { URL(baseNoFrag + trimmed).toString() }.getOrNull()
                if (!resolved.isNullOrBlank()) return resolved
            } else {
                val resolved = runCatching { URL(URL(base), trimmed).toString() }.getOrNull()
                if (!resolved.isNullOrBlank()) return resolved
            }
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
        var sanitized = URL_USERINFO_REGEX.replace(text) { m ->
            "${m.groupValues[1]}[redacted]@"
        }
        sanitized = URL_QUERY_OR_FRAGMENT_REGEX.replace(sanitized) { m ->
            "${m.groupValues[1]}?[redacted]"
        }
        sanitized = BEARER_TOKEN_REGEX.replace(sanitized) { m ->
            "${m.groupValues[1]}[redacted]"
        }
        sanitized = GITHUB_TOKEN_REGEX.replace(sanitized, "[redacted]")
        sanitized = ACTV_CODE_REGEX.replace(sanitized) { m ->
            "${m.groupValues[1]}[redacted]"
        }
        sanitized = LABELED_ICCID_REGEX.replace(sanitized) { m ->
            "${m.groupValues[1]}${maskIdentifier(m.groupValues[2])}"
        }
        sanitized = UNLABELED_HEX_ICCID_REGEX.replace(sanitized) { m ->
            maskIdentifier(m.groupValues[1])
        }
        sanitized = LONG_NUMERIC_ID_REGEX.replace(sanitized) { m ->
            maskIdentifier(m.value)
        }
        return sanitized
    }
}
