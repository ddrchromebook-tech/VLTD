package com.vltd.automation.network

import android.webkit.CookieManager
import com.vltd.automation.data.VahanConstants
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.util.NetworkResilience
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    internal const val MAX_BODY_CHARS = 32_768

    private val inFlightLock = Any()
    private var inFlightDeferred: CompletableDeferred<KeepAlivePingResult>? = null

    fun hasSessionCookie(): Boolean {
        val cookies = runCatching {
            CookieManager.getInstance().getCookie(VahanConstants.VAHAN_HOME_URL)
        }.getOrNull()
        return hasJsessionIdCookie(cookies)
    }

    /**
     * Cancellable, single-flight keep-alive ping shared between [VahanSessionKeepAliveService]
     * and [com.vltd.automation.MainActivity] so concurrent callers never fire duplicate requests
     * or race on WebView's shared CookieManager.
     */
    suspend fun pingAsync(userAgent: String? = null): KeepAlivePingResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            val leader: Boolean
            val deferred: CompletableDeferred<KeepAlivePingResult>
            synchronized(inFlightLock) {
                val existing = inFlightDeferred
                if (existing != null && !existing.isCompleted) {
                    leader = false
                    deferred = existing
                } else {
                    leader = true
                    deferred = CompletableDeferred()
                    inFlightDeferred = deferred
                }
            }

            if (!leader) {
                return try {
                    deferred.await()
                } catch (ce: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    // Leader was cancelled while this caller is still active — retry as leader
                    continue
                }
            }

            val activeConnection = AtomicReference<HttpURLConnection?>(null)
            val cancelled = AtomicBoolean(false)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    cancelled.set(true)
                    runCatching { activeConnection.getAndSet(null)?.disconnect() }
                }
            }

            return try {
                val result = withContext(Dispatchers.IO) {
                    executePing(userAgent, activeConnection, cancelled)
                }
                currentCoroutineContext().ensureActive()
                deferred.complete(result)
                result
            } catch (ce: CancellationException) {
                synchronized(inFlightLock) {
                    if (inFlightDeferred === deferred) inFlightDeferred = null
                }
                deferred.cancel(ce)
                throw ce
            } catch (e: Exception) {
                val fallback = KeepAlivePingResult(
                    outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                    httpCode = 0,
                    detail = e.message?.take(120) ?: e.javaClass.simpleName
                )
                deferred.complete(fallback)
                fallback
            } finally {
                cancelHandle?.dispose()
                runCatching { activeConnection.getAndSet(null)?.disconnect() }
                synchronized(inFlightLock) {
                    if (inFlightDeferred === deferred) {
                        inFlightDeferred = null
                    }
                }
                if (!deferred.isCompleted) {
                    deferred.cancel(CancellationException("Keep-alive ping aborted"))
                }
            }
        }
    }

    /**
     * Synchronous blocking keep-alive ping retained for non-coroutine compatibility.
     */
    fun ping(userAgent: String? = null): KeepAlivePingResult =
        executePing(userAgent, AtomicReference(null), AtomicBoolean(false))

    private fun executePing(
        userAgent: String?,
        activeConnection: AtomicReference<HttpURLConnection?>,
        cancelled: AtomicBoolean
    ): KeepAlivePingResult {
        if (cancelled.get()) throw CancellationException("Keep-alive ping cancelled")

        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
            ?: return KeepAlivePingResult(KeepAliveOutcome.TRANSIENT_ERROR, detail = "CookieManager unavailable")

        val cookieHeader = runCatching { cookieManager.getCookie(VahanConstants.VAHAN_HOME_URL) }.getOrNull()
        if (cookieHeader == null || !hasJsessionIdCookie(cookieHeader)) {
            return KeepAlivePingResult(KeepAliveOutcome.NO_SESSION, detail = "No JSESSIONID cookie")
        }

        val targetUrl = VahanConstants.VAHAN_HOME_URL
        if (!UrlValidator.isTrustedVahanUrl(targetUrl)) {
            return KeepAlivePingResult(KeepAliveOutcome.TRANSIENT_ERROR, detail = "Untrusted keep-alive URL")
        }

        val cleanUa = NetworkResilience.sanitizeWebViewUserAgent(userAgent)
        var conn: HttpURLConnection? = null
        return try {
            if (cancelled.get()) throw CancellationException("Keep-alive ping cancelled")
            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Cookie", cookieHeader)
                setRequestProperty("User-Agent", cleanUa)
                setRequestProperty("Referer", targetUrl)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Pragma", "no-cache")
            }
            activeConnection.set(conn)
            if (cancelled.get()) {
                activeConnection.compareAndSet(conn, null)
                runCatching { conn.disconnect() }
                throw CancellationException("Keep-alive ping cancelled")
            }

            val code = conn.responseCode
            val location = conn.getHeaderField("Location")?.trim().orEmpty()
            val resolvedLocation = if (location.isNotEmpty()) {
                UrlValidator.resolveAgainst(targetUrl, location)
            } else {
                ""
            }

            // Collect Set-Cookie headers in wire order, but persist ONLY after classifyResponse confirms ALIVE
            val setCookies = collectSetCookieHeaders(conn, code)

            val bodySnippet = if (code in 200..299) {
                runCatching {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val sb = StringBuilder()
                        val buf = CharArray(2048)
                        while (sb.length < MAX_BODY_CHARS) {
                            if (cancelled.get()) throw CancellationException("Keep-alive ping cancelled")
                            val remaining = MAX_BODY_CHARS - sb.length
                            val n = reader.read(buf, 0, minOf(buf.size, remaining))
                            if (n <= 0) break
                            sb.append(buf, 0, n)
                        }
                        sb.toString()
                    }
                }.getOrElse { ex ->
                    if (ex is CancellationException) throw ex
                    if (cancelled.get()) throw CancellationException("Keep-alive ping cancelled")
                    ""
                }
            } else {
                runCatching { conn.errorStream?.close() }
                ""
            }

            if (cancelled.get()) throw CancellationException("Keep-alive ping cancelled")

            val result = classifyResponse(code, resolvedLocation, bodySnippet)

            // Persist refreshed Set-Cookie headers back into WebView's shared CookieManager ONLY on ALIVE responses
            if (result.outcome == KeepAliveOutcome.ALIVE && setCookies.isNotEmpty()) {
                runCatching {
                    setCookies.forEach { setCookie ->
                        cookieManager.setCookie(targetUrl, setCookie)
                    }
                    cookieManager.flush()
                }
            }

            result
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (cancelled.get()) throw CancellationException("Keep-alive ping cancelled")
            KeepAlivePingResult(
                outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                httpCode = 0,
                detail = e.message?.take(120) ?: e.javaClass.simpleName
            )
        } finally {
            if (conn != null) {
                activeConnection.compareAndSet(conn, null)
                runCatching { conn.disconnect() }
            }
        }
    }

    internal fun collectSetCookieHeaders(conn: HttpURLConnection, httpCode: Int): List<String> {
        if (httpCode !in 200..399) return emptyList()
        val collected = mutableListOf<String>()
        var idx = 0
        while (idx < 256) {
            val key = conn.getHeaderFieldKey(idx)
            val value = conn.getHeaderField(idx)
            if (idx > 0 && key == null && value == null) break
            if (key != null && key.equals("Set-Cookie", ignoreCase = true) && !value.isNullOrBlank()) {
                collected.add(value)
            }
            idx++
        }
        return collected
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
            val trimmedLoc = locationUrl.trim()
            if (httpCode == 304 || trimmedLoc.isEmpty()) {
                return KeepAlivePingResult(
                    outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                    httpCode = httpCode,
                    detail = "Transient HTTP $httpCode without redirect target",
                    redirectUrl = trimmedLoc
                )
            }
            if (!UrlValidator.isTrustedVahanUrl(trimmedLoc)) {
                return KeepAlivePingResult(
                    outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                    httpCode = httpCode,
                    detail = "Untrusted/captive-portal redirect (HTTP $httpCode)",
                    redirectUrl = trimmedLoc
                )
            }

            val lowerLoc = trimmedLoc.lowercase(Locale.ROOT)
            val path = runCatching { URL(trimmedLoc).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
            val expiredRedirect = VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any { marker ->
                val lowerMarker = marker.lowercase(Locale.ROOT)
                path.contains(lowerMarker) || lowerLoc.contains(lowerMarker)
            }
            return when {
                expiredRedirect -> KeepAlivePingResult(
                    outcome = KeepAliveOutcome.EXPIRED,
                    httpCode = httpCode,
                    detail = "Redirected to login/expired page",
                    redirectUrl = trimmedLoc
                )
                path.contains("/vltdmaker/vahan/user/") -> KeepAlivePingResult(
                    outcome = KeepAliveOutcome.ALIVE,
                    httpCode = httpCode,
                    detail = "Session active (HTTP $httpCode)",
                    redirectUrl = trimmedLoc
                )
                else -> KeepAlivePingResult(
                    outcome = KeepAliveOutcome.AUTH_CHALLENGE,
                    httpCode = httpCode,
                    detail = "Unexpected Vahan redirect (HTTP $httpCode)",
                    redirectUrl = trimmedLoc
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
            val head = bodySnippet.take(MAX_BODY_CHARS).lowercase(Locale.ROOT)
            val bodyExpired = head.contains("sessionexpire") ||
                head.contains("session has expired") ||
                (head.contains("welcome.xhtml") && head.contains("captcha")) ||
                (head.contains("enter captcha") && head.contains("password")) ||
                (head.contains("tf_user_id") && head.contains("tf_password"))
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
