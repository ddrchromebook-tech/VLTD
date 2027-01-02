package com.vltd.automation.parser

import com.vltd.automation.model.ParsedDeviceDetails
import java.util.Locale

object WhatsAppDetailsParser {

    // WhatsApp often injects zero-width/directional marks and non-breaking spaces when copying messages
    private val INVISIBLE_CHARS_REGEX = Regex("[\u200B-\u200F\u202A-\u202E\uFEFF]")
    private val NBSP_REGEX = Regex("\u00A0")

    // Matches: "Vahan: GPSB4GA...", "Vahan No.: GPSB4GA...", "Vahan Serial No: GPSB4GA...", "*Vahan:* GPSB4GA..."
    // Requires at least one digit in the captured serial token so prose headers like "Vahan - Registration" are skipped.
    private val VAHAN_LABEL_REGEX = Regex(
        pattern = """(?i)[*_~`]?\bVahan(?:[ \t]+(?:No\.?|Number|Serial(?:[ \t]+(?:No\.?|Number))?|Sr\.?[ \t]*No\.?|ID))?[ \t*_~`]*[:=\-][ \t*_~`]*((?=[A-Za-z0-9\-_]*\d)[A-Za-z0-9][A-Za-z0-9\-_]{5,29})"""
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
        pattern = """(?i)[*_~`]?\bDevice[ \t]+Type[ \t*_~`]*[:=\-][ \t*_~`]*([^\r\n]+)"""
    )

    // Matches ACTV,548422,9002481874/... (including underscore-delimited suffixes) from Vahan Activation SMS Response row
    private val ACTV_CODE_PRIMARY_REGEX = Regex(
        pattern = """(?i)\bACTV[ \t]*,[ \t]*(?<!\d)(\d{6})(?!\d)"""
    )

    private val ACTV_CODE_FALLBACK_REGEX = Regex(
        pattern = """(?i)\bACTV(?:[ \t]+(?:code|pin|otp))?[^\d]{0,6}(?<!\d)(\d{6})(?!\d)"""
    )

    private val ACTV_CODE_LABEL_FALLBACK_REGEX = Regex(
        pattern = """(?i)\bactivation[ \t]+(?:code|pin|otp)[ \t]*[:=\-]?[ \t]*(?<!\d)(\d{6})(?!\d)"""
    )

    private val ACTV_TARGET_PHONE_REGEX = Regex(
        pattern = """(?i)\bACTV[ \t]*[,_:\- ]+\d{6}[ \t]*[,_:\-/ ]+(?:\+?91)?(\d{10})(?!\d)"""
    )

    const val DEFAULT_ACTV_SMS_TARGET = "9002481874"

