package com.vltd.automation

import com.vltd.automation.data.VahanConstants
import com.vltd.automation.security.UrlValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VahanConstantsTest {

    @Test
    fun allPortalUrlsUseHttpsAndPassOriginValidation() {
        val vahanUrls = listOf(
            VahanConstants.VAHAN_BASE,
            VahanConstants.VAHAN_HOME_URL,
            VahanConstants.VAHAN_ADD_VLTD_URL,
            VahanConstants.VAHAN_ACTIVATION_URL,
            VahanConstants.VAHAN_RECEIPT_URL,
            VahanConstants.VAHAN_UPLOAD_LETTER_URL,
            VahanConstants.VAHAN_LOGIN_URL
        )
        vahanUrls.forEach { url ->
            assertTrue("Expected HTTPS Vahan URL: $url", url.startsWith("https://vahan.parivahan.gov.in/"))
            assertTrue("Expected trusted Vahan URL: $url", UrlValidator.isTrustedVahanUrl(url))
        }

        val gpsBullUrls = listOf(
            VahanConstants.GPSBULL_ORIGIN,
            VahanConstants.GPSBULL_OTA_SEND_URL,
            VahanConstants.GPSBULL_OTA_WORKSPACE_URL
        )
        gpsBullUrls.forEach { url ->
            assertTrue("Expected HTTPS GPSBull URL: $url", url.startsWith("https://"))
            assertTrue("Expected trusted GPSBull URL: $url", UrlValidator.isTrustedGpsBullUrl(url))
        }
    }

    @Test
    fun indianStatesHaveUniqueTwoLetterCodesAndGujaratDefault() {
        val states = VahanConstants.INDIAN_STATES
        assertTrue(states.isNotEmpty())
        assertEquals(VahanConstants.DEFAULT_VAHAN_STATE_CODE, states.first().code)
        assertEquals("GJ", VahanConstants.DEFAULT_VAHAN_STATE_CODE)
        assertEquals("Gujarat", VahanConstants.DEFAULT_VAHAN_STATE_LABEL)

        val codes = states.map { it.code }
        assertEquals("State codes must be unique", codes.size, codes.toSet().size)
        codes.forEach { code ->
            assertTrue("Expected 2-letter uppercase state code, got $code", code.matches(Regex("^[A-Z]{2}$")))
        }

        assertEquals("Gujarat", VahanConstants.findStateLabel("gj"))
        assertEquals("Maharashtra", VahanConstants.findStateLabel(" MH "))
        assertEquals("Telangana", VahanConstants.findStateLabel("TG"))
        assertEquals("Odisha", VahanConstants.findStateLabel("OR"))
        assertEquals("Uttarakhand", VahanConstants.findStateLabel("UK"))
        assertEquals("", VahanConstants.findStateLabel("ZZ"))
        assertEquals("", VahanConstants.findStateLabel("   "))
    }

    @Test
    fun gujaratRtosContainPlaceholderPlus38UniqueRtos() {
        val rtos = VahanConstants.GUJARAT_RTOS
        assertEquals(39, rtos.size)
        assertEquals("", rtos.first().code)

        val realRtos = rtos.drop(1)
        assertEquals(38, realRtos.size)
        val codes = realRtos.map { it.code }
        assertEquals("Gujarat RTO codes must be unique", codes.size, codes.toSet().size)
        realRtos.forEach { opt ->
            assertTrue("RTO code must be numeric: ${opt.code}", opt.code.matches(Regex("^\\d+$")))
            assertTrue("RTO label should start with GJ: ${opt.label}", opt.label.startsWith("GJ"))
        }
    }

    @Test
    fun sessionExpiryMarkersAndGpsBullDefaultsMatchPortalDom() {
        assertTrue(VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.contains("sessionExpire"))
        assertTrue(VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.contains("welcome.xhtml"))
        assertEquals("Gujrat", VahanConstants.DEFAULT_GPSBULL_OTA_STATE)
        assertEquals("9", VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_VALUE)
        assertEquals("150", VahanConstants.MAKER_TRIPPLE7BULL_CODE)
        assertEquals("GPSB4GA", VahanConstants.MODEL_GPSBULL_4G_CODE)
        assertEquals("27", VahanConstants.PROVIDER_GROWSPACE_CODE)
    }
}
