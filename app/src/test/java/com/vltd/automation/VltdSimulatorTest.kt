package com.vltd.automation

import com.vltd.automation.model.ActivationCheckItem
import com.vltd.automation.model.ActivationStatusResult
import com.vltd.automation.simulator.ActivationCheckSnapshot
import com.vltd.automation.simulator.GeoLinkParser
import com.vltd.automation.simulator.RtoCoordinates
import com.vltd.automation.simulator.VltdPacketBuilder
import com.vltd.automation.simulator.VltdPacketConfig
import com.vltd.automation.simulator.VltdPacketType
import com.vltd.automation.simulator.VltdSimulatorService
import com.vltd.automation.simulator.VltdSimulatorState
import com.vltd.automation.simulator.VltdTcpClient
import com.vltd.automation.simulator.VltdTcpEndpoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Calendar
import java.util.Collections
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VltdSimulatorTest {

    private fun fixedUtcDate(): java.util.Date = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        set(2026, Calendar.OCTOBER, 23, 14, 30, 45)
        set(Calendar.MILLISECOND, 0)
    }.time

    @Test
    fun buildsExactVltdLoginAndHealthPackets() {
        val cfg = VltdPacketConfig(
            imei = "869833088601301",
            vehicleReg = "GJ-16-AB-1234",
            latitude = 21.705100,
            longitude = 72.995900,
            firmware = "4.1.01",
            vendor = "TRAXINA"
        )

        val lgn = VltdPacketBuilder.buildLoginPacket(cfg)
        assertEquals("\$LGN,GJ16AB1234,869833088601301,4.1.01,AIS140,21.705100,72.995900,*", lgn)

        val zeroLgn = VltdPacketBuilder.buildLoginPacket(cfg.copy(latitude = 0.0, longitude = 0.0))
        assertEquals("\$LGN,GJ16AB1234,869833088601301,4.1.01,AIS140,00.000000,00.000000,*", zeroLgn)

        val hel = VltdPacketBuilder.buildHealthPacket(cfg)
        assertEquals("\$HEL,TRAXINA,4.1.01,869833088601301,100,20,8,10,180,0000,00*", hel)
    }

    @Test
    fun buildsExactVltdPositionAndEmergencyPackets() {
        val fixed = fixedUtcDate()
        val cfg = VltdPacketConfig(
            imei = "869833088601301",
            vehicleReg = "GJ01AC0000",
            latitude = 22.3004010,
            longitude = 70.8046280,
            mobile = "9876543210",
            seqNum = 7
        )

        val pvt = VltdPacketBuilder.buildPositionPacket(cfg, fixed)
        assertTrue(pvt.startsWith("\$PVT,TRAXINA,4.1.01,NR,1,L,869833088601301,GJ01AC0000,1,23102026,143045,"))
        assertTrue(pvt.contains(",22.3004010,N,70.8046280,E,000.0,247.54,37,"))
        assertTrue(pvt.endsWith(",0001,00,000007,D3*"))

        val emr = VltdPacketBuilder.buildEmergencyPacket(cfg, mode = "EMR", nowUtc = fixed)
        assertEquals(
            "\$EPB,EMR,869833088601301,NM,23102026143045,A,22.3004010,N,70.8046280,E,000.0,0.0,000.0,G,GJ01AC0000,+919876543210,*,00000007",
            emr
        )

        val sem = VltdPacketBuilder.buildEmergencyPacket(cfg.copy(mobile = ""), mode = "SEM", nowUtc = fixed)
        assertEquals(
            "\$EPB,SEM,869833088601301,NM,23102026143045,A,22.3004010,N,70.8046280,E,000.0,0.0,000.0,G,GJ01AC0000,+910000000000,*,00000007",
            sem
        )
    }

    @Test
    fun missingPacketTypesDetectsOnlyUnpassedDeviceChecksInOrder() {
        fun item(name: String, passed: Boolean) = ActivationCheckItem(name, passed, "", "", "")

        val partial = ActivationStatusResult(
            checks = listOf(
                item("Login Packet", true),
                item("PVT Packet", false),
                item("Health Packet", false),
                item("Emergency ON", true),
                item("Emergency OFF", false),
                item("E-SIM Details", true),
                item("Activation SMS", false)
            )
        )
        assertEquals(
            listOf(VltdPacketType.HEL, VltdPacketType.PVT, VltdPacketType.SEM),
            VltdPacketBuilder.missingPacketTypes(partial)
        )
        assertFalse(VltdPacketBuilder.allFiveDevicePacketsPassed(partial))

        val fivePassed = ActivationStatusResult(
            checks = listOf(
                item("Login Packet", true),
                item("PVT Packet", true),
                item("Health Packet", true),
                item("Emergency ON", true),
                item("Emergency OFF", true),
                item("E-SIM Details", false),
                item("Activation SMS", false)
            )
        )
        assertTrue(VltdPacketBuilder.missingPacketTypes(fivePassed).isEmpty())
        assertTrue(VltdPacketBuilder.allFiveDevicePacketsPassed(fivePassed))
    }

    @Test
    fun rtoCoordinatesResolvesCodesVehicleRegsAndNearestLocation() {
        assertEquals("GJ-16", RtoCoordinates.getByCode("GJ-16")?.code)
        assertEquals("GJ-16", RtoCoordinates.getByCode("GJ16")?.code)
        assertEquals("GJ-16", RtoCoordinates.getByCode("16")?.code)
        assertEquals("GJ-01", RtoCoordinates.getByCode("1")?.code)

        assertEquals("GJ-05", RtoCoordinates.findByVehicleReg("GJ05AB1234")?.code)
        assertEquals("DD-01", RtoCoordinates.findByVehicleReg("DD-01-A-9999")?.code)
        assertEquals("DN-09", RtoCoordinates.findByVehicleReg("DN09C1234")?.code)
        assertNull(RtoCoordinates.findByVehicleReg("MH12AB1234"))

        // Coordinates near Bharuch / Vadodara
        val nearest = RtoCoordinates.findNearestRto(21.7055, 72.9960)
        assertEquals("GJ-16", nearest.code)

        val search = RtoCoordinates.searchRto("bh")
        assertTrue(search.isNotEmpty())
        assertTrue(search.first().name.startsWith("Bh", ignoreCase = true))
    }

    @Test
    fun geoLinkParserExtractsGoogleMapsWhatsAppAndRawCoordinates() {
        val mapsQuery = GeoLinkParser.extractCoordinates(
            "https://maps.google.com/maps?q=21.86664%2C73.1830466&z=17&hl=en"
        )
        assertNotNull(mapsQuery)
        assertEquals(21.86664, mapsQuery!!.first, 1e-5)
        assertEquals(73.1830466, mapsQuery.second, 1e-5)

        val mapsAt = GeoLinkParser.extractCoordinates(
            "https://www.google.com/maps/@23.061700,72.580200,15z"
        )
        assertNotNull(mapsAt)
        assertEquals(23.0617, mapsAt!!.first, 1e-5)
        assertEquals(72.5802, mapsAt.second, 1e-5)

        val geoUri = GeoLinkParser.extractCoordinates("geo:21.1702,72.8311?q=Surat")
        assertNotNull(geoUri)
        assertEquals(21.1702, geoUri!!.first, 1e-5)
        assertEquals(72.8311, geoUri.second, 1e-5)

        val whatsappText = GeoLinkParser.extractCoordinates(
            "Vehicle location: https://maps.google.com/?q=22.3072,73.1812"
        )
        assertNotNull(whatsappText)
        assertEquals(22.3072, whatsappText!!.first, 1e-5)

        val rawPair = GeoLinkParser.extractCoordinates("21.7051, 72.9959")
        assertNotNull(rawPair)
        assertEquals(21.7051, rawPair!!.first, 1e-5)

        assertNull(GeoLinkParser.extractCoordinates("95.1234, 200.5678"))
        assertNull(GeoLinkParser.extractCoordinates("no coordinates here"))
    }

    @Test
    fun tcpEndpointSanitizesAndRoutesPrimaryVsEmergencyPorts() {
        val ep = VltdTcpEndpoint(
            host = "http://localhost:4000/vltdmaker",
            primaryPort = 9031,
            emergencyPort = 9032
        ).normalized()

        assertEquals("localhost", ep.host)
        assertEquals(9031, ep.portFor(VltdPacketType.LGN))
        assertEquals(9031, ep.portFor(VltdPacketType.HEL))
        assertEquals(9031, ep.portFor(VltdPacketType.PVT))
        assertEquals(9032, ep.portFor(VltdPacketType.EMR))
        assertEquals(9032, ep.portFor(VltdPacketType.SEM))
    }

    @Test
    fun tcpClientRoutesAllFivePacketsAcrossPrimaryAndEmergencyPorts() = runBlocking {
        val primaryServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val emergencyServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val primaryReceived = Collections.synchronizedList(mutableListOf<String>())
        val emergencyReceived = Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(5)

        fun startReceiver(server: ServerSocket, expected: Int, sink: MutableList<String>): Thread =
            Thread {
                repeat(expected) {
                    runCatching {
                        server.accept().use { sock ->
                            val text = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
                            sink.add(text)
                            latch.countDown()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        val t1 = startReceiver(primaryServer, 3, primaryReceived)
        val t2 = startReceiver(emergencyServer, 2, emergencyReceived)

        try {
            val endpoint = VltdTcpEndpoint(
                host = "127.0.0.1",
                primaryPort = primaryServer.localPort,
                emergencyPort = emergencyServer.localPort,
                connectTimeoutMs = 3_000,
                soTimeoutMs = 3_000
            )
            val cfg = VltdPacketConfig(
                imei = "869833088601301",
                vehicleReg = "GJ16AB1234",
                latitude = 21.7051,
                longitude = 72.9959
            )

            val results = VltdTcpClient.sendSequence(
                endpoint = endpoint,
                baseConfig = cfg,
                types = VltdPacketType.FULL_SEQUENCE,
                startingSeqNum = 1,
                stepDelayMs = 0L
            )

            assertEquals(5, results.size)
            assertTrue(results.all { it.success })
            assertTrue("Expected all 5 TCP packets received", latch.await(5, TimeUnit.SECONDS))

            assertEquals(3, primaryReceived.size)
            assertTrue(primaryReceived[0].startsWith("\$LGN,GJ16AB1234,869833088601301,"))
            assertTrue(primaryReceived[1].startsWith("\$HEL,TRAXINA,4.1.01,869833088601301,"))
            assertTrue(primaryReceived[2].startsWith("\$PVT,TRAXINA,4.1.01,NR,1,L,869833088601301,GJ16AB1234,"))

            assertEquals(2, emergencyReceived.size)
            assertTrue(emergencyReceived[0].startsWith("\$EPB,EMR,869833088601301,"))
            assertTrue(emergencyReceived[1].startsWith("\$EPB,SEM,869833088601301,"))
        } finally {
            runCatching { primaryServer.close() }
            runCatching { emergencyServer.close() }
            t1.join(1000)
            t2.join(1000)
        }
    }

    @Test
    fun greenCheckSnapshotSkipsPassedChecksAndIsolatesDifferentVehicles() {
        fun item(name: String, passed: Boolean) = ActivationCheckItem(name, passed, "", "", "")

        try {
            val statusRound1 = ActivationStatusResult(
                vehicleKey = "GJ16AB1234",
                vehicleLabel = "GJ-16-AB-1234",
                imei = "869833088601301",
                checks = listOf(
                    item("Login Packet", true),
                    item("PVT Packet", true),
                    item("Health Packet", false),
                    item("Emergency ON", false),
                    item("Emergency OFF", false),
                    item("E-SIM Details", true),
                    item("Activation SMS", false)
                )
            )
            VltdSimulatorState.updateFromActivationStatus(statusRound1)

            // Same vehicle (even formatted with hyphens/spaces) skips GREEN [LGN, PVT] and pushes ONLY RED [HEL, EMR, SEM]
            val (pending1, skipped1) = VltdSimulatorState.pendingAndSkippedFor("GJ-16 AB 1234", "869833088601301")
            assertEquals(listOf(VltdPacketType.HEL, VltdPacketType.EMR, VltdPacketType.SEM), pending1)
            assertEquals(listOf(VltdPacketType.LGN, VltdPacketType.PVT), skipped1)

            // Different vehicle or different IMEI must NEVER inherit stale green checks
            val (otherVehPending, otherVehSkipped) = VltdSimulatorState.pendingAndSkippedFor("GJ05ZZ9999", "869833088601301")
            assertEquals(VltdPacketType.FULL_SEQUENCE, otherVehPending)
            assertTrue(otherVehSkipped.isEmpty())

            val (otherImeiPending, otherImeiSkipped) = VltdSimulatorState.pendingAndSkippedFor("GJ16AB1234", "860000000000999")
            assertEquals(VltdPacketType.FULL_SEQUENCE, otherImeiPending)
            assertTrue(otherImeiSkipped.isEmpty())

            // Round 2: HEL and EMR turn GREEN -> ONLY SEM remains RED
            val statusRound2 = statusRound1.copy(
                checks = listOf(
                    item("Login Packet", true),
                    item("PVT Packet", true),
                    item("Health Packet", true),
                    item("Emergency ON", true),
                    item("Emergency OFF", false),
                    item("E-SIM Details", true),
                    item("Activation SMS", false)
                )
            )
            VltdSimulatorState.updateFromActivationStatus(statusRound2)
            val (pending2, skipped2) = VltdSimulatorState.pendingAndSkippedFor("GJ16AB1234", "869833088601301")
            assertEquals(listOf(VltdPacketType.SEM), pending2)
            assertEquals(listOf(VltdPacketType.LGN, VltdPacketType.HEL, VltdPacketType.PVT, VltdPacketType.EMR), skipped2)

            // Round 3: All 5 device checks GREEN -> zero packets left to push
            val statusRound3 = statusRound2.copy(
                checks = statusRound2.checks.map { if (it.name == "Emergency OFF") it.copy(passed = true) else it }
            )
            VltdSimulatorState.updateFromActivationStatus(statusRound3)
            val (pending3, skipped3) = VltdSimulatorState.pendingAndSkippedFor("GJ16AB1234", "869833088601301")
            assertTrue(pending3.isEmpty())
            assertEquals(VltdPacketType.FULL_SEQUENCE, skipped3)
        } finally {
            VltdSimulatorState.clearActivationChecks()
        }
    }

    @Test
    fun emergencyOnCheckNeverFalseMatchesEmergencyOff() {
        val snap = ActivationStatusResult(
            checks = listOf(
                ActivationCheckItem("Emergency OFF", true, "", "", ""),
                ActivationCheckItem("Emergency ON", false, "", "", "")
            )
        )
        assertFalse(snap.emrOnPassed)
        assertTrue(snap.emrOffPassed)
        assertTrue(VltdPacketType.EMR in VltdPacketBuilder.missingPacketTypes(snap))
        assertFalse(VltdPacketType.SEM in VltdPacketBuilder.missingPacketTypes(snap))

        val stopEmgVariant = ActivationStatusResult(
            checks = listOf(
                ActivationCheckItem("Stop Emergency", true, "", "", ""),
                ActivationCheckItem("Emergency Alert", false, "", "", "")
            )
        )
        assertFalse(stopEmgVariant.emrOnPassed)
        assertTrue(stopEmgVariant.emrOffPassed)

        val emptySnap = ActivationCheckSnapshot()
        assertFalse(emptySnap.matchesDevice("GJ16AB1234", "869833088601301"))
    }

    @Test
    fun tcpClientSendsOnlyRemainingRedPacketsAcrossMultiRoundProgression() = runBlocking {
        val primaryServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val emergencyServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val primaryReceived = Collections.synchronizedList(mutableListOf<String>())
        val emergencyReceived = Collections.synchronizedList(mutableListOf<String>())
        // Expect ONLY 1 primary packet (HEL) + 2 emergency packets (EMR, SEM) in round 1,
        // and ONLY 1 emergency packet (SEM) in round 2 -> total 1 primary + 3 emergency!
        val latch = CountDownLatch(4)

        fun startReceiver(server: ServerSocket, expected: Int, sink: MutableList<String>): Thread =
            Thread {
                repeat(expected) {
                    runCatching {
                        server.accept().use { sock ->
                            sink.add(sock.getInputStream().readBytes().toString(Charsets.UTF_8))
                            latch.countDown()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        val t1 = startReceiver(primaryServer, 1, primaryReceived)
        val t2 = startReceiver(emergencyServer, 3, emergencyReceived)

        try {
            val endpoint = VltdTcpEndpoint(
                host = "127.0.0.1",
                primaryPort = primaryServer.localPort,
                emergencyPort = emergencyServer.localPort,
                connectTimeoutMs = 3_000,
                soTimeoutMs = 3_000
            )
            val cfg = VltdPacketConfig(imei = "869833088601301", vehicleReg = "GJ16AB1234")

            // Round 1: Login & PVT already GREEN -> send only missing [HEL, EMR, SEM]
            val r1Status = ActivationStatusResult(
                checks = listOf(
                    ActivationCheckItem("Login", true, "", "", ""),
                    ActivationCheckItem("PVT", true, "", "", ""),
                    ActivationCheckItem("Health", false, "", "", ""),
                    ActivationCheckItem("Emergency ON", false, "", "", ""),
                    ActivationCheckItem("Emergency OFF", false, "", "", "")
                )
            )
            val r1Missing = VltdPacketBuilder.missingPacketTypes(r1Status)
            assertEquals(listOf(VltdPacketType.HEL, VltdPacketType.EMR, VltdPacketType.SEM), r1Missing)
            val r1Res = VltdTcpClient.sendSequence(endpoint, cfg, r1Missing, startingSeqNum = 1, stepDelayMs = 0L)
            assertTrue(r1Res.all { it.success })

            // Round 2: Health & Emergency ON now GREEN -> send only [SEM]
            val r2Status = r1Status.copy(
                checks = listOf(
                    ActivationCheckItem("Login", true, "", "", ""),
                    ActivationCheckItem("PVT", true, "", "", ""),
                    ActivationCheckItem("Health", true, "", "", ""),
                    ActivationCheckItem("Emergency ON", true, "", "", ""),
                    ActivationCheckItem("Emergency OFF", false, "", "", "")
                )
            )
            val r2Missing = VltdPacketBuilder.missingPacketTypes(r2Status)
            assertEquals(listOf(VltdPacketType.SEM), r2Missing)
            val r2Res = VltdTcpClient.sendSequence(endpoint, cfg, r2Missing, startingSeqNum = 4, stepDelayMs = 0L)
            assertTrue(r2Res.all { it.success })

            assertTrue("Expected exactly 4 filtered packets received", latch.await(5, TimeUnit.SECONDS))
            assertEquals(1, primaryReceived.size)
            assertTrue(primaryReceived[0].startsWith("\$HEL,"))
            assertEquals(3, emergencyReceived.size)
            assertTrue(emergencyReceived[0].startsWith("\$EPB,EMR,"))
            assertTrue(emergencyReceived[1].startsWith("\$EPB,SEM,"))
            assertTrue(emergencyReceived[2].startsWith("\$EPB,SEM,"))
        } finally {
            runCatching { primaryServer.close() }
            runCatching { emergencyServer.close() }
            t1.join(1000)
            t2.join(1000)
        }
    }

    @Test
    fun packetBuilderSanitizesProtocolInjectionNonFiniteNumbersAndSequenceOverflow() {
        val maliciousCfg = VltdPacketConfig(
            imei = "8698-3308,8601*301\r\n\$EPB",
            vehicleReg = "GJ-16,AB*1234\n",
            latitude = Double.NaN,
            longitude = Double.POSITIVE_INFINITY,
            firmware = "4.1,01*\$INJECT",
            vendor = "TRAX,INA*\r\n",
            speed = Double.NaN,
            heading = -90.0,
            altitude = Double.NEGATIVE_INFINITY,
            satellites = 999,
            seqNum = 1_000_000
        )

        val lgn = VltdPacketBuilder.buildLoginPacket(maliciousCfg)
        assertFalse(lgn.contains("\r") || lgn.contains("\n"))
        assertFalse(lgn.contains("NaN") || lgn.contains("Infinity"))
        assertEquals(1, lgn.count { it == '$' })
        assertEquals(1, lgn.count { it == '*' })
        assertTrue(lgn.startsWith("\$LGN,GJ16AB1234,869833088601301,4.101INJECT,AIS140,21.705100,72.995900,*"))

        val pvt = VltdPacketBuilder.buildPositionPacket(maliciousCfg, fixedUtcDate())
        assertFalse(pvt.contains("NaN") || pvt.contains("Infinity"))
        assertTrue("PVT sequence must wrap into 6 digits", pvt.endsWith(",0001,00,000001,D3*"))
        assertTrue("Negative heading should normalize to 270.00", pvt.contains(",000.0,270.00,37,"))

        val emr = VltdPacketBuilder.buildEmergencyPacket(maliciousCfg.copy(seqNum = 100_000_000), "EMR", fixedUtcDate())
        assertTrue("EPB sequence must wrap into 8 digits", emr.endsWith(",*,00000001"))
        assertTrue(VltdPacketBuilder.isValidImei("869833088601301"))
        assertFalse(VltdPacketBuilder.isValidImei("123"))
        assertFalse(VltdPacketBuilder.isValidImei("abc"))
    }

    @Test
    fun tcpEndpointSanitizesSchemesCaseInsensitivelyAndRejectsMalformedHosts() {
        assertEquals("localhost", VltdTcpEndpoint.sanitizeHost("HTTP://LOCALHOST:9031/path"))
        assertEquals("192.168.1.50", VltdTcpEndpoint.sanitizeHost("tcp://192.168.1.50:9031"))
        assertEquals("localhost", VltdTcpEndpoint.sanitizeHost("user:pass@localhost:9031"))
        assertEquals("commonlayer.parivahan.gov.in", VltdTcpEndpoint.sanitizeHost("https://commonlayer.parivahan.gov.in:9031/test"))
        assertEquals("localhost", VltdTcpEndpoint.sanitizeHost("...---..."))
        assertEquals("localhost", VltdTcpEndpoint.sanitizeHost("-bad-host-"))
        assertEquals("localhost", VltdTcpEndpoint.sanitizeHost("foo..bar"))
    }

    @Test
    fun wordBoundaryCheckMatchingPreventsSubstringFalsePositivesAndMatchesAliases() {
        // "Assembly" contains "sem" and "Helpline" contains "hel" — must NEVER false-match!
        val tricky = ActivationStatusResult(
            checks = listOf(
                ActivationCheckItem("Assembly Status", true, "", "", ""),
                ActivationCheckItem("Helpline Contact", true, "", "", ""),
                ActivationCheckItem("LGN", true, "", "", ""),
                ActivationCheckItem("PVT", true, "", "", ""),
                ActivationCheckItem("HEL", false, "", "", ""),
                ActivationCheckItem("SEM", false, "", "", "")
            )
        )
        assertTrue(tricky.loginPassed)
        assertTrue(tricky.pvtPassed)
        assertFalse("Helpline must not false-match HEL", tricky.healthPassed)
        assertFalse("Assembly must not false-match SEM", tricky.emrOffPassed)

        // Multi-alias vehicle snapshot (chassis key + reg label with trailing text)
        val snap = ActivationCheckSnapshot.fromActivationStatus(
            status = ActivationStatusResult(
                vehicleKey = "MA3CHASSIS12345",
                vehicleLabel = "GJ16AB1234 (Pending)",
                imei = "869833088601301",
                checks = listOf(ActivationCheckItem("Login", true, "", "", ""))
            ),
            fallbackVehicle = "GJ16AB1234"
        )
        assertTrue(snap.matchesDevice("GJ16AB1234", "869833088601301"))
        assertTrue(snap.matchesDevice("MA3CHASSIS12345", "869833088601301"))
        assertFalse(snap.matchesDevice("GJ05XX9999", "869833088601301"))

        // Oversized input to GeoLinkParser must complete cleanly without DoS
        val hugeInput = "x".repeat(100_000)
        assertNull(GeoLinkParser.extractCoordinates(hugeInput))
    }

    @Test
    fun tcpSequenceProviderGeneratesStrictlyMonotonicNonOverlappingSequences() = runBlocking {
        val primaryServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val received = Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(2)
        val t = Thread {
            repeat(2) {
                runCatching {
                    primaryServer.accept().use { sock ->
                        received.add(sock.getInputStream().readBytes().toString(Charsets.UTF_8))
                        latch.countDown()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val counter = java.util.concurrent.atomic.AtomicInteger(10)
            val endpoint = VltdTcpEndpoint(host = "127.0.0.1", primaryPort = primaryServer.localPort, emergencyPort = primaryServer.localPort)
            val cfg = VltdPacketConfig(imei = "869833088601301", vehicleReg = "GJ16AB1234")

            val res1 = VltdTcpClient.sendSequence(
                endpoint = endpoint,
                baseConfig = cfg,
                types = listOf(VltdPacketType.PVT),
                stepDelayMs = 0L,
                seqNumProvider = counter::incrementAndGet
            )
            val res2 = VltdTcpClient.sendSequence(
                endpoint = endpoint,
                baseConfig = cfg,
                types = listOf(VltdPacketType.PVT),
                stepDelayMs = 0L,
                seqNumProvider = counter::incrementAndGet
            )

            assertTrue(res1.all { it.success } && res2.all { it.success })
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertTrue(received[0].endsWith(",000011,D3*"))
            assertTrue(received[1].endsWith(",000012,D3*"))
        } finally {
            runCatching { primaryServer.close() }
            t.join(1000)
        }
    }

    @Test
    fun endpointPortMismatchWarningFlagsParivahanWrongPortsAndDuplicateRemotePorts() {
        val okParivahan = VltdTcpEndpoint("commonlayer.parivahan.gov.in", 9031, 9032)
        assertNull(okParivahan.portMismatchWarning())

        val wrongPrimary = VltdTcpEndpoint("commonlayer.parivahan.gov.in", 9032, 9032)
        assertTrue(wrongPrimary.portMismatchWarning().orEmpty().contains("9031"))

        val swappedPorts = VltdTcpEndpoint("commonlayer.parivahan.gov.in", 9032, 9031)
        assertTrue(swappedPorts.portMismatchWarning().orEmpty().contains("9031"))

        val localSamePort = VltdTcpEndpoint("127.0.0.1", 5555, 5555)
        assertNull(localSamePort.portMismatchWarning())

        val remoteSamePort = VltdTcpEndpoint("example.org", 9031, 9031)
        assertTrue(remoteSamePort.portMismatchWarning().orEmpty().contains("identical"))
    }

    @Test
    fun tcpClientPrefersIpv4FormatsRefusedErrorAndRetriesTransientFailure() = runBlocking {
        val v6 = InetAddress.getByName("64:ff9b::a464:40f5")
        val v4 = InetAddress.getByName("164.100.64.245")
        val sorted = VltdTcpClient.sortAddressesPreferIpv4(arrayOf(v6, v4))
        assertEquals(v4, sorted.first())
        assertEquals(v6, sorted.last())

        val msg = VltdTcpClient.formatConnectError(
            java.net.ConnectException("isConnected failed: ECONNREFUSED (Connection refused)"),
            "commonlayer.parivahan.gov.in",
            9031,
            3
        )
        assertTrue(msg.contains("Connection refused"))
        assertTrue(msg.contains("9031"))
        assertTrue(msg.contains("3 attempts"))

        // Allocate an ephemeral port, close it, verify sendPacket fails cleanly with readable ECONNREFUSED message
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val res = VltdTcpClient.sendPacket(
            endpoint = VltdTcpEndpoint(host = "127.0.0.1", primaryPort = closedPort, emergencyPort = closedPort, connectTimeoutMs = 1500),
            config = VltdPacketConfig(imei = "869833088601301", vehicleReg = "GJ16AB1234"),
            type = VltdPacketType.PVT,
            maxRetries = 1,
            retryBaseDelayMs = 100L
        )
        assertFalse(res.success)
        assertTrue("Expected formatted error message: ${res.errorMessage}", res.errorMessage.contains("2 attempts"))
    }

    @Test
    fun simulatorNotificationIdDoesNotCollideWithKeepAliveIds() {
        assertTrue(
            "VltdSimulatorService.NOTIFICATION_ID must not collide with VahanSessionKeepAliveService (4101/4102)",
            VltdSimulatorService.NOTIFICATION_ID != 4101 && VltdSimulatorService.NOTIFICATION_ID != 4102
        )
    }

    @Test
    fun dualPortParallelBatchPreservesIntraPortOrderRespectsShouldSendAndCachesDns() = runBlocking {
        VltdTcpClient.clearDnsCache()
        val cached1 = VltdTcpClient.resolveAddressesCached("127.0.0.1")
        val cached2 = VltdTcpClient.resolveAddressesCached("127.0.0.1")
        assertTrue(cached1.isNotEmpty())
        assertEquals(cached1, cached2)

        val primaryServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val emergencyServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val primaryReceived = Collections.synchronizedList(mutableListOf<String>())
        val emergencyReceived = Collections.synchronizedList(mutableListOf<String>())
        // Skip HEL via shouldSend -> expect 2 primary (LGN, PVT) + 2 emergency (EMR, SEM) = 4 packets
        val latch = CountDownLatch(4)

        fun startReceiver(server: ServerSocket, expected: Int, sink: MutableList<String>): Thread =
            Thread {
                repeat(expected) {
                    runCatching {
                        server.accept().use { sock ->
                            sink.add(sock.getInputStream().readBytes().toString(Charsets.UTF_8))
                            latch.countDown()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        val t1 = startReceiver(primaryServer, 2, primaryReceived)
        val t2 = startReceiver(emergencyServer, 2, emergencyReceived)

        try {
            val endpoint = VltdTcpEndpoint(
                host = "127.0.0.1",
                primaryPort = primaryServer.localPort,
                emergencyPort = emergencyServer.localPort,
                connectTimeoutMs = 3_000,
                soTimeoutMs = 3_000
            )
            val cfg = VltdPacketConfig(imei = "869833088601301", vehicleReg = "GJ16AB1234")
            val stepCount = java.util.concurrent.atomic.AtomicInteger(0)

            val results = VltdTcpClient.sendSequence(
                endpoint = endpoint,
                baseConfig = cfg,
                types = VltdPacketType.FULL_SEQUENCE,
                stepDelayMs = 50L,
                shouldSend = { it != VltdPacketType.HEL },
                onStep = { _, _, _ -> stepCount.incrementAndGet() }
            )

            assertEquals(4, results.size)
            assertEquals(4, stepCount.get())
            assertTrue(results.all { it.success })
            assertTrue("Expected all 4 non-skipped packets received", latch.await(5, TimeUnit.SECONDS))

            assertEquals(2, primaryReceived.size)
            assertTrue(primaryReceived[0].startsWith("\$LGN,"))
            assertTrue(primaryReceived[1].startsWith("\$PVT,"))

            assertEquals(2, emergencyReceived.size)
            assertTrue(emergencyReceived[0].startsWith("\$EPB,EMR,"))
            assertTrue(emergencyReceived[1].startsWith("\$EPB,SEM,"))
        } finally {
            runCatching { primaryServer.close() }
            runCatching { emergencyServer.close() }
            t1.join(1000)
            t2.join(1000)
        }
    }
}
