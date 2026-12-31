package com.vltd.automation

import com.vltd.automation.network.KeepAliveOutcome
import com.vltd.automation.network.VahanKeepAliveClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VahanKeepAliveClientTest {

    @Test
    fun detectsJsessionIdCookieSafely() {
        assertTrue(VahanKeepAliveClient.hasJsessionIdCookie("SERVERID_84_201=s1; JSESSIONID=ABC123456.node1"))
        assertTrue(VahanKeepAliveClient.hasJsessionIdCookie("jsessionid=XYZ987"))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie("SERVERID_84_201=s1; theme=dark"))
        assertFalse(VahanKeepAliveClient.hasJsessionIdCookie("JSESSIONID=; SERVERID=1"))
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

        // 502 / 503 / 504 / 500 / 408 / 429 must NEVER expire the session
        listOf(0, 408, 429, 500, 502, 503, 504).forEach { code ->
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
}
