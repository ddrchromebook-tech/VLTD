package com.vltd.automation

import com.vltd.automation.network.KeepAliveOutcome
import com.vltd.automation.network.VahanKeepAliveClient
import com.vltd.automation.service.KeepAliveSnapshot
import com.vltd.automation.service.VahanSessionKeepAliveService
import com.vltd.automation.service.VahanSessionKeepAliveState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VahanKeepAliveClientTest {

    @Test
    fun detectsJsessionIdCookieSafely() {
        assertTrue(VahanKeepAliveClient.hasJsessionIdCookie("SERVERID_84_201=s1; JSESSIONID=ABC123456.node1"))
        assertTrue(VahanKeepAliveClient.hasJsessionIdCookie("jsessionid=XYZ987"))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie("SERVERID_84_201=s1; theme=dark"))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie("JSESSIONID=; SERVERID=1"))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie("JSESSIONID"))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie(null))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie("   "))
    }

    @Test
    fun classifiesKeepAliveResponsesAccurately() {
        val alive200 = VahanKeepAliveClient.classifyResponse(
            200,
            "",
            "<html><title>VLTD Maker Home</title><form>retrofitmenthome</form></html>"
        )
        assertEquals(KeepAliveOutcome.ALIVE, alive200.outcome)

        val aliveRedirect = VahanKeepAliveClient.classifyResponse(
            302,
            "https://vahan.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml",
            ""
        )
        assertEquals(KeepAliveOutcome.ALIVE, aliveRedirect.outcome)

        val expiredRedirect = VahanKeepAliveClient.classifyResponse(
            302,
            "https://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml",
            ""
        )
        assertEquals(KeepAliveOutcome.EXPIRED, expiredRedirect.outcome)

        val expiredSessionRedirect = VahanKeepAliveClient.classifyResponse(
            302,
            "https://vahan.parivahan.gov.in/vltdmaker/vahan/commonui/sessionExpire.xhtml",
            ""
        )
        assertEquals(KeepAliveOutcome.EXPIRED, expiredSessionRedirect.outcome)

        val expiredBody = VahanKeepAliveClient.classifyResponse(
            200,
            "",
            "<html><body>Your session has expired. Please login again.</body></html>"
        )
        assertEquals(KeepAliveOutcome.EXPIRED, expiredBody.outcome)

        val loginBody = VahanKeepAliveClient.classifyResponse(
            200,
            "",
            "<html><form action=\"welcome.xhtml\">Enter Captcha <input type=\"password\" /></form></html>"
        )
        assertEquals(KeepAliveOutcome.EXPIRED, loginBody.outcome)

        // Large PrimeFaces <head> (>12 KB) followed by Vahan login DOM IDs must still be detected as EXPIRED
        val largeHeadPadding = "<!-- " + "x".repeat(12_000) + " -->"
        val largeLoginBody = "<html><head>$largeHeadPadding</head><body>" +
            "<input id=\"tf_USER_ID\" /><input id=\"tf_PASSWORD\" /></body></html>"
        assertEquals(
            KeepAliveOutcome.EXPIRED,
            VahanKeepAliveClient.classifyResponse(200, "", largeLoginBody).outcome
        )

        // Captive portal redirects (even embedding Vahan user URL in query) must NEVER be ALIVE or EXPIRED
        val captiveWithQuery = VahanKeepAliveClient.classifyResponse(
            302,
            "https://wifi.portal.example/login?next=https://vahan.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml",
            ""
        )
        assertEquals(KeepAliveOutcome.TRANSIENT_ERROR, captiveWithQuery.outcome)

        val captivePlain = VahanKeepAliveClient.classifyResponse(
            302,
            "https://captive.local/portal",
            ""
        )
        assertEquals(KeepAliveOutcome.TRANSIENT_ERROR, captivePlain.outcome)

        // HTTP 304 or 302 with blank Location must be TRANSIENT_ERROR (not instant EXPIRED)
        assertEquals(
            KeepAliveOutcome.TRANSIENT_ERROR,
            VahanKeepAliveClient.classifyResponse(304, "", "").outcome
        )
        assertEquals(
            KeepAliveOutcome.TRANSIENT_ERROR,
            VahanKeepAliveClient.classifyResponse(302, "", "").outcome
        )

        // Unexpected same-origin non-user redirect verifies once via AUTH_CHALLENGE (even if query mentions /user/)
        val sameOriginMaint = VahanKeepAliveClient.classifyResponse(
            302,
            "https://vahan.parivahan.gov.in/vltdmaker/maintenance.xhtml?next=/vltdmaker/vahan/user/home.xhtml",
            ""
        )
        assertEquals(KeepAliveOutcome.AUTH_CHALLENGE, sameOriginMaint.outcome)

        // 502 / 503 / 504 / 500 / 408 / 429 / 520-524 / 400 / 404 must NEVER expire the session
        listOf(0, 400, 404, 408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524).forEach { code ->
            val transient = VahanKeepAliveClient.classifyResponse(code, "", "502 Bad Gateway")
            assertEquals("HTTP $code must be TRANSIENT_ERROR", KeepAliveOutcome.TRANSIENT_ERROR, transient.outcome)
        }

        // 401 / 403 triggers single-verify AUTH_CHALLENGE instead of instant false logout
        assertEquals(
            KeepAliveOutcome.AUTH_CHALLENGE,
            VahanKeepAliveClient.classifyResponse(403, "", "Forbidden").outcome
        )
        assertEquals(
            KeepAliveOutcome.AUTH_CHALLENGE,
            VahanKeepAliveClient.classifyResponse(401, "", "Unauthorized").outcome
        )
    }

    @Test
    fun collectsSetCookieHeadersInWireOrderOnlyForHealthyStatusRange() {
        val headers = listOf(
            null to "HTTP/1.1 200 OK",
            "Content-Type" to "text/html",
            "Set-Cookie" to "SERVERID_84_201=s201; Path=/; Secure",
            "set-cookie" to "JSESSIONID=NEW123; Path=/vltdmaker; HttpOnly; Secure",
            "Set-Cookie" to "   "
        )
        val stubConn = object : HttpURLConnection(URL("https://vahan.parivahan.gov.in/")) {
            override fun disconnect() = Unit
            override fun usingProxy(): Boolean = false
            override fun connect() = Unit
            override fun getHeaderFieldKey(n: Int): String? = headers.getOrNull(n)?.first
            override fun getHeaderField(n: Int): String? = headers.getOrNull(n)?.second
        }

        assertEquals(
            listOf(
                "SERVERID_84_201=s201; Path=/; Secure",
                "JSESSIONID=NEW123; Path=/vltdmaker; HttpOnly; Secure"
            ),
            VahanKeepAliveClient.collectSetCookieHeaders(stubConn, 200)
        )
        assertTrue(VahanKeepAliveClient.collectSetCookieHeaders(stubConn, 502).isEmpty())
        assertTrue(VahanKeepAliveClient.collectSetCookieHeaders(stubConn, 403).isEmpty())
    }

    @Test
    fun keepAliveStateUpdatesAtomicallyAndIsolatesListenerErrors() {
        VahanSessionKeepAliveState.update { KeepAliveSnapshot() }

        val goodCount = AtomicInteger(0)
        val badListener: (KeepAliveSnapshot) -> Unit = { throw IllegalStateException("boom") }
        val goodListener: (KeepAliveSnapshot) -> Unit = { goodCount.incrementAndGet() }

        VahanSessionKeepAliveState.addListener(badListener)
        VahanSessionKeepAliveState.addListener(goodListener)
        try {
            val threads = 8
            val perThread = 200
            val pool = Executors.newFixedThreadPool(threads)
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(threads)
            repeat(threads) {
                pool.execute {
                    startLatch.await()
                    repeat(perThread) {
                        VahanSessionKeepAliveState.update { s ->
                            s.copy(successfulPings = s.successfulPings + 1)
                        }
                    }
                    doneLatch.countDown()
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            pool.shutdownNow()

            assertEquals(threads * perThread, VahanSessionKeepAliveState.snapshot.successfulPings)
            assertTrue("Good listener must still receive callbacks despite throwing peer", goodCount.get() >= 1)

            VahanSessionKeepAliveState.recordForegroundActivity()
            assertTrue(VahanSessionKeepAliveState.snapshot.sessionAlive)
            assertEquals(0, VahanSessionKeepAliveState.snapshot.consecutiveErrors)
            assertTrue(VahanSessionKeepAliveState.snapshot.lastPingOkMs > 0L)

            VahanSessionKeepAliveState.markSessionExpired("Redirected to login")
            assertFalse(VahanSessionKeepAliveState.snapshot.running)
            assertFalse(VahanSessionKeepAliveState.snapshot.sessionAlive)
            assertEquals("Redirected to login", VahanSessionKeepAliveState.snapshot.lastDetail)
        } finally {
            VahanSessionKeepAliveState.removeListener(badListener)
            VahanSessionKeepAliveState.removeListener(goodListener)
            VahanSessionKeepAliveState.update { KeepAliveSnapshot() }
        }
    }

    @Test
    fun keepAliveServiceSchedulingAndAuthChallengeResetHelpersWorkSafely() {
        // Remaining wakeup delay avoids pushing alarms past 2.5 minutes
        assertEquals(
            VahanSessionKeepAliveService.NORMAL_INTERVAL_MS,
            VahanSessionKeepAliveService.computeRemainingWakeupDelayMs(0L)
        )
        assertEquals(
            70_000L,
            VahanSessionKeepAliveService.computeRemainingWakeupDelayMs(80_000L)
        )
        assertEquals(
            VahanSessionKeepAliveService.MIN_WAKEUP_DELAY_MS,
            VahanSessionKeepAliveService.computeRemainingWakeupDelayMs(140_000L)
        )
        assertEquals(
            VahanSessionKeepAliveService.MIN_WAKEUP_DELAY_MS,
            VahanSessionKeepAliveService.computeRemainingWakeupDelayMs(500_000L)
        )
        assertEquals(
            VahanSessionKeepAliveService.NORMAL_INTERVAL_MS,
            VahanSessionKeepAliveService.computeRemainingWakeupDelayMs(-5_000L)
        )

        // Auth-challenge streak resets if a newer OK ping happened or after the verification window
        assertFalse(VahanSessionKeepAliveService.shouldResetAuthChallenges(1_000L, 0L, 5_000L))
        assertFalse(VahanSessionKeepAliveService.shouldResetAuthChallenges(1_000L, 2_000L, 20_000L))
        assertTrue(VahanSessionKeepAliveService.shouldResetAuthChallenges(3_000L, 2_000L, 20_000L))
        assertTrue(
            VahanSessionKeepAliveService.shouldResetAuthChallenges(
                1_000L,
                2_000L,
                2_000L + VahanSessionKeepAliveService.AUTH_CHALLENGE_RESET_WINDOW_MS + 1L
            )
        )
    }
}
