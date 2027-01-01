package com.vltd.automation.util

import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Pure Kotlin helpers for classifying and recovering from transient Parivahan / JSF / PrimeFaces /
 * WebView / HTTP transport errors (HTTP 502 Bad Gateway, 503, 504, 500, 408, 429, status 0,
 * emptyResponse, malformedXML, ViewExpiredException, and mobile network handoff drops).
 */
object NetworkResilience {

    private const val FALLBACK_CHROME_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val MAX_EXCEPTION_CAUSE_DEPTH = 16

    private val WV_TOKEN_REGEX = Regex(""";\s*wv\b""", RegexOption.IGNORE_CASE)
    private val VERSION_TOKEN_REGEX = Regex("""\bVersion/\d+(?:\.\d+)*\s*""", RegexOption.IGNORE_CASE)
    private val CR_LF_TAB_REGEX = Regex("""[\r\n\t]+""")
    private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u001F\u007F]+""")
    private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")

    private val HTTP_STATUS_IN_MSG_REGEX =
        Regex("""(?i)\b(?:http(?:/\d+(?:\.\d+)?)?|httpStatus|status)\s*[:=\s]\s*(\d{3}|0)\b""")

    private val JSF_TRANSPORT_ALERT_REGEX = Regex(
        """(?i)(?:\bhttpError\b|\bemptyResponse\b|\bmalformedXML\b|\bserverError\b|error\s+communicating\s+with\s+the\s+server|ViewExpiredException|view\s+could\s+not\s+be\s+restored|\bstatus\s*[:=]\s*(?:0|408|429|500|502|503|504|520|521|522|523|524)\b)"""
    )

    private val VIEW_EXPIRED_REGEX = Regex(
        """(?i)(?:ViewExpiredException|view\s+could\s+not\s+be\s+restored|\bmalformedXML\b|session\s*(?:has\s*)?expired)"""
    )

    private val TRANSIENT_ERROR_MSG_REGEX = Regex(
        """(?i)(?:\bhttpError\b|\bemptyResponse\b|\bmalformedXML\b|\bserverError\b|\b(?:error|code)\s*[:=#]?\s*(?:408|429|500|502|503|504|520|521|522|523|524)\b|bad\s+gateway|service\s+(?:temporarily\s+)?unavailable|gateway\s+time-?out|internal\s+server\s+error|too\s+many\s+requests|request\s+time-?out|status\s*[:=]\s*0\b|ERR_CONNECTION|ERR_TIMED_OUT|ERR_NAME_NOT_RESOLVED|ERR_NETWORK_CHANGED|ERR_INTERNET_DISCONNECTED|ERR_HTTP2_PROTOCOL_ERROR|ERR_EMPTY_RESPONSE|ERR_SOCKET_NOT_CONNECTED|ERR_ADDRESS_UNREACHABLE|timeout|timed\s+out|connection\s+reset|connection\s+abort|connection\s+refused|broken\s+pipe|socket\s+(?:closed|error|timeout|reset|exception))"""
    )

    private val TRANSIENT_HTTP_CODES = setOf(0, 408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524)

    // Standard android.webkit.WebViewClient ERROR_* constants (kept pure so JVM tests don't need Android stubs)
    private const val WV_ERROR_UNKNOWN = -1
    private const val WV_ERROR_HOST_LOOKUP = -2
    private const val WV_ERROR_CONNECT = -6
    private const val WV_ERROR_IO = -7
    private const val WV_ERROR_TIMEOUT = -8
    private const val WV_ERROR_TOO_MANY_REQUESTS = -15

    private val TRANSIENT_WEBVIEW_ERROR_CODES = setOf(
        WV_ERROR_HOST_LOOKUP,
        WV_ERROR_CONNECT,
        WV_ERROR_IO,
        WV_ERROR_TIMEOUT,
        WV_ERROR_TOO_MANY_REQUESTS
    )

    /**
     * Strips Android WebView's `; wv` and `Version/4.0` markers plus any HTTP header control chars
     * while keeping the device's real Chromium engine version so NIC / Parivahan WAFs treat
     * requests as standard Chrome Mobile.
     */
    fun sanitizeWebViewUserAgent(rawUa: String?): String {
        val raw = rawUa?.trim().orEmpty()
        if (raw.isEmpty()) return FALLBACK_CHROME_MOBILE_UA
        var cleaned = CR_LF_TAB_REGEX.replace(raw, " ")
        cleaned = CONTROL_CHARS_REGEX.replace(cleaned, "")
        cleaned = WV_TOKEN_REGEX.replace(cleaned, "")
        cleaned = VERSION_TOKEN_REGEX.replace(cleaned, "")
        cleaned = MULTI_SPACE_REGEX.replace(cleaned, " ").trim()
        return cleaned.ifEmpty { FALLBACK_CHROME_MOBILE_UA }
    }

    fun isTransientHttpStatus(code: Int): Boolean = code in TRANSIENT_HTTP_CODES

    fun isTransientWebViewErrorCode(errorCode: Int): Boolean = errorCode in TRANSIENT_WEBVIEW_ERROR_CODES

    /**
     * Classifies a WebView main-frame error as transient.
     * Chromium maps `ERR_NETWORK_CHANGED`, `ERR_EMPTY_RESPONSE`, and `ERR_HTTP2_PROTOCOL_ERROR`
     * to `WebViewClient.ERROR_UNKNOWN (-1)`, so `-1` is inspected via [description] while explicit
     * SSL/auth/scheme codes (-3, -4, -10, -11, etc.) are never retried.
     */
    fun isTransientWebViewError(errorCode: Int, description: String?): Boolean {
        if (isTransientWebViewErrorCode(errorCode)) return true
        return errorCode == WV_ERROR_UNKNOWN && isTransientErrorMessage(description)
    }

    fun isTransientErrorMessage(message: String?): Boolean {
        val msg = message?.trim().orEmpty()
        if (msg.isEmpty()) return false
        val extracted = extractHttpStatusFromMessage(msg)
        if (extracted != null && isTransientHttpStatus(extracted)) return true
        return TRANSIENT_ERROR_MSG_REGEX.containsMatchIn(msg)
    }

    fun extractHttpStatusFromMessage(message: String?): Int? {
        val msg = message?.trim().orEmpty()
        if (msg.isEmpty()) return null
        val match = HTTP_STATUS_IN_MSG_REGEX.find(msg) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()
    }

    /**
     * True when a WebView window.alert() message is a Mojarra jsf.js / PrimeFaces transport error
     * (e.g. `httpError: There was an error communicating with the server, status: 502`) that should
     * be auto-acknowledged and recovered instead of freezing WebView JS execution.
     */
    fun isJsfTransportAlert(message: String?): Boolean {
        val msg = message?.trim().orEmpty()
        if (msg.isEmpty()) return false
        return JSF_TRANSPORT_ALERT_REGEX.containsMatchIn(msg)
    }

    fun isViewExpiredAlert(message: String?): Boolean {
        val msg = message?.trim().orEmpty()
        if (msg.isEmpty()) return false
        return VIEW_EXPIRED_REGEX.containsMatchIn(msg)
    }

    /**
     * Extracts ONLY HAProxy sticky-node cookie names (`SERVERID*`) from a Cookie header so
     * unauthenticated login retries can route to a healthy backend node without EVER touching JSESSIONID.
     */
    fun extractStaleServerIdCookieNames(cookieHeader: String?): List<String> {
        val raw = cookieHeader?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(';')
            .mapNotNull { part ->
                val name = part.substringBefore('=').trim()
                if (name.startsWith("SERVERID", ignoreCase = true) &&
                    !name.equals("JSESSIONID", ignoreCase = true) &&
                    name.all { it.isLetterOrDigit() || it == '_' || it == '-' }
                ) {
                    name
                } else {
                    null
                }
            }
            .distinct()
    }

    fun isTransientException(t: Throwable): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < MAX_EXCEPTION_CAUSE_DEPTH) {
            if (!visited.add(cur)) return false
            if (cur is SSLHandshakeException || cur is SSLPeerUnverifiedException) {
                return false
            }
            if (cur is SocketTimeoutException ||
                cur is ConnectException ||
                cur is UnknownHostException ||
                cur is EOFException ||
                cur is SocketException
            ) {
                return true
            }
            if (cur is SSLException) {
                val m = cur.message.orEmpty().lowercase(Locale.ROOT)
                if (m.contains("connection reset") ||
                    m.contains("read timed out") ||
                    m.contains("timed out") ||
                    m.contains("broken pipe") ||
                    m.contains("eof") ||
                    m.contains("connection abort") ||
                    m.contains("closed by peer")
                ) {
                    return true
                }
                // Fall through to inspect cause (e.g., Conscrypt SSLException wrapping SocketException)
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    fun retryDelayMs(attemptZeroBased: Int, baseMs: Long = 1_500L, maxMs: Long = 6_000L): Long {
        val safeBase = baseMs.coerceAtLeast(0L)
        val safeMax = maxMs.coerceAtLeast(safeBase)
        if (safeBase == 0L || safeBase >= safeMax) return safeBase
        val shift = attemptZeroBased.coerceIn(0, 4)
        val multiplier = 1L shl shift
        if (safeBase > safeMax / multiplier) return safeMax
        return (safeBase * multiplier).coerceIn(safeBase, safeMax)
    }

    fun friendlyTransportErrorMessage(statusCode: Int?, rawMessage: String?): String {
        val code = statusCode?.takeIf { it > 0 } ?: extractHttpStatusFromMessage(rawMessage)
        return when {
            code == 502 ->
                "Parivahan server temporary error (HTTP 502 Bad Gateway)"
            code == 503 ->
                "Parivahan server busy (HTTP 503 Service Unavailable)"
            code == 504 ->
                "Parivahan server timeout (HTTP 504 Gateway Timeout)"
            isViewExpiredAlert(rawMessage) ->
                "Parivahan page state expired — please retry or reload"
            code == 500 ->
                "Parivahan temporary server error (HTTP 500)"
            code == 408 ->
                "Parivahan request timed out (HTTP 408)"
            code == 429 ->
                "Parivahan rate-limited request (HTTP 429)"
            code == 0 || statusCode == 0 ->
                "Network interrupted while communicating with Parivahan"
            else ->
                "Temporary Parivahan communication error${if (code != null) " (HTTP $code)" else ""}"
        }
    }
}
