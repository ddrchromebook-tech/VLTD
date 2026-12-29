package com.vltd.automation

import com.vltd.automation.parser.WhatsAppDetailsParser
import org.junit.Assert.assertEquals
import org.junit.Test

class WhatsAppDetailsParserTest {

    @Test
    fun parsesStandardWhatsAppDetailsBlock() {
        val sample = """
            *Details* ✓
            UID: 261217170567997
            Vahan: GPSB4GA122670567997
            IMEI: 864000082479879
            ICCID: 89914909100062392648
            Device Type: Growspace
            Phone 1: 5754343890213
        """.trimIndent()

        val parsed = WhatsAppDetailsParser.parseDeviceMessage(sample)
        assertEquals("GPSB4GA122670567997", parsed.vahanSerial)
        assertEquals("864000082479879", parsed.imei)
        assertEquals("89914909100062392648", parsed.iccid)
        assertEquals("261217170567997", parsed.uid)
        assertEquals("Growspace", parsed.deviceType)
    }

    @Test
    fun parsesAlternateFormatsAndFallbackSerial() {
        val alt = "Device info -> vahan no - gpsb4ga112661358896 | imei=866192079488589"
        val parsed = WhatsAppDetailsParser.parseDeviceMessage(alt)
        assertEquals("GPSB4GA112661358896", parsed.vahanSerial)
        assertEquals("866192079488589", parsed.imei)

        val bare = "Just serial GPSB4GA102680753160 here"
        assertEquals("GPSB4GA102680753160", WhatsAppDetailsParser.parseDeviceMessage(bare).vahanSerial)
    }

    @Test
    fun extractsActvSixDigitCodeFromVahanMessage() {
        val msg = "Kindly send the activation message ACTV,548422,9002481874/ 919873012938 to the Primary MSISDN (5754343446327)"
        assertEquals("548422", WhatsAppDetailsParser.extractActvCode(msg))
    }

    @Test
    fun sanitizesVehicleFilenameProperly() {
        assertEquals("GJ06BX6624", WhatsAppDetailsParser.sanitizeForFilename(" gj-06 bx 6624 "))
    }
}
