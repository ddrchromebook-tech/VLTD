package com.vltd.automation

import com.vltd.automation.parser.WhatsAppDetailsParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppDetailsParserTest {

    @Test
    fun parsesStandardWhatsAppDetailsBlock() {
        val sample = """
            *Details* ✓
            UID: 100000000000001
            Vahan: GPSB4GA000000000001
            IMEI: 860000000000001
            ICCID: 89910000000000000001
            Device Type: Growspace
            Phone 1: 9999999999
        """.trimIndent()

        val parsed = WhatsAppDetailsParser.parseDeviceMessage(sample)
        assertEquals("GPSB4GA000000000001", parsed.vahanSerial)
        assertEquals("860000000000001", parsed.imei)
        assertEquals("89910000000000000001", parsed.iccid)
        assertEquals("100000000000001", parsed.uid)
        assertEquals("Growspace", parsed.deviceType)
    }

    @Test
    fun parsesBoldMarkdownVariantLabelsAndCrlf() {
        val sample = "*UID No.:* 100000000000002\r\n" +
            "*Vahan No.:* *gpsb4ga000000000002*\r\n" +
            "*IMEI No.:* 860000000000002\r\n" +
            "*SIM ICC-ID:* 89910000000000000002\r\n" +
            "*Device Type:* *Growspace 4G*\r\n"

        val parsed = WhatsAppDetailsParser.parseDeviceMessage(sample)
        assertEquals("GPSB4GA000000000002", parsed.vahanSerial)
        assertEquals("860000000000002", parsed.imei)
        assertEquals("89910000000000000002", parsed.iccid)
        assertEquals("100000000000002", parsed.uid)
        assertEquals("Growspace 4G", parsed.deviceType)
    }

    @Test
    fun stripsWhatsAppInvisibleCharsAndNbsp() {
        val sample = "\uFEFF\u200EVahan\u00A0:\u200B GPSB4GA000000000003\u200F\n" +
            "\u200BIMEI\u00A0-\u00A0860000000000003\n" +
            "ICC\u00A0ID:\u200E89910000000000000003"

        val parsed = WhatsAppDetailsParser.parseDeviceMessage(sample)
        assertEquals("GPSB4GA000000000003", parsed.vahanSerial)
        assertEquals("860000000000003", parsed.imei)
        assertEquals("89910000000000000003", parsed.iccid)
    }

    @Test
    fun classifiesBareSingleTokensAccurately() {
        // Bare 15-digit numeric must be IMEI, NOT vahanSerial
        val bareImei = WhatsAppDetailsParser.parseDeviceMessage("860000000000004")
        assertEquals("860000000000004", bareImei.imei)
        assertEquals("", bareImei.vahanSerial)
        assertEquals("", bareImei.iccid)

        // Bare 20-char 89... must be ICCID, NOT vahanSerial
        val bareIccid = WhatsAppDetailsParser.parseDeviceMessage("89910000000000000004")
        assertEquals("89910000000000000004", bareIccid.iccid)
        assertEquals("", bareIccid.vahanSerial)
        assertEquals("", bareIccid.imei)

        // Bare alphanumeric with letter maps to vahanSerial
        val bareSerial = WhatsAppDetailsParser.parseDeviceMessage("GPSB4GA000000000004")
        assertEquals("GPSB4GA000000000004", bareSerial.vahanSerial)
        assertEquals("", bareSerial.imei)
    }

    @Test
    fun parsesAlternateFormatsAndHandlesBlankInput() {
        val alt = "Device info -> vahan no - gpsb4ga000000000005 | imei=860000000000005"
        val parsed = WhatsAppDetailsParser.parseDeviceMessage(alt)
        assertEquals("GPSB4GA000000000005", parsed.vahanSerial)
        assertEquals("860000000000005", parsed.imei)

        val bareInSentence = "Just serial GPSB4GA000000000006 here"
        assertEquals("GPSB4GA000000000006", WhatsAppDetailsParser.parseDeviceMessage(bareInSentence).vahanSerial)

        val empty = WhatsAppDetailsParser.parseDeviceMessage("   \u200B  ")
        assertEquals("", empty.vahanSerial)
        assertEquals("", empty.imei)
        assertEquals("", empty.iccid)
    }

    @Test
    fun normalizesDirectVahanSerialEntryAndBareSerialVariants() {
        assertEquals(
            "GPSB4GA122670567997",
            WhatsAppDetailsParser.normalizeDirectVahanSerial("  gpsb4ga 122670567997 \u200B ")
        )
        assertEquals(
            "GPSB4GA122670567997",
            WhatsAppDetailsParser.normalizeDirectVahanSerial("Vahan: GPSB4GA122670567997")
        )
        assertEquals(
            "GPSB4GA122670567997",
            WhatsAppDetailsParser.normalizeDirectVahanSerial("*Details*\nUID: 1234567890\nVahan: GPSB4GA122670567997")
        )
        assertEquals(
            "GPSB4GA122670567997",
            WhatsAppDetailsParser.parseDeviceMessage("  gpsb4ga 122670567997  ").vahanSerial
        )
        assertEquals(
            "GPSB4GA-122670567997",
            WhatsAppDetailsParser.parseDeviceMessage("GPSB4GA-122670567997").vahanSerial
        )
        assertEquals("", WhatsAppDetailsParser.normalizeDirectVahanSerial("   "))
    }

    @Test
    fun extractsActvCodeAndAvoidsNonSixDigitOrMsisdnCollisions() {
        val msg = "Kindly send the activation message ACTV,123456,9999999999/ 919999999998 to the Primary MSISDN (5000000000001)"
        assertEquals("123456", WhatsAppDetailsParser.extractActvCode(msg))

        assertEquals("654321", WhatsAppDetailsParser.extractActvCode("ACTV: 654321"))
        assertEquals("234567", WhatsAppDetailsParser.extractActvCode("Activation code: 234567"))
        assertEquals("345678", WhatsAppDetailsParser.extractActvCode("Activation OTP - 345678"))
        assertEquals("", WhatsAppDetailsParser.extractActvCode("ACTV,12345"))
        assertEquals("", WhatsAppDetailsParser.extractActvCode("ACTV,1234567"))
        assertEquals("", WhatsAppDetailsParser.extractActvCode("Primary MSISDN (5000000000001)"))
        assertEquals("", WhatsAppDetailsParser.extractActvCode("   "))
    }

    @Test
    fun avoidsProseFalsePositivesAndHandlesVariantsAndFilenameCap() {
        // Header prose "Vahan - Registration" must NOT be mistaken for the serial
        val withHeader = """
            *Vahan - Registration*
            Vahan Serial No: GPSB4GA000000000009
            Device Type: Growspace *4G*
        """.trimIndent()
        val parsedHeader = WhatsAppDetailsParser.parseDeviceMessage(withHeader)
        assertEquals("GPSB4GA000000000009", parsedHeader.vahanSerial)
        assertEquals("Growspace 4G", parsedHeader.deviceType)

        // Non-GPSB serial under "Vahan Serial No.:" still extracts when containing digits
        val nonGpsb = WhatsAppDetailsParser.parseDeviceMessage("Vahan Serial No.: AB123456\nDevice Type: GPSBULL_4G")
        assertEquals("AB123456", nonGpsb.vahanSerial)
        assertEquals("GPSBULL_4G", nonGpsb.deviceType)

        // Plain prose single-line clipboard content without digits must NOT parse as vahanSerial
        assertEquals("", WhatsAppDetailsParser.parseDeviceMessage("Hello World").vahanSerial)
        assertEquals("", WhatsAppDetailsParser.parseDeviceMessage("Growspace").vahanSerial)
        assertEquals("", WhatsAppDetailsParser.parseDeviceMessage("Pending").vahanSerial)

        // Space-grouped bare IMEI and ICCID should still classify cleanly
        val spacedImei = WhatsAppDetailsParser.parseDeviceMessage("86619 20794 58343")
        assertEquals("866192079458343", spacedImei.imei)
        assertEquals("", spacedImei.vahanSerial)

        val spacedIccid = WhatsAppDetailsParser.parseDeviceMessage("8991 0000 0000 0000 000F")
        assertEquals("8991000000000000000F", spacedIccid.iccid)
        assertEquals("", spacedIccid.vahanSerial)

        // Hyphen-labeled direct serial paste
        assertEquals(
            "GPSB4GA122670567997",
            WhatsAppDetailsParser.normalizeDirectVahanSerial("Vahan - GPSB4GA122670567997")
        )

        // ACTV underscore boundary & "ACTV code:" variant
        assertEquals("548422", WhatsAppDetailsParser.extractActvCode("ACTV,548422_9002481874"))
        assertEquals("123456", WhatsAppDetailsParser.extractActvCode("ACTV code: 123456"))
        assertEquals("", WhatsAppDetailsParser.extractActvCode("ACTV,5484221_9002481874"))
        assertEquals("", WhatsAppDetailsParser.extractActvCode("ACTV code: 1234567"))

        // Filename length cap prevents ENAMETOOLONG
        val longToken = WhatsAppDetailsParser.sanitizeForFilename("A".repeat(120))
        assertEquals(WhatsAppDetailsParser.MAX_FILENAME_TOKEN_LEN, longToken.length)
        assertEquals(48, longToken.length)
    }

    @Test
    fun sanitizesVehicleFilenameAgainstTraversalAndSymbols() {
        assertEquals("GJ01XX0001", WhatsAppDetailsParser.sanitizeForFilename(" gj-01 xx 0001 "))
        val traversed = WhatsAppDetailsParser.sanitizeForFilename("../../etc/passwd")
        assertEquals("ETCPASSWD", traversed)
        assertTrue(!traversed.contains("/") && !traversed.contains("."))
        assertEquals("VEHICLE", WhatsAppDetailsParser.sanitizeForFilename("  ---***///  "))
        assertEquals("VEHICLE", WhatsAppDetailsParser.sanitizeForFilename(""))
    }

    @Test
    fun extractsLastFiveCharsFromFullOrPartialEngineNumber() {
        assertEquals("39749", WhatsAppDetailsParser.extractEngineLast5("Z12ENF539749"))
        assertEquals("23456", WhatsAppDetailsParser.extractEngineLast5(" k12mp-123456 "))
        assertEquals("39749", WhatsAppDetailsParser.extractEngineLast5("39749"))
        assertEquals("123", WhatsAppDetailsParser.extractEngineLast5("123"))
        assertEquals("", WhatsAppDetailsParser.extractEngineLast5("  ---  "))
    }

    @Test
    fun buildsManualActvCommandUpdatingOnlyMiddleSixDigits() {
        assertEquals(
            "9002481874",
            WhatsAppDetailsParser.extractActvTargetNumber("Kindly send ACTV,491065,9002481874 to SIM")
        )
        assertEquals(
            "9002481874",
            WhatsAppDetailsParser.extractActvTargetNumber("ACTV,548422_9002481874")
        )
        assertEquals(
            "ACTV,491065,9002481874",
            WhatsAppDetailsParser.buildManualActvCommand("491065")
        )
        assertEquals(
            "ACTV,623003,9002481874",
            WhatsAppDetailsParser.buildManualActvCommand("623003", fallbackTarget = "+91 9002481874")
        )
        assertEquals(
            "ACTV,623003,9876543210",
            WhatsAppDetailsParser.buildManualActvCommand(
                actvCode = "623003",
                rawMessage = "Send ACTV,623003,9876543210 now",
                fallbackTarget = "9002481874"
            )
        )
        assertEquals("", WhatsAppDetailsParser.buildManualActvCommand("12345"))
    }

    @Test
    fun extractsTwoAttachedDeviceMobilesFromWhatsAppAndVahanWithoutFalsePositives() {
        val wa = """
            *Details* ✓
            UID: 100000000000001
            Vahan: GPSB4GA000000000001
            IMEI: 860000000000001
            ICCID: 89910000000000000001
            Phone 1: 9876543210
            Phone 2: +91 9123456789
        """.trimIndent()
        val parsed = WhatsAppDetailsParser.parseDeviceMessage(wa)
        assertEquals("9876543210", parsed.phone1)
        assertEquals("9123456789", parsed.phone2)

        // Vahan Activation SMS + E-SIM row with 13-digit M2M MSISDNs (must exclude ACTV server 9002481874 & IMEI)
        val vahanSms = "Kindly send the activation message ACTV,491065,9002481874/ 919002481874 to the Primary MSISDN (5759512345678) / Secondary MSISDN (5759598765432)"
        val extracted = WhatsAppDetailsParser.extractDeviceMobiles(
            sources = listOf(vahanSms),
            excludeIds = listOf("864000080556827", "89910000000000000001"),
            allowUnlabeledFallback = true
        )
        assertEquals(listOf("5759512345678", "5759598765432"), extracted)

        // Split across Activation SMS (Primary) and E-SIM Details (Fallback)
        val split = WhatsAppDetailsParser.extractDeviceMobiles(
            sources = listOf(
                "Send ACTV,623003,9002481874 to Primary MSISDN (5759511111111)",
                "Primary: 5759511111111 | Fallback: 5759522222222 | Validity: 2029-02-01"
            ),
            excludeIds = listOf("864000080556827"),
            allowUnlabeledFallback = true
        )
        assertEquals(listOf("5759511111111", "5759522222222"), split)
    }
}
