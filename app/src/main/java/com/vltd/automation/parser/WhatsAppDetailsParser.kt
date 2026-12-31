package com.vltd.automation.parser

import com.vltd.automation.model.ParsedDeviceDetails

object WhatsAppDetailsParser {

    // WhatsApp often injects zero-width/directional marks and non-breaking spaces when copying messages
    private val INVISIBLE_CHARS_REGEX = Regex("[\u200B-\u200F\u202A-\u202E\uFEFF]")
    private val NBSP_REGEX = Regex("\u00A0")

    // Matches: "Vahan: GPSB4GA...", "Vahan No.: GPSB4GA...", "*Vahan:* GPSB4GA...", "*Vahan* : *GPSB4GA...*"
    private val VAHAN_LABEL_REGEX = Regex(
        pattern = """(?i)[*_~`]?\bVahan(?:[ \t]+(?:No\.?|Number|Serial|Sr\.?[ \t]*No\.?|ID))?[ \t*_~`]*[:=\-][ \t*_~`]*([A-Za-z0-9][A-Za-z0-9\-_]{5,29})"""
    )

    // Fallback: standalone GPSBULL Vahan serial pattern (e.g. GPSB4GA122670567997)
    private val GPSBULL_SERIAL_FALLBACK_REGEX = Regex(
        pattern = """\b(GPSB[A-Z0-9]{8,26})\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val IMEI_REGEX = Regex(
        pattern = """(?i)[*_~`]?\bIMEI(?:[ \t]+(?:No\.?|Number))?[ \t*_~`]*[:=\-][ \t*_~`]*(\d{14,17})\b"""
    )

    private val ICCID_REGEX = Regex(
        pattern = """(?i)[*_~`]?\b(?:SIM[ \t]+)?ICC[ \t\-]*ID(?:[ \t]+(?:No\.?|Number))?[ \t*_~`]*[:=\-][ \t*_~`]*([A-Za-z0-9]{15,24})\b"""
    )

    private val UID_REGEX = Regex(
        pattern = """(?i)[*_~`]?\bUID(?:[ \t]+(?:No\.?|Number))?[ \t*_~`]*[:=\-][ \t*_~`]*([A-Za-z0-9]{6,25})\b"""
    )

    private val DEVICE_TYPE_REGEX = Regex(
        pattern = """(?i)[*_~`]?\bDevice[ \t]+Type[ \t*_~`]*[:=\-][ \t*_~`]*([^\r\n*_~`]+?)[ \t*_~`]*(?:\r?\n|$)"""
    )

    // Matches ACTV,548422,9002481874/... from Vahan Activation SMS Response row
    private val ACTV_CODE_PRIMARY_REGEX = Regex(
        pattern = """(?i)\bACTV[ \t]*,[ \t]*(\d{6})\b"""
    )

    private val ACTV_CODE_FALLBACK_REGEX = Regex(
        pattern = """(?i)\bACTV[^\d]{0,6}(\d{6})\b"""
    )

    private val ACTV_CODE_LABEL_FALLBACK_REGEX = Regex(
        pattern = """(?i)\bactivation[ \t]+(?:code|pin|otp)[ \t]*[:=\-]?[ \t]*(\d{6})\b"""
    )

    private val BARE_SINGLE_TOKEN_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9\\-_]{5,29}$")
    private val BARE_IMEI_REGEX = Regex("^[0-9]{15}$")
    private val BARE_ICCID_REGEX = Regex("^89[0-9]{16,20}[A-Fa-f]?$")

    private fun normalize(raw: String): String =
        raw.replace(INVISIBLE_CHARS_REGEX, "")
            .replace(NBSP_REGEX, " ")
            .trim()

    fun parseDeviceMessage(raw: String): ParsedDeviceDetails {
        val text = normalize(raw)
        if (text.isEmpty()) return ParsedDeviceDetails()

        val isSingleLine = !text.contains('\n') && !text.contains('\r')
        val compactSingleLine = if (isSingleLine) text.replace(Regex("\\s+"), "") else ""

        val isBareImei = BARE_IMEI_REGEX.matches(text)
        val isBareIccid = BARE_ICCID_REGEX.matches(text)
        val isBareAlphaSerial = isSingleLine &&
            BARE_SINGLE_TOKEN_REGEX.matches(compactSingleLine) &&
            compactSingleLine.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            !BARE_ICCID_REGEX.matches(compactSingleLine) &&
            !BARE_IMEI_REGEX.matches(compactSingleLine)

        val vahan = VAHAN_LABEL_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            ?: GPSBULL_SERIAL_FALLBACK_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            ?: if (isBareAlphaSerial) compactSingleLine.uppercase() else ""

        val imei = IMEI_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()
            ?: if (isBareImei) text else ""

        val iccid = ICCID_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            ?: if (isBareIccid) text.uppercase() else ""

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
        val normalized = normalize(text)
        if (normalized.isEmpty()) return ""
        return ACTV_CODE_PRIMARY_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?: ACTV_CODE_FALLBACK_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?: ACTV_CODE_LABEL_FALLBACK_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?: ""
    }

    /**
     * Normalizes a directly typed or pasted Vahan Serial Number.
     * If the user pasted a labeled line ("Vahan: GPSB4GA...") or full *Details* block into the
     * serial field, extracts the serial cleanly; otherwise strips whitespace/invisible chars and uppercases.
     */
    fun normalizeDirectVahanSerial(raw: String): String {
        val text = normalize(raw)
        if (text.isEmpty()) return ""
        if (text.contains('\n') || text.contains('\r') || text.contains(':') || text.contains('=')) {
            val extracted = parseDeviceMessage(text).vahanSerial
            if (extracted.isNotBlank()) return extracted
        }
        return text.replace(Regex("\\s+"), "").uppercase()
    }

    fun sanitizeForFilename(input: String): String {
        val cleaned = normalize(input).uppercase().replace(Regex("[^A-Z0-9]"), "")
        return cleaned.ifBlank { "VEHICLE" }
    }
}
