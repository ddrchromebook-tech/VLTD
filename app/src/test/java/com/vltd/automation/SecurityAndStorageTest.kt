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
import java.io.File
import java.nio.file.Files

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
        assertFalse(UrlValidator.isTrustedVahanUrl("http://localhost:4000/vltdmaker/vahan/welcome.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://evilparivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in.evil.example/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in@evil.example/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in\\evil.example/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://evil.com%2f.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://evil.com%40vahan.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://evil.com;.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://vahan.parivahan.gov.in:/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://-evil.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://a.b\u3002parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://evil.com\uFF3C.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("https://\u200B.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanUrl("javascript:alert(1)"))
        assertFalse(UrlValidator.isTrustedVahanUrl("file:///etc/passwd"))
        assertFalse(UrlValidator.isTrustedVahanUrl("blob:https://vahan.parivahan.gov.in/abc"))
    }

    @Test
    fun urlValidatorExactVahanLoginUploadBlobAndPdfDataHelpers() {
        assertTrue(UrlValidator.isExactVahanOriginUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml"))
        assertTrue(UrlValidator.isExactVahanOriginUrl("https://vahan.parivahan.gov.in:443/vltdmaker/vahan/welcome.xhtml"))
        assertFalse(UrlValidator.isExactVahanOriginUrl("https://report.parivahan.gov.in/pdf/receipt"))
        assertFalse(UrlValidator.isExactVahanOriginUrl("https://vahan.parivahan.gov.in:8443/"))
        assertFalse(UrlValidator.isExactVahanOriginUrl("http://vahan.parivahan.gov.in/"))

        assertTrue(UrlValidator.isTrustedVahanLoginUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml"))
        assertTrue(UrlValidator.isTrustedVahanLoginUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml;jsessionid=ABC123?from=home"))
        assertFalse(UrlValidator.isTrustedVahanLoginUrl("https://report.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanLoginUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/user/home.xhtml?next=welcome.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanLoginUrl("https://vahan.parivahan.gov.in/vltdmaker/../welcome.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanLoginUrl("https://vahan.parivahan.gov.in/vltdmaker/%2e%2e/welcome.xhtml"))

        assertTrue(UrlValidator.isTrustedVahanUploadUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/uploadretrofitmentletter.xhtml"))
        assertTrue(UrlValidator.isTrustedVahanUploadUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/uploadretrofitmentletter.xhtml;jsessionid=XYZ"))
        assertFalse(UrlValidator.isTrustedVahanUploadUrl("https://report.parivahan.gov.in/vltdmaker/vahan/user/retrofitment/uploadretrofitmentletter.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanUploadUrl("https://vahan.parivahan.gov.in/vltdmaker/vahan/welcome.xhtml?r=uploadretrofitmentletter.xhtml"))
        assertFalse(UrlValidator.isTrustedVahanUploadUrl("https://vahan.parivahan.gov.in/vltdmaker/../uploadretrofitmentletter.xhtml"))

        assertTrue(UrlValidator.isTrustedVahanBlobUrl("blob:https://vahan.parivahan.gov.in/1234-abcd"))
        assertTrue(UrlValidator.isTrustedVahanBlobUrl("blob:https://vahan.parivahan.gov.in:443/1234"))
        assertFalse(UrlValidator.isTrustedVahanBlobUrl("blob:https://report.parivahan.gov.in/1234"))
        assertFalse(UrlValidator.isTrustedVahanBlobUrl("blob:https://evil.example/1234"))
        assertFalse(UrlValidator.isTrustedVahanBlobUrl("blob:null/1234"))
        assertFalse(UrlValidator.isTrustedVahanBlobUrl("blob:https://vahan.parivahan.gov.in/"))
        assertFalse(UrlValidator.isTrustedVahanBlobUrl("blob:https://vahan.parivahan.gov.in/../1234"))
        assertFalse(UrlValidator.isTrustedVahanBlobUrl("https://vahan.parivahan.gov.in/1234"))

        assertTrue(UrlValidator.isPdfDataUrl("data:application/pdf;base64,JVBERi0="))
        assertTrue(UrlValidator.isPdfDataUrl("data:application/pdf;charset=utf-8;base64,JVBERi0xLjQK"))
        assertTrue(UrlValidator.isPdfDataUrl("DATA:APPLICATION/PDF;BASE64,JVBERi0="))
        assertFalse(UrlValidator.isPdfDataUrl("data:text/html;base64,PHNjcmlwdD4="))
        assertFalse(UrlValidator.isPdfDataUrl("data:application/pdf,%25PDF-1.4"))
        assertFalse(UrlValidator.isPdfDataUrl("data:application/pdf;base64,"))
        assertFalse(UrlValidator.isPdfDataUrl("data:application/pdf;base64,***invalid***"))
        assertFalse(UrlValidator.isPdfDataUrl("data:application/pdf;base64,JVBERi0=\n"))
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
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://127.0.0.1/"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://[::1]/"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://169.254.169.254/latest/meta-data"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://localhost/"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://intranet.local/"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://service.internal/"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://evil.com%2f/"))
        assertFalse(UrlValidator.isSafeExternalHttpsUrl("https://github.com:/"))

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
            "https://vahan.parivahan.gov.in/vltdmaker/vahan/user/report/fitmentReceipt.xhtml?pfdrid=2",
            UrlValidator.resolveAgainst("$base?old=1#top", "?pfdrid=2")
        )
        assertEquals(
            "https://vahan.parivahan.gov.in/vltdmaker/vahan/user/report/fitmentReceipt.xhtml?old=1#sec",
            UrlValidator.resolveAgainst("$base?old=1", "#sec")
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
        assertEquals("", UrlValidator.resolveAgainst(base, "https://vahan.parivahan.gov.in\\evil"))
    }

    @Test
    fun urlValidatorMasksIdentifiersAndSanitizesLogs() {
        assertEquals("****0001", UrlValidator.maskIdentifier("860000000000001"))
        assertEquals("****", UrlValidator.maskIdentifier("123"))
        assertEquals("", UrlValidator.maskIdentifier("   "))

        val rawLog = "Error fetching https://user:secretpass@objects.githubusercontent.com/pkg.apk?sig=secret123&exp=999 " +
            "and https://admin:pw123@example.com/private " +
            "Bearer ghp_syntheticTokenValue123456 IMEI=860000000000001 ICCID=8991000000000000000F " +
            "BareHexIccid 8991000000000000000A ACTV,548422,9999999999 ACTV: 654321 ACTV code=112233 ACTV SMS GREEN " +
            "Mobile=9999999999 File=Fitment_Receipt_GJ01XX0001.pdf"
        val sanitized = UrlValidator.sanitizeForLog(rawLog)

        assertFalse(sanitized.contains("secret123"))
        assertFalse(sanitized.contains("secretpass"))
        assertFalse(sanitized.contains("pw123"))
        assertFalse(sanitized.contains("ghp_syntheticTokenValue123456"))
        assertFalse(sanitized.contains("860000000000001"))
        assertFalse(sanitized.contains("8991000000000000000F"))
        assertFalse(sanitized.contains("8991000000000000000A"))
        assertFalse(sanitized.contains("548422"))
        assertFalse(sanitized.contains("654321"))
        assertFalse(sanitized.contains("112233"))
        assertFalse(sanitized.contains("9999999999"))
        assertTrue(sanitized.contains("https://[redacted]@objects.githubusercontent.com/pkg.apk?[redacted]"))
        assertTrue(sanitized.contains("https://[redacted]@example.com/private"))
        assertTrue(sanitized.contains("****0001"))
        assertTrue(sanitized.contains("****000F"))
        assertTrue(sanitized.contains("****000A"))
        assertTrue(sanitized.contains("ACTV SMS GREEN"))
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

        assertEquals(595, LocalMediaStorage.A4_PORTRAIT_WIDTH_PT)
        assertEquals(842, LocalMediaStorage.A4_PORTRAIT_HEIGHT_PT)
        assertEquals(3_848_112L, LocalMediaStorage.MAX_VAHAN_UPLOAD_BYTES)
        assertEquals(80_000, com.vltd.automation.storage.PdfSizeOptimizer.TARGET_MAX_BYTES)

        // Verify viewport-mapped receipt crop math never exceeds physical WebView bounds
        val mobileBounds = org.json.JSONObject("""{"left":2,"top":2,"right":358,"bottom":450,"vpW":360,"vpH":583}""")
        val mobileCrop = LocalMediaStorage.computeReceiptCropRect(1080, 1749, 3.0f, mobileBounds)
        assertEquals(6f, mobileCrop.left, 0.5f)
        assertEquals(6f, mobileCrop.top, 0.5f)
        assertEquals(1068f, mobileCrop.width, 1.0f)
        assertEquals(1344f, mobileCrop.height, 1.0f)
        assertTrue(mobileCrop.left + mobileCrop.width <= 1080f)
        assertTrue(mobileCrop.top + mobileCrop.height <= 1749f)

        // Wide overview viewport (980 CSS px on 1080px phone -> ~1.102 px/CSS px)
        val wideBounds = org.json.JSONObject("""{"left":4,"top":4,"right":798,"bottom":1004,"vpW":980,"vpH":1588}""")
        val wideCrop = LocalMediaStorage.computeReceiptCropRect(1080, 1750, 3.0f, wideBounds)
        assertTrue("Wide viewport crop width must fit inside 1080px", wideCrop.left + wideCrop.width <= 1080f)
        assertTrue("Wide viewport crop height must fit inside 1750px", wideCrop.top + wideCrop.height <= 1750f)
        assertTrue("Wide viewport crop must capture full ~875px desktop width", wideCrop.width in 860f..890f)

        // Out-of-bounds / invalid JSON falls back safely to full WebView bounds without clipping
        val fallbackCrop = LocalMediaStorage.computeReceiptCropRect(1080, 1750, 3.0f, null)
        assertEquals(0f, fallbackCrop.left, 0.01f)
        assertEquals(0f, fallbackCrop.top, 0.01f)
        assertEquals(1080f, fallbackCrop.width, 0.01f)
        assertEquals(1750f, fallbackCrop.height, 0.01f)
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val wrappedPdf = com.vltd.automation.storage.PdfSizeOptimizer.wrapJpegInSinglePageA4Pdf(
            jpegBytes = fakeJpeg,
            imgWidth = 1190,
            imgHeight = 1684
        )
        // Verify ISO 32000-1 binary comment bytes were written raw (never corrupted to '?' by US_ASCII)
        assertEquals(0xE2.toByte(), wrappedPdf[10])
        assertEquals(0xE3.toByte(), wrappedPdf[11])
        assertEquals(0xCF.toByte(), wrappedPdf[12])
        assertEquals(0xD3.toByte(), wrappedPdf[13])
        val wrappedText = wrappedPdf.toString(Charsets.ISO_8859_1)
        assertTrue(LocalMediaStorage.hasPdfMagicBytes(wrappedPdf))
        assertTrue(wrappedText.contains("/MediaBox [0 0 595 842]"))
        assertTrue(wrappedText.contains("/Filter /DCTDecode"))
        assertTrue(wrappedText.contains("/Count 1"))
        assertTrue(wrappedText.trimEnd().endsWith("%%EOF"))
        assertEquals("VLTD GJ01XX0001.pdf", LocalMediaStorage.buildReceiptFileName("gj-01 xx 0001"))
        assertEquals("VLTD MA3ZFDFSKTL644797.pdf", LocalMediaStorage.buildReceiptFileName("ma3zfdfsktl644797"))
        assertEquals("VLTD VEHICLE.pdf", LocalMediaStorage.buildReceiptFileName("   "))
        assertEquals("MA3ZFDFSKTL644797", LocalMediaStorage.extractVehicleFromReceiptFileName("VLTD MA3ZFDFSKTL644797.pdf"))
        assertEquals("GJ01XX0001", LocalMediaStorage.extractVehicleFromReceiptFileName("vltd gj01xx0001.pdf"))
        assertEquals("MA3ZFDFSKTL644797", LocalMediaStorage.extractVehicleFromReceiptFileName("VLTD (MA3ZFDFSKTL644797).pdf"))
        assertEquals("GJ01XX0001", LocalMediaStorage.extractVehicleFromReceiptFileName("vltd (gj01xx0001).pdf"))
        assertEquals("GJ01XX0001", LocalMediaStorage.extractVehicleFromReceiptFileName("Fitment_Receipt_GJ01XX0001.pdf"))
        assertEquals("GJ16AB1234", LocalMediaStorage.extractVehicleFromReceiptFileName("fitment_receipt_gj16ab1234.pdf"))
        assertNull(LocalMediaStorage.extractVehicleFromReceiptFileName("VLTD VEHICLE.pdf"))
        assertNull(LocalMediaStorage.extractVehicleFromReceiptFileName("VLTD (VEHICLE).pdf"))
        assertNull(LocalMediaStorage.extractVehicleFromReceiptFileName("Fitment_Receipt_VEHICLE.pdf"))
        assertNull(LocalMediaStorage.extractVehicleFromReceiptFileName("Fitment_Receipt_RECEIPT.pdf"))
        assertNull(LocalMediaStorage.extractVehicleFromReceiptFileName("random.pdf"))

        val shot1 = LocalMediaStorage.buildErrorScreenshotFileName("GJ01XX0001", "20261230_111000_001")
        val shot2 = LocalMediaStorage.buildErrorScreenshotFileName("GJ01XX0001", "20261230_111000_001")
        assertTrue(shot1.startsWith("VLTD_Error_GJ01XX0001_20261230_111000_001_") && shot1.endsWith(".png"))
        assertNotEquals("Sequence counter should avoid filename collisions", shot1, shot2)

        // Binary-search quality selector picks the lowest index (highest quality) fitting under limit
        // and aborts in 1 probe when even the lowest quality exceeds the limit.
        val sizes = intArrayOf(150_000, 120_000, 95_000, 78_000, 62_000, 48_000, 35_000, 24_000)
        var probes = 0
        val bestIdx = com.vltd.automation.storage.PdfSizeOptimizer.findBestQualityIndex(sizes.size) { i ->
            probes++
            sizes[i] <= 80_000
        }
        assertEquals(3, bestIdx)
        assertTrue("Binary search should take <= 4 probes (took $probes)", probes <= 4)

        var hopelessProbes = 0
        val noneIdx = com.vltd.automation.storage.PdfSizeOptimizer.findBestQualityIndex(sizes.size) {
            hopelessProbes++
            false
        }
        assertEquals(-1, noneIdx)
        assertEquals("Hopeless scale must abort in exactly 1 probe", 1, hopelessProbes)
    }

    @Test
    fun localMediaStorageEnforcesDirContainmentAndRejectsTmpOrNonPdfReceipts() {
        val root = Files.createTempDirectory("vltd_storage_test_").toFile()
        try {
            val receiptsDir = File(root, "vltd_receipts").apply { mkdirs() }
            val siblingDir = File(root, "other").apply { mkdirs() }

            val validPdf = File(receiptsDir, "Fitment_Receipt_GJ01XX0001.pdf").apply {
                writeBytes("%PDF-1.4\n%%EOF".toByteArray())
            }
            val tmpFile = File(receiptsDir, "Fitment_Receipt_GJ01XX0001.pdf.tmp").apply {
                writeBytes("%PDF-1.4\n%%EOF".toByteArray())
            }
            val txtFile = File(receiptsDir, "notes.txt").apply {
                writeText("not a pdf")
            }
            val emptyPdf = File(receiptsDir, "empty.pdf").apply {
                writeBytes(ByteArray(0))
            }
            val fakeHtmlPdf = File(receiptsDir, "Fitment_Receipt_FAKE.pdf").apply {
                writeText("<html><body>Session expired</body></html>")
            }
            val outsidePdf = File(siblingDir, "Fitment_Receipt_GJ01XX0001.pdf").apply {
                writeBytes("%PDF-1.4\n%%EOF".toByteArray())
            }
            val traversalRef = File(receiptsDir, "../other/Fitment_Receipt_GJ01XX0001.pdf")

            assertTrue(LocalMediaStorage.isFileInsideDir(validPdf, receiptsDir))
            assertFalse(LocalMediaStorage.isFileInsideDir(receiptsDir, receiptsDir))
            assertFalse(LocalMediaStorage.isFileInsideDir(outsidePdf, receiptsDir))
            assertFalse(LocalMediaStorage.isFileInsideDir(traversalRef, receiptsDir))

            assertTrue(LocalMediaStorage.isValidReceiptFile(validPdf, receiptsDir))
            assertFalse(LocalMediaStorage.isValidReceiptFile(tmpFile, receiptsDir))
            assertFalse(LocalMediaStorage.isValidReceiptFile(txtFile, receiptsDir))
            assertFalse(LocalMediaStorage.isValidReceiptFile(emptyPdf, receiptsDir))
            assertFalse("Corrupted/HTML .pdf without %PDF- magic header must be rejected", LocalMediaStorage.isValidReceiptFile(fakeHtmlPdf, receiptsDir))
            assertFalse(LocalMediaStorage.isValidReceiptFile(outsidePdf, receiptsDir))
            assertFalse(LocalMediaStorage.isValidReceiptFile(traversalRef, receiptsDir))
        } finally {
            root.deleteRecursively()
        }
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
