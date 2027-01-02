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

    // Matches the entire ACTV command segment ("ACTV,491065,9002481874/ 919002481874") so its server
    // destination number is stripped before extracting the device's 2 attached SIM/MSISDN numbers.
    private val ACTV_COMMAND_CLAUSE_REGEX = Regex(
        pattern = """(?i)\bACTV[ \t]*[,_:\- ]+\d{6}(?:[ \t]*[,_:\-/ ]+\+?\d{10,13})+"""
    )

    private val LABELED_DEVICE_NUMBER_REGEX = Regex(
        pattern = """(?i)[*_~`]?\b(?:primary|secondary|fallback|alternate|alt|sim|phone|mobile|mob|msisdn)(?:[ \t]*(?:no\.?|number|mobile|phone|sim|msisdn))?[ \t]*[12]?[ \t*_~`]*(?:[:=\-][ \t*_~`]*|\([ \t]*)(\+?\d[\d \-]{8,15}\d)(?:[ \t]*[/,&][ \t]*(\+?\d[\d \-]{8,15}\d))?"""
    )

    private val STANDALONE_DEVICE_NUMBER_REGEX = Regex(
        pattern = """(?<![A-Za-z0-9])(\+?\d{10,13})(?![A-Za-z0-9])"""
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

        val deviceMobiles = extractDeviceMobiles(
            sources = listOf(text),
            excludeIds = listOf(vahan, imei, iccid, uid)
        )

        return ParsedDeviceDetails(
            vahanSerial = vahan,
            imei = imei,
            iccid = iccid,
            uid = uid,
            deviceType = deviceType,
            phone1 = deviceMobiles.getOrElse(0) { "" },
            phone2 = deviceMobiles.getOrElse(1) { "" },
            rawText = raw
        )
    }

    /**
     * Normalizes an extracted device SIM mobile (10-digit Indian mobile) or M2M eSIM MSISDN (13-digit).
     * Strips leading +91/0 only on 11-12 digit Indian mobile numbers; preserves 13-digit M2M MSISDNs verbatim.
     */
    internal fun normalizeDeviceMobileOrMsisdn(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length == 13 -> digits
            digits.length == 12 && digits.startsWith("91") && digits[2] in '6'..'9' -> digits.substring(2)
            digits.length == 11 && digits.startsWith("0") && digits[1] in '6'..'9' -> digits.substring(1)
            digits.length == 10 -> digits
            digits.length in 11..12 -> digits
            else -> ""
        }
    }

    /**
     * Extracts up to 2 distinct mobile / MSISDN numbers attached to the VLTD device from Vahan's
     * Activation SMS / E-SIM / device table rows or WhatsApp *Details* messages.
     * Strips ACTV command clauses (so Vahan's server number like 9002481874 is never picked) and
     * strictly excludes IMEI, ICCID, UID, and duplicate entries.
     */
    fun extractDeviceMobiles(
        sources: List<String>,
        excludeIds: List<String> = emptyList(),
        allowUnlabeledFallback: Boolean = false
    ): List<String> {
        val excludedNormalized = mutableSetOf<String>()
        excludeIds.forEach { id ->
            val digits = id.filter { it.isDigit() }
            if (digits.isNotEmpty()) {
                excludedNormalized.add(digits)
                val norm = normalizeDeviceMobileOrMsisdn(digits)
                if (norm.isNotEmpty()) excludedNormalized.add(norm)
            }
        }

        val cleanedSources = sources.map { src ->
            val norm = normalize(src)
            // Capture any ACTV server target numbers to exclude them even if repeated elsewhere
            ACTV_COMMAND_CLAUSE_REGEX.findAll(norm).forEach { m ->
                STANDALONE_DEVICE_NUMBER_REGEX.findAll(m.value).forEach { nm ->
                    val d = nm.groupValues[1].filter { it.isDigit() }
                    if (d.length >= 10) {
                        excludedNormalized.add(d)
                        val n = normalizeDeviceMobileOrMsisdn(d)
                        if (n.isNotEmpty()) excludedNormalized.add(n)
                    }
                }
            }
            ACTV_COMMAND_CLAUSE_REGEX.replace(norm, " ")
        }.filter { it.isNotBlank() }

        val found = LinkedHashSet<String>()
        fun tryAdd(rawCandidate: String) {
            if (found.size >= 2) return
            val rawDigits = rawCandidate.filter { it.isDigit() }
            if (rawDigits.length !in 10..13) return
            // Skip ICCID-like prefixes if truncated or 15-digit IMEIs
            val normalized = normalizeDeviceMobileOrMsisdn(rawDigits)
            if (normalized.isEmpty()) return
            if (rawDigits in excludedNormalized || normalized in excludedNormalized) return
            // Reject obvious all-zero / trivial sequences
            if (normalized.all { it == '0' }) return
            found.add(normalized)
        }

        // Pass 1: Explicitly labeled Phone / Mobile / SIM / Primary / Secondary / Fallback MSISDN fields
        for (src in cleanedSources) {
            if (found.size >= 2) break
            LABELED_DEVICE_NUMBER_REGEX.findAll(src).forEach { match ->
                tryAdd(match.groupValues.getOrElse(1) { "" })
                tryAdd(match.groupValues.getOrElse(2) { "" })
            }
        }

        // Pass 2 (optional, for Vahan E-SIM/Activation rows & table cells): standalone 10-13 digit MSISDN/mobile tokens
        if (allowUnlabeledFallback && found.size < 2) {
            for (src in cleanedSources) {
                if (found.size >= 2) break
                STANDALONE_DEVICE_NUMBER_REGEX.findAll(src).forEach { match ->
                    tryAdd(match.groupValues[1])
                }
            }
        }

        return found.toList()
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
