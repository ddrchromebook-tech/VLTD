package com.vltd.automation

import com.vltd.automation.security.UrlValidator
import com.vltd.automation.storage.LocalMediaStorage
import com.vltd.automation.webview.AutomationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndStorageTest {

    @Test
    fun urlValidatorEnforcesStrictVahanOrigins() {
        assertTrue(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml"))
        assertTrue(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in:443/vltdmaker/vahan/user/report/fitmentReceipt.xhtml"))
        assertTrue(UrlValidator.isTrustedVahanUrl("https://report.parivahan.gov.in/pdf/receipt"))
        assertTrue(UrlValidator.isTrustedVahanDownloadUrl("https://vahan.parivahan.gov.in/vltdmaker/Servlet?id=1"))

        assertFalse(UrlValidator.isTrustedVahanUrl(null))
        assertFalse(UrlValidator.isTrustedVahanUrl(""))
        assertFalse(UrlValidator.isTrustedVahanUrl("http://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in:8443/vltdmaker/vahan/welcome.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://evilparivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in.evil.example/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in@evil.example/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in\\evil.example/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("javascript:alert(1)"))
        assertFalse(UrlValidator.isTrustedVahanUrl("file:///etc/passwd"))
        assertFalse(UrlValidator.isTrustedVahanUrl("blob:https://vahan.parivahan.gov.in/abc"))
    }

    @Test
    fun urlValidatorEnforcesStrictGpsBullOrigins() {
        assertTrue(UrlValidator.isTrustedGpsBullUrl("https://iotportal.gpsbull.com:8443/ota/send"))
        assertTrue(UrlValidator.isTrustedGpsBullUrl("https://bullaws.gpsbull.com:63443/api/v1/command-logs"))
        assertFalse(UrlValidator.isTrustedGpsBullUrl("https://iotportal.gpsbull.com/ota/send"))
        assertFalse(UrlValidator.isTrustedGpsBullUrl("http://iotportal.gpsbull.com:8443/ota/send"))
        assertFalse(UrlValidator.isTrustedGpsBullUrl("https://evil.gpsbull.com:8443/ota/send"))

        assertTrue(UrlValidator.isTrustedGpsBullLoginOrigin("https://iotportal.gpsbull.com:8443/login"))
        assertFalse(UrlValidator.isTrustedGpsBullLoginOrigin("https://bullaws.gpsbull.com:63443/login"))
        assertFalse(UrlValidator.isTrustedGpsBullLoginOrigin("https://iotportal.gpsbull.com/login"))
    }

    @Test
    fun urlValidatorExternalUrlsAndResolveAgainst() {
        assertTrue(UrlValidator.isSafeExternalHttpsUrl("https://wa.me/918796164767?text=860000000000001"))
        assertTrue(UrlValidator.isSafeExternalHttpsUrl("https://github.com/ddrchromebook-tech/VLTD/releases"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("http://github.com/ddrchromebook-tech/VLTD"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("intent://evil#Intent;end"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://user:pass@github.com/"))

        val base = "https://vahan.parivahan.gov.in/vltdmaker/vahan/user/report/fitmentReceipt.xhtml"
        assertEquals(
            "https://vahan.parivahan.gov.in/vltdmaker/Servlet?id=1",
            UrlValidator.resolveAgainst(base, "/vltdmaker/Servlet?id=1")
        )
        assertEquals(
            "https://vahan.parivahan.gov.in/vltdmaker/vahan/user/report/dynamiccontent.properties.xhtml?pfdrid=1",
            UrlValidator.resolveAgainst(base, "dynamiccontent.properties.xhtml?pfdrid=1")
        )
        assertEquals(
            "blob:https://vahan.parivahan.gov.in/1234",
            UrlValidator.resolveAgainst(base, "blob:https://vahan.parivahan.gov.in/1234")
        )
        assertEquals(
            "data:application/pdf;base64,JVBERi0=",
            UrlValidator.resolveAgainst(base, "data:application/pdf;base64,JVBERi0=")
        )
        assertEquals("", UrlValidator.resolveAgainst(base, "https://vahan.parivahan.gov.in/\nbad"))
    }

    @Test
    fun urlValidatorMasksIdentifiersAndSanitizesLogs() {
        assertEquals("****0001", UrlValidator.maskIdentifier("860000000000001"))
        assertEquals("****", UrlValidator.maskIdentifier("123"))
        assertEquals("", UrlValidator.maskIdentifier("   "))

        val rawLog = "Error fetching https://objects.githubusercontent.com/pkg.apk?sig=secret123&exp=999 " +
            "Bearer ghp_syntheticTokenValue123456 IMEI=860000000000001 ICCID=8991000000000000000F " +
            "Mobile=9999999999 File=Fitment_Receipt_GJ01XX0001.pdf"
        val sanitized = UrlValidator.sanitizeForLog(rawLog)

        assertFalse(sanitized.contains("secret123"))
        assertFalse(sanitized.contains("ghp_syntheticTokenValue123456"))
        assertFalse(sanitized.contains("860000000000001"))
        assertFalse(sanitized.contains("8991000000000000000F"))
        assertFalse(sanitized.contains("9999999999"))
        assertTrue(sanitized.contains("?[redacted]"))
        assertTrue(sanitized.contains("****0001"))
        assertTrue(sanitized.contains("****000F"))
        assertTrue(sanitized.contains("Fitment_Receipt_GJ01XX0001.pdf"))
    }

    @Test
    fun localMediaStorageValidatesPdfMagicBytesAndFilenames() {
        assertTrue(LocalMediaStorage.hasPdfMagicBytes("%PDF-1.4\n...".toByteArray()))
        assertTrue(LocalMediaStorage.hasPdfMagicBytes("\r\n  %PDF-1.7".toByteArray()))
        assertTrue(
            LocalMediaStorage.hasPdfMagicBytes(
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "%PDF-2.0".toByteArray()
            )
        )
        assertFalse(LocalMediaStorage.hasPdfMagicBytes("<html>Error</html>".toByteArray()))
        assertFalse(LocalMediaStorage.hasPdfMagicBytes("{\"error\":true}".toByteArray()))
        assertFalse(LocalMediaStorage.hasPdfMagicBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)))
        assertFalse(LocalMediaStorage.hasPdfMagicBytes("%PDF".toByteArray()))
        assertFalse(LocalMediaStorage.hasPdfMagicBytes(ByteArray(0)))

        assertEquals("Fitment_Receipt_GJ01XX0001.pdf", LocalMediaStorage.buildReceiptFileName("gj-01 xx 0001"))
        assertEquals("Fitment_Receipt_VEHICLE.pdf", LocalMediaStorage.buildReceiptFileName("   "))

        val shot1 = LocalMediaStorage.buildErrorScreenshotFileName("GJ01XX0001", "20261230_111000_001")
        val shot2 = LocalMediaStorage.buildErrorScreenshotFileName("GJ01XX0001", "20261230_111000_001")
        assertTrue(shot1.startsWith("VLTD_Error_GJ01XX0001_20261230_111000_001_") && shot1.endsWith(".png"))
        assertNotEquals("Sequence counter should avoid filename collisions", shot1, shot2)
    }

    @Test
    fun automationEnginePureHelpersWorkAccurately() {
        assertEquals("", AutomationEngine.unquoteEvalResult(null))
        assertEquals("", AutomationEngine.unquoteEvalResult("null"))
        assertEquals("OK", AutomationEngine.unquoteEvalResult("\"OK\""))
        assertEquals("{\"a\":\"b\"}", AutomationEngine.unquoteEvalResult("\"{\\\"a\\\":\\\"b\\\"}\""))
        assertEquals("123", AutomationEngine.unquoteEvalResult("123"))

        assertTrue(AutomationEngine.isVahanSessionExpiredUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml"))
        assertTrue(AutomationEngine.isVahanSessionExpiredUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/sessionExpire.xhtml"))
        assertTrue(AutomationEngine.isVahanSessionExpiredUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/sessionExpire?from=home"))
        assertTrue(AutomationEngine.isVahanSessionExpiredUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/login.xhtml"))
        assertFalse(AutomationEngine.isVahanSessionExpiredUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/vltdactivation.xhtml"))

        assertNull(AutomationEngine.parseActivationJson("not-json"))
        assertNull(AutomationEngine.parseActivationJson("""{"hasPanel":false}"""))

        val json = """
            {
              "hasPanel": true,
              "vehicleKey": "GJ01XX0001",
              "vehicleLabel": "GJ01XX0001 (TEST)",
              "deviceSrNo": "GPSB4GA000000000001",
              "imei": "860000000000001",
              "iccid": "89910000000000000001",
              "serviceProvider": "Growspace",
              "hasFinalForm": true,
              "checks": [
                {"name":"Login","passed":true,"rawPacket":"","message":"","timeOrValidity":"","fullRowText":""},
                {"name":"PVT","passed":true,"rawPacket":"","message":"","timeOrValidity":"","fullRowText":""},
                {"name":"Health","passed":true,"rawPacket":"","message":"","timeOrValidity":"","fullRowText":""},
                {"name":"Emergency ON","passed":true,"rawPacket":"","message":"","timeOrValidity":"","fullRowText":""},
                {"name":"Emergency OFF","passed":true,"rawPacket":"","message":"","timeOrValidity":"","fullRowText":""},
                {"name":"E-SIM Details","passed":true,"rawPacket":"","message":"","timeOrValidity":"2028-12-31","fullRowText":""},
                {"name":"Activation Sms Response","passed":false,"rawPacket":"","message":"","timeOrValidity":"","fullRowText":"Send ACTV,654321,9999999999"}
              ]
            }
        """.trimIndent()

        val parsed = AutomationEngine.parseActivationJson(json)
        assertNotNull(parsed)
        parsed!!
        assertEquals("GJ01XX0001", parsed.vehicleKey)
        assertEquals("GJ01XX0001 (TEST)", parsed.vehicleLabel)
        assertEquals("860000000000001", parsed.imei)
        assertEquals("654321", parsed.actvCode)
        assertEquals("2028-12-31", parsed.esimValidity)
        assertEquals(6, parsed.passedCount)
        assertFalse(parsed.allSevenPassed)
        assertTrue(parsed.hasFinalFormInputs)
    }
}
