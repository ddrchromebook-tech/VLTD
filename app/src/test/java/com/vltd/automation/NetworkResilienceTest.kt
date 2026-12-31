package com.vltd.automation

import com.vltd.automation.util.NetworkResilience
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class NetworkResilienceTest {

    @Test
    fun sanitizeWebViewUserAgentStripsWvAndVersionTokens() {
        val raw = "Mozilla/5.0 (Linux; Android 14; CPH2551 Build/UKQ1.230924.001; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.200 Mobile Safari/537.36"
        val clean = NetworkResilience.sanitizeWebViewUserAgent(raw)

        assertFalse("Must remove '; wv' token", clean.contains("; wv", ignoreCase = true))
        assertFalse("Must remove 'Version/4.0' token", clean.contains("Version/4.0", ignoreCase = true))
        assertTrue("Must preserve Chromium version", clean.contains("Chrome/131.0.6778.200"))
        assertTrue("Must preserve Mobile Safari", clean.contains("Mobile Safari/537.36"))

        val fallback = NetworkResilience.sanitizeWebViewUserAgent("   ")
        assertTrue(fallback.contains("Chrome/"))
        assertFalse(fallback.contains("; wv"))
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
        assertTrue(NetworkResilience.isJsfTransportAlert("emptyResponse: No response received from server"))
        assertTrue(NetworkResilience.isJsfTransportAlert("malformedXML: During update: javax.faces.ViewState not found"))
        assertTrue(NetworkResilience.isJsfTransportAlert("serverError: class javax.faces.application.ViewExpiredException viewId:/vahan/welcome.xhtml"))

        assertTrue(NetworkResilience.isViewExpiredAlert("serverError: javax.faces.application.ViewExpiredException"))
        assertTrue(NetworkResilience.isViewExpiredAlert("malformedXML: error parsing response"))

        // Genuine application alerts must NOT be swallowed as transport errors
        assertFalse(NetworkResilience.isJsfTransportAlert("Verification code does not match"))
        assertFalse(NetworkResilience.isJsfTransportAlert("Invalid OTP entered"))
        assertFalse(NetworkResilience.isJsfTransportAlert("Device serial already fitted on another vehicle"))
        assertNull(NetworkResilience.extractHttpStatusFromMessage("Verification code does not match"))
    }

    @Test
    fun classifiesTransientHttpStatusAndWebViewErrorCodesAccurately() {
        listOf(0, 408, 429, 500, 502, 503, 504, 520, 522, 524).forEach { code ->
            assertTrue("HTTP $code should be transient", NetworkResilience.isTransientHttpStatus(code))
        }
        listOf(200, 204, 302, 400, 401, 403, 404, 422).forEach { code ->
            assertFalse("HTTP $code must NOT be transient", NetworkResilience.isTransientHttpStatus(code))
        }

        // WebViewClient ERROR_HOST_LOOKUP (-2), CONNECT (-6), IO (-7), TIMEOUT (-8), TOO_MANY_REQUESTS (-15)
        listOf(-2, -6, -7, -8, -15).forEach { err ->
            assertTrue("WebView error $err should be transient", NetworkResilience.isTransientWebViewErrorCode(err))
        }
        // SSL / auth / unsupported scheme errors must NOT silently retry
        listOf(-3, -4, -10, -11).forEach { err ->
            assertFalse("WebView error $err must NOT be transient", NetworkResilience.isTransientWebViewErrorCode(err))
        }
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
    fun classifiesTransientExceptionsAndBackoffSafely() {
        assertTrue(NetworkResilience.isTransientException(SocketTimeoutException("Read timed out")))
        assertTrue(NetworkResilience.isTransientException(ConnectException("Failed to connect")))
        assertTrue(NetworkResilience.isTransientException(UnknownHostException("vahan.parivahan.gov.in")))
        assertTrue(NetworkResilience.isTransientException(EOFException("Unexpected EOF")))
        assertTrue(NetworkResilience.isTransientException(SSLException("Connection reset by peer")))

        // Certificate/TLS handshake failures must NEVER be treated as benign transient errors
        assertFalse(NetworkResilience.isTransientException(SSLHandshakeException("CertPathValidatorException")))
        assertFalse(NetworkResilience.isTransientException(SecurityException("Untrusted host")))
        assertFalse(NetworkResilience.isTransientException(IllegalArgumentException("Bad input")))

        assertEquals(1_500L, NetworkResilience.retryDelayMs(0))
        assertEquals(3_000L, NetworkResilience.retryDelayMs(1))
        assertEquals(6_000L, NetworkResilience.retryDelayMs(2))
        assertEquals(6_000L, NetworkResilience.retryDelayMs(5))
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
            NetworkResilience.friendlyTransportErrorMessage(
                0,
                "serverError: ViewExpiredException"
            ).contains("expired", ignoreCase = true)
        )
    }
}
