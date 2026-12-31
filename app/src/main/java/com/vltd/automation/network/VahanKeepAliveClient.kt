package com.vltd.automation.network

import android.webkit.CookieManager
import com.vltd.automation.data.VahanConstants
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.util.NetworkResilience
import java.net.HttpURLConnection
import java.net.URL

enum class KeepAliveOutcome {
    ALIVE,
    EXPIRED,
    AUTH_CHALLENGE,
    TRANSIENT_ERROR,
    NO_SESSION
}

data class KeepAlivePingResult(
    val outcome: KeepAliveOutcome,
    val httpCode: Int = 0,
    val detail: String = "",
    val redirectUrl: String = ""
)

/**
 * Lightweight native HTTPS keep-alive client for Vahan Parivahan.
 * Operates directly on Chromium's shared CookieManager store so HttpOnly JSESSIONID stays alive
 * even when the app is backgrounded, the WebView is paused, or the phone screen is turned off.
 */
object VahanKeepAliveClient {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_BODY_CHARS = 8_192

    fun hasSessionCookie(): Boolean {
        val cookies = runCatching {
            CookieManager.getInstance().getCookie(VahanConstants.VAHAN_HOME_URL)
        }.getOrNull()
        return hasJsessionIdCookie(cookies)
    }

    fun ping(userAgent: String? = null): KeepAlivePingResult {
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
            ?: return KeepAlivePingResult(KeepAliveOutcome.TRANSIENT_ERROR, detail = "CookieManager unavailable")

        val cookieHeader = runCatching { cookieManager.getCookie(VahanConstants.VAHAN_HOME_URL) }.getOrNull()
        if (!hasJsessionIdCookie(cookieHeader)) {
            return KeepAlivePingResult(KeepAliveOutcome.NO_SESSION, detail = "No JSESSIONID cookie")
        }

        val targetUrl = VahanConstants.VAHAN_HOME_URL
        if (!UrlValidator.isTrustedVahanUrl(targetUrl)) {
            return KeepAlivePingResult(KeepAliveOutcome.TRANSIENT_ERROR, detail = "Untrusted keep-alive URL")
        }

        val cleanUa = NetworkResilience.sanitizeWebViewUserAgent(userAgent)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Cookie", cookieHeader!!)
                setRequestProperty("User-Agent", cleanUa)
                setRequestProperty("Referer", targetUrl)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Pragma", "no-cache")
            }

            val code = conn.responseCode
            val location = conn.getHeaderField("Location")?.trim().orEmpty()
            val resolvedLocation = if (location.isNotEmpty()) {
                UrlValidator.resolveAgainst(targetUrl, location)
            } else {
                ""
            }

            // Persist any refreshed Set-Cookie headers back into WebView's shared CookieManager on healthy responses
            if (code in 200..399) {
                var synced = false
                conn.headerFields?.forEach { (key, values) ->
                    if (key != null && key.equals("Set-Cookie", ignoreCase = true) && values != null) {
                        values.forEach { setCookie ->
                            if (!setCookie.isNullOrBlank()) {
                                cookieManager.setCookie(targetUrl, setCookie)
                                synced = true
                            }
                        }
                    }
                }
                if (synced) {
                    runCatching { cookieManager.flush() }
                }
            }

            val bodySnippet = if (code in 200..299) {
                runCatching {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val sb = StringBuilder()
                        val buf = CharArray(2048)
                        while (sb.length < MAX_BODY_CHARS) {
                            val n = reader.read(buf)
                            if (n <= 0) break
                            sb.append(buf, 0, n)
                        }
                        sb.toString()
                    }
                }.getOrDefault("")
            } else {
                ""
            }

            classifyResponse(code, resolvedLocation, bodySnippet)
        } catch (t: Throwable) {
            KeepAlivePingResult(
                outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                httpCode = 0,
                detail = t.message?.take(120) ?: t.javaClass.simpleName
            )
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    internal fun hasJsessionIdCookie(cookieHeader: String?): Boolean {
        val raw = cookieHeader?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return raw.split(';').any { part ->
            val name = part.substringBefore('=').trim()
            val value = part.substringAfter('=', "").trim()
            name.equals("JSESSIONID", ignoreCase = true) && value.isNotEmpty()
        }
    }

    internal fun classifyResponse(
        httpCode: Int,
        locationUrl: String,
        bodySnippet: String
    ): KeepAlivePingResult {
        if (NetworkResilience.isTransientHttpStatus(httpCode)) {
            return KeepAlivePingResult(
                outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                httpCode = httpCode,
                detail = "Transient HTTP $httpCode"
            )
        }

        if (httpCode in 300..399) {
            val lowerLoc = locationUrl.lowercase()
            val expiredRedirect = VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any {
                lowerLoc.contains(it.lowercase())
            }
            return when {
                expiredRedirect -> KeepAlivePingResult(
                    outcome = KeepAliveOutcome.EXPIRED,
                    httpCode = httpCode,
                    detail = "Redirected to login/expired page",
                    redirectUrl = locationUrl
                )
                lowerLoc.contains("/vltdmaker/vahan/user/") -> KeepAlivePingResult(
                    outcome = KeepAliveOutcome.ALIVE,
                    httpCode = httpCode,
                    detail = "Session active (HTTP $httpCode)",
                    redirectUrl = locationUrl
                )
                else -> KeepAlivePingResult(
                    outcome = KeepAliveOutcome.EXPIRED,
                    httpCode = httpCode,
                    detail = "Unexpected redirect (HTTP $httpCode)",
                    redirectUrl = locationUrl
                )
            }
        }

        if (httpCode == 401 || httpCode == 403) {
            return KeepAlivePingResult(
                outcome = KeepAliveOutcome.AUTH_CHALLENGE,
                httpCode = httpCode,
                detail = "HTTP $httpCode auth/WAF challenge"
            )
        }

        if (httpCode in 200..299) {
            val head = bodySnippet.take(MAX_BODY_CHARS).lowercase()
            val bodyExpired = head.contains("sessionexpire") ||
                head.contains("session has expired") ||
                (head.contains("welcome.xhtml") && head.contains("captcha")) ||
                (head.contains("enter captcha") && head.contains("password"))
            return if (bodyExpired) {
                KeepAlivePingResult(
                    outcome = KeepAliveOutcome.EXPIRED,
                    httpCode = httpCode,
                    detail = "Login/session-expired page returned"
                )
            } else {
                KeepAlivePingResult(
                    outcome = KeepAliveOutcome.ALIVE,
                    httpCode = httpCode,
                    detail = "Session active (HTTP $httpCode)"
                )
            }
        }

        return KeepAlivePingResult(
            outcome = KeepAliveOutcome.TRANSIENT_ERROR,
            httpCode = httpCode,
            detail = "HTTP $httpCode"
        )
    }
}
