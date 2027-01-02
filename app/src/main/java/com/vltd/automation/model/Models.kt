package com.vltd.automation.model

import java.io.File
import java.util.Locale

data class SelectOption(
    val code: String,
    val label: String
) {
    override fun toString(): String = label
}

data class ParsedDeviceDetails(
    val vahanSerial: String = "",
    val imei: String = "",
    val iccid: String = "",
    val uid: String = "",
    val deviceType: String = "",
    val phone1: String = "",
    val phone2: String = "",
    val rawText: String = ""
)

enum class RegistrationType(val vahanCode: String) {
    OLD_VEHICLE("R"),
    NEW_VEHICLE("C")
}

enum class VahanLoginProfile(val id: String, val displayName: String) {
    BULL("bull", "Bull"),
    TRAXSMART("traxsmart", "Traxsmart");

    companion object {
        fun fromId(raw: String?): VahanLoginProfile =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: BULL
    }
}

data class AddVltdInput(
    val vahanSerial: String,
    val regType: RegistrationType,
    val oldRegNo: String = "",
    val chassisNo: String = "",
    val engineLast5: String = "",
    val stateCode: String = "GJ",
    val rtoCode: String = ""
) {
    fun primaryVehicleKey(): String = when (regType) {
        RegistrationType.OLD_VEHICLE -> oldRegNo.trim().uppercase(Locale.US)
        RegistrationType.NEW_VEHICLE -> chassisNo.trim().uppercase(Locale.US)
    }
}

data class ActivationCheckItem(
    val name: String,
    val passed: Boolean,
    val rawPacket: String,
    val message: String,
    val timeOrValidity: String,
    val fullRowText: String = ""
)

data class ActivationStatusResult(
    val vehicleKey: String = "",
    val deviceSrNo: String = "",
    val imei: String = "",
    val iccid: String = "",
    val serviceProvider: String = "",
    val checks: List<ActivationCheckItem> = emptyList(),
    val actvCode: String = "",
    val actvCommand: String = "",
    val deviceMobile1: String = "",
    val deviceMobile2: String = "",
    val esimValidity: String = "",
    val hasFinalFormInputs: Boolean = false,
    val vehicleLabel: String = ""
) {
    fun findCheck(keyword: String): ActivationCheckItem? =
        checks.firstOrNull { it.name.contains(keyword, ignoreCase = true) }

    private fun findCheckWord(word: String): ActivationCheckItem? {
        val re = Regex("""(?<![A-Za-z0-9])${Regex.escape(word)}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        return checks.firstOrNull { re.containsMatchIn(it.name) }
    }

    private fun findAnyCheck(vararg keywords: String): ActivationCheckItem? =
        keywords.firstNotNullOfOrNull { kw -> findCheck(kw) }

    private fun findCheckExcluding(
        includeKeywords: Array<String>,
        excludeKeywords: Array<String>
    ): ActivationCheckItem? = includeKeywords.firstNotNullOfOrNull { kw ->
        checks.firstOrNull { item ->
            item.name.contains(kw, ignoreCase = true) &&
                excludeKeywords.none { ex -> item.name.contains(ex, ignoreCase = true) }
        }
    }

    val loginPassed: Boolean
        get() = (findCheck("Login") ?: findCheckWord("LGN"))?.passed == true
    val pvtPassed: Boolean
        get() = (findCheckWord("PVT") ?: findCheck("Position"))?.passed == true
    val healthPassed: Boolean
        get() = (findCheck("Health") ?: findCheckWord("HEL"))?.passed == true
    val emrOnPassed: Boolean
        get() = findCheckExcluding(
            includeKeywords = arrayOf("Emergency ON", "EMR ON", "Panic ON", "SOS ON", "Emergency Alert"),
            excludeKeywords = arrayOf("OFF", "Stop", "Clear", "SEM")
        )?.passed == true
    val emrOffPassed: Boolean
        get() = (findAnyCheck(
            "Emergency OFF",
            "EMR OFF",
            "Panic OFF",
            "SOS OFF",
            "Stop Emergency",
            "Emergency Stop"
        ) ?: findCheckWord("SEM"))?.passed == true
    val esimPassed: Boolean get() = findAnyCheck("E-SIM", "E SIM", "ESIM")?.passed == true
    val actvSmsPassed: Boolean
        get() = findAnyCheck("Activation SMS", "ACTV SMS", "SMS Response")?.passed == true

    val passedCount: Int
        get() = listOf(
            loginPassed,
            pvtPassed,
            healthPassed,
            emrOnPassed,
            emrOffPassed,
            esimPassed,
            actvSmsPassed
        ).count { it }

    val allSevenPassed: Boolean
        get() = checks.size >= 7 && passedCount == 7
}

enum class BannerSeverity {
    INFO,
    RUNNING,
    SUCCESS,
    WARNING,
    ERROR
}

enum class PortalTab {
    VAHAN,
    GPSBULL
}

data class SavedFileEntry(
    val file: File,
    val displayName: String,
    val category: String,
    val publicLocation: String,
    val sizeBytes: Long,
    val modifiedMs: Long
)
