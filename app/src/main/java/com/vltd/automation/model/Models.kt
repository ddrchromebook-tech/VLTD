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
    val timeOrValidity: String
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
    val hasFinalFormInputs: Boolean = false
) {
    fun findCheck(keyword: String): ActivationCheckItem? =
        checks.firstOrNull { it.name.contains(keyword, ignoreCase = true) }

    val loginPassed: Boolean get() = findCheck("Login")?.passed == true
    val pvtPassed: Boolean get() = findCheck("PVT")?.passed == true
    val healthPassed: Boolean get() = findCheck("Health")?.passed == true
    val emrOnPassed: Boolean get() = findCheck("Emergency ON")?.passed == true
    val emrOffPassed: Boolean get() = findCheck("Emergency OFF")?.passed == true
    val esimPassed: Boolean get() = findCheck("E-SIM")?.passed == true
    val actvSmsPassed: Boolean get() = findCheck("Activation Sms")?.passed == true

    val passedCount: Int get() = checks.count { it.passed }
    val allSevenPassed: Boolean
        get() = checks.size >= 7 &&
            loginPassed && pvtPassed && healthPassed &&
            emrOnPassed && emrOffPassed && esimPassed && actvSmsPassed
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
