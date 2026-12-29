package com.vltd.automation.parser

import com.vltd.automation.model.ParsedDeviceDetails

object WhatsAppDetailsParser {

    // Matches: "Vahan: GPSB4GA122670567997", "Vahan No - GPSB4GA...", "*Vahan:* GPSB4GA..."
    private val VAHAN_LABEL_REGEX = Regex(
        pattern = """(?i)\*?\bVahan(?:\s*(?:No|Number|Serial|Sr\.?\s*No\.?|ID))?\*?\s*[:=\-]\s*\*?([A-Za-z0-9][A-Za-z0-9\-_]{5,29})\*?"""
    )

    // Fallback: standalone GPSBULL Vahan serial pattern (e.g. GPSB4GA122670567997)
    private val GPSBULL_SERIAL_FALLBACK_REGEX = Regex(
        pattern = """\b(GPSB[A-Z0-9]{8,26})\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val IMEI_REGEX = Regex(
        pattern = """(?i)\*?\bIMEI(?:\s*(?:No|Number))?\*?\s*[:=\-]\s*\*?(\d{14,17})\*?"""
    )

    private val ICCID_REGEX = Regex(
        pattern = """(?i)\*?\bICC\s*ID(?:\s*(?:No|Number))?\*?\s*[:=\-]\s*\*?([A-Za-z0-9]{15,24})\*?"""
    )

    private val UID_REGEX = Regex(
        pattern = """(?i)\*?\bUID\*?\s*[:=\-]\s*\*?([A-Za-z0-9]{6,25})\*?"""
    )

    private val DEVICE_TYPE_REGEX = Regex(
        pattern = """(?i)\*?\bDevice\s*Type\*?\s*[:=\-]\s*\*?([^\r\n*]+?)\*?(?:\r?\n|$)"""
    )

    // Matches ACTV,548422,9002481874/... from Vahan Activation SMS Response row
    private val ACTV_CODE_PRIMARY_REGEX = Regex(
        pattern = """(?i)\bACTV\s*,\s*(\d{6})\b"""
    )

    private val ACTV_CODE_FALLBACK_REGEX = Regex(
        pattern = """(?i)\bACTV[^\d]{0,6}(\d{6})\b"""
    )

    fun parseDeviceMessage(raw: String): ParsedDeviceDetails {
        val text = raw.trim()
        if (text.isEmpty()) return ParsedDeviceDetails()

        val vahan = VAHAN_LABEL_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            ?: GPSBULL_SERIAL_FALLBACK_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            ?: if (text.matches(Regex("^[A-Za-z0-9]{10,30}$"))) text.uppercase() else ""

        val imei = IMEI_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val iccid = ICCID_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase().orEmpty()
        val uid = UID_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val deviceType = DEVICE_TYPE_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()

        return ParsedDeviceDetails(
            vahanSerial = vahan,
            imei = imei,
            iccid = iccid,
            uid = uid,
            deviceType = deviceType,
            rawText = raw
        )
    }

    fun extractActvCode(text: String): String {
        if (text.isBlank()) return ""
        return ACTV_CODE_PRIMARY_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?: ACTV_CODE_FALLBACK_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?: ""
    }

    fun sanitizeForFilename(input: String): String {
        val cleaned = input.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
        return cleaned.ifBlank { "VEHICLE" }
    }
}
