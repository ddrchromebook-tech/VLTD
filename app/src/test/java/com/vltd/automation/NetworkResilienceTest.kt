package com.vltd.automation

import com.vltd.automation.util.NetworkResilience
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class NetworkResilienceTest {

    @Test
    fun sanitizeWebViewUserAgentStripsWvVersionAndControlChars() {
        val raw = "Mozilla/5.0 (Linux; Android 14; CPH2551 Build/UKQ1.230924.001; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.200 Mobile Safari/537.36"
        val clean = NetworkResilience.sanitizeWebViewUserAgent(raw)

        assertFalse("Must remove '; wv' token", clean.contains("; wv", ignoreCase = true))
        assertFalse("Must remove 'Version/4.0' token", clean.contains("Version/4.0", ignoreCase = true))
        assertTrue("Must preserve Chromium version", clean.contains("Chrome/131.0.6778.200"))
        assertTrue("Must preserve Mobile Safari", clean.contains("Mobile Safari/537.36"))

        val withSingleCrLf = "Mozilla/5.0 (Linux; Android 14)\nChrome/131.0\rMobile\u0000Safari/537.36"
        val sanitizedCrLf = NetworkResilience.sanitizeWebViewUserAgent(withSingleCrLf)
        assertFalse("Must strip newline", sanitizedCrLf.contains('\n'))
        assertFalse("Must strip carriage return", sanitizedCrLf.contains('\r'))
        assertFalse("Must strip NUL control char", sanitizedCrLf.contains('\u0000'))
        assertTrue(sanitizedCrLf.contains("Chrome/131.0"))

        val fallback = NetworkResilience.sanitizeWebViewUserAgent("   ")
        assertTrue(fallback.contains("Chrome/"))
        assertFalse(fallback.contains("; wv"))

        val onlyControls = NetworkResilience.sanitizeWebViewUserAgent("\r\n\u0000\u0007")
        assertTrue(onlyControls.contains("Chrome/"))
    }

    @Test
    fun detectsExactScreenshotHttp502AlertAndRelatedJsfErrors() {
        val screenshotAlert = "httpError: There was an error communicating with the server, status: 502"
        assertTrue(NetworkResilience.isJsfTransportAlert(screenshotAlert))
        assertTrue(NetworkResilience.isTransientErrorMessage(screenshotAlert))
        assertEquals(502, NetworkResilience.extractHttpStatusFromMessage(screenshotAlert))
        assertFalse(NetworkResilience.isViewExpiredAlert(screenshotAlert))

        assertTrue(NetworkResilience.isJsfTransportAlert("httpError: There was an error communicating with the server, status: 503"))
        assertTrue(NetworkResilience.isJsfTransportAlert("httpError: There was an error communicating with the server, status: 504"))
        assertTrue(NetworkResilience.isJsfTransportAlert("httpError: There was an error communicating with the server, status: 0"))
        assertTrue(NetworkResilience.isJsfTransportAlert("Request failed, status=502"))
        assertTrue(NetworkResilience.isJsfTransportAlert("emptyResponse: No response received from server"))
        assertTrue(NetworkResilience.isJsfTransportAlert("malformedXML: During update: javax.faces.ViewState not found"))
        assertTrue(NetworkResilience.isJsfTransportAlert("serverError: class javax.faces.application.ViewExpiredException viewId:/vahan/welcome.xhtml"))

        assertTrue(NetworkResilience.isViewExpiredAlert("serverError: javax.faces.application.ViewExpiredException"))
        assertTrue(NetworkResilience.isViewExpiredAlert("malformedXML: error parsing response"))

        // Non-transient status codes & genuine application alerts must NOT be swallowed as transport errors
        assertFalse(NetworkResilience.isJsfTransportAlert("Request failed, status: 505"))
        assertFalse(NetworkResilience.isJsfTransportAlert("Request failed, status: 511"))
        assertFalse(NetworkResilience.isJsfTransportAlert("Verification code does not match"))
        assertFalse(NetworkResilience.isJsfTransportAlert("Invalid OTP entered"))
        assertFalse(NetworkResilience.isJsfTransportAlert("Device serial already fitted on another vehicle"))
        assertNull(NetworkResilience.extractHttpStatusFromMessage("Verification code does not match"))
    }

    @Test
    fun extractsHttpStatusLinesAndAvoidsFalsePositiveBareNumbers() {
        assertEquals(502, NetworkResilience.extractHttpStatusFromMessage("HTTP/1.1 502 Bad Gateway"))
        assertEquals(503, NetworkResilience.extractHttpStatusFromMessage("HTTP/2 503 Service Unavailable"))
        assertEquals(504, NetworkResilience.extractHttpStatusFromMessage("httpStatus=504"))
        assertEquals(0, NetworkResilience.extractHttpStatusFromMessage("status=0"))
        assertNull(NetworkResilience.extractHttpStatusFromMessage("RTO 502 not found"))

        assertTrue(NetworkResilience.isTransientErrorMessage("HTTP/1.1 502 Bad Gateway"))
        assertTrue(NetworkResilience.isTransientErrorMessage("net::ERR_NETWORK_CHANGED"))
        assertTrue(NetworkResilience.isTransientErrorMessage("net::ERR_EMPTY_RESPONSE"))
        assertTrue(NetworkResilience.isTransientErrorMessage("net::ERR_HTTP2_PROTOCOL_ERROR"))
        assertTrue(NetworkResilience.isTransientErrorMessage("502 Bad Gateway"))
        assertTrue(NetworkResilience.isTransientErrorMessage("Error 503 from gateway"))

        // Bare 3-digit numbers in business/serial/reg messages must NOT trigger transient retries
        assertFalse(NetworkResilience.isTransientErrorMessage("RTO 502 not found"))
        assertFalse(NetworkResilience.isTransientErrorMessage("Minimum 500 characters required"))
        assertFalse(NetworkResilience.isTransientErrorMessage("Device serial 503 already fitted"))
        assertFalse(NetworkResilience.isTransientErrorMessage("Vehicle GJ01XX0502 invalid"))
        assertFalse(NetworkResilience.isTransientErrorMessage("Invalid WebSocket URL"))
    }

    @Test
    fun classifiesTransientHttpStatusAndWebViewErrorsAccurately() {
        listOf(0, 408, 429, 500, 502, 503, 504, 520, 522, 524).forEach { code ->
            assertTrue("HTTP $code should be transient", NetworkResilience.isTransientHttpStatus(code))
        }
        listOf(200, 204, 302, 400, 401, 403, 404, 422).forEach { code ->
            assertFalse("HTTP $code must NOT be transient", NetworkResilience.isTransientHttpStatus(code))
        }

        // WebViewClient ERROR_HOST_LOOKUP (-2), CONNECT (-6), IO (-7), TIMEOUT (-8), TOO_MANY_REQUESTS (-15)
        listOf(-2, -6, -7, -8, -15).forEach { err ->
            assertTrue("WebView error $err should be transient", NetworkResilience.isTransientWebViewErrorCode(err))
            assertTrue("WebView error $err should be transient", NetworkResilience.isTransientWebViewError(err, null))
        }
        // SSL / auth / unsupported scheme errors must NOT silently retry
        listOf(-3, -4, -10, -11).forEach { err ->
            assertFalse("WebView error $err must NOT be transient", NetworkResilience.isTransientWebViewErrorCode(err))
            assertFalse(
                "WebView error $err must NOT retry even with transient text",
                NetworkResilience.isTransientWebViewError(err, "net::ERR_TIMED_OUT")
            )
        }

        // Chromium maps ERR_NETWORK_CHANGED / ERR_EMPTY_RESPONSE / ERR_HTTP2_PROTOCOL_ERROR to ERROR_UNKNOWN (-1)
        assertTrue(NetworkResilience.isTransientWebViewError(-1, "net::ERR_NETWORK_CHANGED"))
        assertTrue(NetworkResilience.isTransientWebViewError(-1, "net::ERR_EMPTY_RESPONSE"))
        assertTrue(NetworkResilience.isTransientWebViewError(-1, "net::ERR_HTTP2_PROTOCOL_ERROR"))
        assertFalse(NetworkResilience.isTransientWebViewError(-1, "net::ERR_CERT_AUTHORITY_INVALID"))
        assertFalse(NetworkResilience.isTransientWebViewError(-1, ""))
        assertFalse(NetworkResilience.isTransientWebViewError(-1, null))
    }

    @Test
    fun extractsOnlyStaleHaProxyServerIdCookiesNeverJsessionId() {
        val cookieHeader = "JSESSIONID=ABCD1234.node1; SERVERID_84_201=s201; theme=leaf; SERVERID_84_176=s176; SERVERID=s1"
        val stale = NetworkResilience.extractStaleServerIdCookieNames(cookieHeader)

        assertEquals(listOf("SERVERID_84_201", "SERVERID_84_176", "SERVERID"), stale)
        assertFalse(stale.any { it.equals("JSESSIONID", ignoreCase = true) })
        assertTrue(NetworkResilience.extractStaleServerIdCookieNames("JSESSIONID=XYZ; foo=bar").isEmpty())
        assertTrue(NetworkResilience.extractStaleServerIdCookieNames(null).isEmpty())
    }

    @Test
    fun classifiesTransientExceptionsCyclesSslAndBackoffSafely() {
        assertTrue(NetworkResilience.isTransientException(SocketTimeoutException("Read timed out")))
        assertTrue(NetworkResilience.isTransientException(ConnectException("Failed to connect")))
        assertTrue(NetworkResilience.isTransientException(UnknownHostException("vahan.parivahan.gov.in")))
        assertTrue(NetworkResilience.isTransientException(EOFException("Unexpected EOF")))
        assertTrue(NetworkResilience.isTransientException(SSLException("Connection reset by peer")))
        assertTrue(
            NetworkResilience.isTransientException(
                SSLException("Read error: ssl=0x7f: I/O error during system call, Software caused connection abort")
            )
        )
        assertTrue(
            NetworkResilience.isTransientException(
                SSLException("Read error", SocketException("Software caused connection abort"))
            )
        )

        // Certificate/hostname/TLS handshake failures must NEVER be treated as benign transient errors
        assertFalse(NetworkResilience.isTransientException(SSLHandshakeException("CertPathValidatorException")))
        assertFalse(NetworkResilience.isTransientException(SSLPeerUnverifiedException("Hostname not verified")))
        assertFalse(
            NetworkResilience.isTransientException(
                SSLException("TLS failure", SSLHandshakeException("Bad cert"))
            )
        )
        assertFalse(NetworkResilience.isTransientException(SecurityException("Untrusted host")))
        assertFalse(NetworkResilience.isTransientException(IllegalArgumentException("Bad input")))

        // Cyclic cause chains (length 2 & 3) must terminate safely without StackOverflowError
        val a = RuntimeException("A")
        val b = RuntimeException("B", a)
        a.initCause(b)
        assertFalse(NetworkResilience.isTransientException(a))

        val x = RuntimeException("X")
        val y = RuntimeException("Y", x)
        val z = RuntimeException("Z", y)
        x.initCause(z)
        assertFalse(NetworkResilience.isTransientException(x))

        // Backoff math & defensive bounds
        assertEquals(1_500L, NetworkResilience.retryDelayMs(0))
        assertEquals(3_000L, NetworkResilience.retryDelayMs(1))
        assertEquals(6_000L, NetworkResilience.retryDelayMs(2))
        assertEquals(6_000L, NetworkResilience.retryDelayMs(5))
        assertEquals(1_500L, NetworkResilience.retryDelayMs(-3))
        assertEquals(5_000L, NetworkResilience.retryDelayMs(1, baseMs = 5_000L, maxMs = 2_000L))
        assertEquals(0L, NetworkResilience.retryDelayMs(2, baseMs = -100L, maxMs = 5_000L))
        assertEquals(
            Long.MAX_VALUE,
            NetworkResilience.retryDelayMs(4, baseMs = Long.MAX_VALUE / 2, maxMs = Long.MAX_VALUE)
        )
    }

    @Test
    fun producesClearFriendlyMessages() {
        assertTrue(
            NetworkResilience.friendlyTransportErrorMessage(502, null).contains("502 Bad Gateway")
        )
        assertTrue(
            NetworkResilience.friendlyTransportErrorMessage(503, null).contains("503")
        )
        assertTrue(
            NetworkResilience.friendlyTransportErrorMessage(0, "HTTP/1.1 502 Bad Gateway")
                .contains("502 Bad Gateway")
        )
        // Explicit 502 takes precedence over malformedXML caused by HTML gateway error page
        assertTrue(
            NetworkResilience.friendlyTransportErrorMessage(502, "malformedXML: 502 Bad Gateway")
                .contains("502 Bad Gateway")
        )
        val viewExpiredMsg = NetworkResilience.friendlyTransportErrorMessage(
            0,
            "serverError: ViewExpiredException"
        )
        assertTrue(viewExpiredMsg.contains("expired", ignoreCase = true))
        assertFalse(viewExpiredMsg.contains("refreshing automatically", ignoreCase = true))
    }
}
