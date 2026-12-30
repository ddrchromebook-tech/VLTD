package com.vltd.automation.model

import java.io.File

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
    val rawText: String = ""
)

enum class RegistrationType(val vahanCode: String) {
    OLD_VEHICLE("R"),
    NEW_VEHICLE("C")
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
        RegistrationType.OLD_VEHICLE -> oldRegNo.trim().uppercase()
        RegistrationType.NEW_VEHICLE -> chassisNo.trim().uppercase()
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
    val esimValidity: String = "",
    val hasFinalFormInputs: Boolean = false,
    val vehicleLabel: String = ""
) {
    fun findCheck(keyword: String): ActivationCheckItem? =
        checks.firstOrNull { it.name.contains(keyword, ignoreCase = true) }

    private fun findAnyCheck(vararg keywords: String): ActivationCheckItem? =
        keywords.firstNotNullOfOrNull { kw -> findCheck(kw) }

    val loginPassed: Boolean get() = findAnyCheck("Login")?.passed == true
    val pvtPassed: Boolean get() = findAnyCheck("PVT")?.passed == true
    val healthPassed: Boolean get() = findAnyCheck("Health")?.passed == true
    val emrOnPassed: Boolean get() = findAnyCheck("Emergency ON", "EMR ON", "Panic ON")?.passed == true
    val emrOffPassed: Boolean get() = findAnyCheck("Emergency OFF", "EMR OFF", "Panic OFF")?.passed == true
    val esimPassed: Boolean get() = findAnyCheck("E-SIM", "eSIM", "ESIM")?.passed == true
    val actvSmsPassed: Boolean
        get() = findAnyCheck("Activation Sms", "Activation SMS", "ACTV SMS", "SMS Response")?.passed == true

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
