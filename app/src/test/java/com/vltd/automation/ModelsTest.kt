package com.vltd.automation

import com.vltd.automation.model.ActivationCheckItem
import com.vltd.automation.model.ActivationStatusResult
import com.vltd.automation.model.AddVltdInput
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.model.SelectOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {

    @Test
    fun selectOptionToStringReturnsLabel() {
        val opt = SelectOption("6", "GJ06 - VADODARA")
        assertEquals("GJ06 - VADODARA", opt.toString())
    }

    @Test
    fun addVltdInputPrimaryVehicleKeyFollowsRegistrationType() {
        assertEquals("R", RegistrationType.OLD_VEHICLE.vahanCode)
        assertEquals("C", RegistrationType.NEW_VEHICLE.vahanCode)

        val oldInput = AddVltdInput(
            vahanSerial = "GPSB4GA000000000001",
            regType = RegistrationType.OLD_VEHICLE,
            oldRegNo = "  gj01xx0001 ",
            chassisNo = "CHASSIS000000001"
        )
        assertEquals("GJ01XX0001", oldInput.primaryVehicleKey())

        val newInput = AddVltdInput(
            vahanSerial = "GPSB4GA000000000001",
            regType = RegistrationType.NEW_VEHICLE,
            oldRegNo = "GJ01XX0001",
            chassisNo = "  ch00000000000001 "
        )
        assertEquals("CH00000000000001", newInput.primaryVehicleKey())
    }

    @Test
    fun activationStatusResultEvaluatesAllSevenChecksAndAlternateKeywords() {
        val checks = listOf(
            checkItem("Login Packet", true),
            checkItem("PVT Packet", true),
            checkItem("Health Packet", true),
            checkItem("EMR ON Alert", true),
            checkItem("Panic OFF Alert", true),
            checkItem("eSIM Validity", true),
            checkItem("SMS Response", true)
        )
        val result = ActivationStatusResult(checks = checks)
        assertTrue(result.loginPassed)
        assertTrue(result.pvtPassed)
        assertTrue(result.healthPassed)
        assertTrue(result.emrOnPassed)
        assertTrue(result.emrOffPassed)
        assertTrue(result.esimPassed)
        assertTrue(result.actvSmsPassed)
        assertEquals(7, result.passedCount)
        assertTrue(result.allSevenPassed)
    }

    @Test
    fun activationStatusResultCapsPassedCountAtSevenEvenWithExtraRows() {
        val extraChecks = listOf(
            checkItem("Login", true),
            checkItem("PVT", true),
            checkItem("Health", true),
            checkItem("Emergency ON", true),
            checkItem("Emergency OFF", true),
            checkItem("E-SIM Details", true),
            checkItem("Activation Sms Response", true),
            checkItem("Extra Diagnostics 1", true),
            checkItem("Extra Diagnostics 2", true),
            checkItem("Extra Diagnostics 3", true)
        )
        val full = ActivationStatusResult(checks = extraChecks)
        assertEquals(7, full.passedCount)
        assertTrue(full.allSevenPassed)

        val missingOne = ActivationStatusResult(
            checks = extraChecks.map {
                if (it.name.contains("Activation Sms")) it.copy(passed = false) else it
            }
        )
        assertEquals(6, missingOne.passedCount)
        assertFalse(missingOne.allSevenPassed)
    }

    @Test
    fun activationStatusResultHandlesSpaceAndCaseVariantsForEsimAndActvSms() {
        val checks = listOf(
            checkItem("login", true),
            checkItem("pvt", true),
            checkItem("health", true),
            checkItem("emergency on", true),
            checkItem("emergency off", true),
            checkItem("E SIM Details", true),
            checkItem("activation sms response", true)
        )
        val result = ActivationStatusResult(checks = checks)
        assertTrue(result.esimPassed)
        assertTrue(result.actvSmsPassed)
        assertEquals(7, result.passedCount)
        assertTrue(result.allSevenPassed)
    }

    private fun checkItem(name: String, passed: Boolean) = ActivationCheckItem(
        name = name,
        passed = passed,
        rawPacket = "",
        message = "",
        timeOrValidity = ""
    )
}