    private val BARE_SINGLE_TOKEN_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9\\-_]{5,29}$")
    private val BARE_IMEI_REGEX = Regex("^[0-9]{15}$")
    private val BARE_ICCID_REGEX = Regex("^89[0-9]{16,20}[A-Fa-f]?$")

    internal const val MAX_FILENAME_TOKEN_LEN = 48

    private fun normalize(raw: String): String =
        raw.replace(INVISIBLE_CHARS_REGEX, "")
            .replace(NBSP_REGEX, " ")
            .trim()

    fun parseDeviceMessage(raw: String): ParsedDeviceDetails {
        val text = normalize(raw)
        if (text.isEmpty()) return ParsedDeviceDetails()

        val isSingleLine = !text.contains('\n') && !text.contains('\r')
        val compactSingleLine = if (isSingleLine) text.replace(Regex("\\s+"), "") else ""

        val isBareImei = isSingleLine && BARE_IMEI_REGEX.matches(compactSingleLine)
        val isBareIccid = isSingleLine && BARE_ICCID_REGEX.matches(compactSingleLine)
        val isBareAlphaSerial = isSingleLine &&
            BARE_SINGLE_TOKEN_REGEX.matches(compactSingleLine) &&
            compactSingleLine.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            compactSingleLine.any { it in '0'..'9' } &&
            !isBareIccid &&
            !isBareImei

        val vahan = VAHAN_LABEL_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase(Locale.US)
            ?: GPSBULL_SERIAL_FALLBACK_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase(Locale.US)
            ?: if (isBareAlphaSerial) compactSingleLine.uppercase(Locale.US) else ""

        val imei = IMEI_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()
            ?: if (isBareImei) compactSingleLine else ""

        val iccid = ICCID_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.uppercase(Locale.US)
            ?: if (isBareIccid) compactSingleLine.uppercase(Locale.US) else ""

        val uid = UID_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val deviceType = DEVICE_TYPE_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.trim('*', '_', '~', '`')
            ?.replace(Regex("[*~`]"), "")
            ?.replace(Regex("[ \\t]{2,}"), " ")
            ?.trim()
            .orEmpty()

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
     * Extracts the 10-digit SMS target number after the 6-digit ACTV code if present in Vahan's
     * Activation SMS text (e.g. "ACTV,491065,9002481874" -> "9002481874").
     */
    fun extractActvTargetNumber(text: String): String {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return ""
        return ACTV_TARGET_PHONE_REGEX.find(normalized)?.groupValues?.getOrNull(1).orEmpty()
    }

    /**
     * Builds the manual ACTV command `ACTV,<6-digit-code>,<target-number>` (e.g. `ACTV,491065,9002481874`)
     * so only the middle 6 digits change automatically for each vehicle.
     */
    fun buildManualActvCommand(
        actvCode: String,
        rawMessage: String = "",
        fallbackTarget: String = DEFAULT_ACTV_SMS_TARGET
    ): String {
        val codeDigits = normalize(actvCode).filter { it.isDigit() }.takeIf { it.length == 6 }
            ?: extractActvCode(rawMessage)
        if (codeDigits.length != 6) return ""
        val extractedTarget = extractActvTargetNumber(rawMessage)
        val cleanFallback = normalize(fallbackTarget).filter { it.isDigit() }.let { d ->
            when {
                d.length == 12 && d.startsWith("91") -> d.substring(2)
                d.length == 11 && d.startsWith("0") -> d.substring(1)
                d.length == 10 -> d
                else -> DEFAULT_ACTV_SMS_TARGET
            }
        }
        val target = extractedTarget.ifBlank { cleanFallback }
        return "ACTV,$codeDigits,$target"
    }

    /**
     * Normalizes a directly typed or pasted Vahan Serial Number.
     * If the user pasted a labeled line ("Vahan: GPSB4GA...", "Vahan - GPSB4GA...") or full *Details* block
     * into the serial field, extracts the serial cleanly; otherwise strips whitespace/invisible chars and uppercases.
     */
    fun normalizeDirectVahanSerial(raw: String): String {
        val text = normalize(raw)
        if (text.isEmpty()) return ""
        if (text.contains('\n') || text.contains('\r') || text.contains(':') || text.contains('=') ||
            VAHAN_LABEL_REGEX.containsMatchIn(text)
        ) {
            val extracted = parseDeviceMessage(text).vahanSerial
            if (extracted.isNotBlank()) return extracted
        }
        return text.replace(Regex("\\s+"), "").uppercase(Locale.US)
    }

    /**
     * Extracts the last 5 alphanumeric characters from a full or partial Engine Number
     * (e.g. "Z12ENF539749" -> "39749", "39749" -> "39749").
     */
    fun extractEngineLast5(raw: String): String {
        val cleaned = normalize(raw)
            .uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]"), "")
        return if (cleaned.length > 5) cleaned.takeLast(5) else cleaned
    }

    fun sanitizeForFilename(input: String): String {
        val cleaned = normalize(input)
            .uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]"), "")
            .take(MAX_FILENAME_TOKEN_LEN)
        return cleaned.ifBlank { "VEHICLE" }
    }
}
