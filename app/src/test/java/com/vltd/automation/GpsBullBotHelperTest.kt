package com.vltd.automation

import com.vltd.automation.util.GpsBullBotHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsBullBotHelperTest {

    @Test
    fun validatesImeiLengthBoundariesAndWhitespace() {
        assertFalse(GpsBullBotHelper.isValidImei(""))
        assertFalse(GpsBullBotHelper.isValidImei("123456"))
        assertTrue(GpsBullBotHelper.isValidImei("1234567"))
        assertTrue(GpsBullBotHelper.isValidImei("860000000000001"))
        assertTrue(GpsBullBotHelper.isValidImei("  860000000000001  "))
        assertTrue(GpsBullBotHelper.isValidImei("1234567890123456789012"))
        assertFalse(GpsBullBotHelper.isValidImei("12345678901234567890123"))
    }

    @Test
    fun rejectsNonDigitsAndNonAsciiUnicodeDigits() {
        assertFalse(GpsBullBotHelper.isValidImei("86000000000000A"))
        assertFalse(GpsBullBotHelper.isValidImei("8600-0000-000001"))
        assertFalse(GpsBullBotHelper.isValidImei("860000000000001&evil=1"))
        // Arabic-Indic and Devanagari digits must be rejected (ASCII 0-9 only)
        assertFalse(GpsBullBotHelper.isValidImei("\u0668\u0666\u0660\u0660\u0660\u0660\u0660\u0660\u0660\u0660\u0660\u0660\u0660\u0660\u0661"))
        assertFalse(GpsBullBotHelper.isValidImei("\u096E\u096C\u0966\u0966\u0966\u0966\u0966\u0966\u0966\u0966\u0966\u0966\u0966\u0966\u0967"))
    }

    @Test
    fun buildsValidWhatsAppLookupUrl() {
        assertEquals(
            "https://wa.me/${GpsBullBotHelper.GPSBULL_BOT_PHONE}?text=860000000000001",
            GpsBullBotHelper.buildWhatsAppLookupUrl("  860000000000001 ")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun throwsOnInvalidImei() {
        GpsBullBotHelper.buildWhatsAppLookupUrl("123")
    }
}
