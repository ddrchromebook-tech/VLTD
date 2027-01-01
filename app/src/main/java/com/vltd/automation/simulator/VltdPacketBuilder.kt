package com.vltd.automation.simulator

import com.vltd.automation.model.ActivationStatusResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The 5 AIS-140 VLTD packets required by the VLTD Activation check matrix:
 *  - Primary port (default 9031): LGN, HEL, PVT
 *  - Emergency port (default 9032): EMR, SEM
 */
enum class VltdPacketType(
    val code: String,
    val label: String,
    val sequenceLabel: String,
    val isEmergency: Boolean
) {
    LGN("LGN", "Login", "1/5 LGN (Login)", false),
    HEL("HEL", "Health", "2/5 HEL (Health)", false),
    PVT("PVT", "PVT", "3/5 PVT (Position)", false),
    EMR("EMR", "EMR ON", "4/5 SOS ON (EMR)", true),
    SEM("SEM", "EMR OFF", "5/5 SOS OFF (SEM)", true);

    companion object {
        val FULL_SEQUENCE: List<VltdPacketType> = listOf(LGN, HEL, PVT, EMR, SEM)

        fun fromCode(raw: String?): VltdPacketType? =
            entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Parameters for building AIS-140 VLTD telematics packets (matching ais140-simulator).
 */
data class VltdPacketConfig(
    val imei: String = DEFAULT_IMEI,
    val vehicleReg: String = DEFAULT_VEHICLE_REG,
    val latitude: Double = DEFAULT_LATITUDE,
    val longitude: Double = DEFAULT_LONGITUDE,
    val firmware: String = DEFAULT_FIRMWARE,
    val vendor: String = DEFAULT_VENDOR,
    val altitude: Double = 37.0,
    val speed: Double = 0.0,
    val heading: Double = 247.54,
    val satellites: Int = 27,
    val operator: String = "AIRTEL",
    val mcc: String = "404",
    val mnc: String = "51",
    val mobile: String = DEFAULT_MOBILE,
    val seqNum: Int = 1
) {
    companion object {
        const val DEFAULT_IMEI = "869833088601301"
        const val DEFAULT_VEHICLE_REG = "GJ01AC0000"
        const val DEFAULT_LATITUDE = 21.705100
        const val DEFAULT_LONGITUDE = 72.995900
        const val DEFAULT_FIRMWARE = "4.1.01"
        const val DEFAULT_VENDOR = "TRAXINA"
        const val DEFAULT_MOBILE = "+910000000000"
    }
}

/**
 * Builds official AIS-140 MoRTH / Parivahan Common Layer VLTD packets:
 *  1. $LGN     - Login packet (Primary port)
 *  2. $HEL     - Health / Diagnostic packet (Primary port)
 *  3. $PVT     - Position / Velocity / Time packet (Primary port)
 *  4. $EPB,EMR - Emergency ON / SOS Trigger (Emergency port)
 *  5. $EPB,SEM - Emergency OFF / SOS Clear (Emergency port)
 */
object VltdPacketBuilder {

    const val DEFAULT_CELL_DATA =
        "20a8,6359,62b9,20a8,17,635a,20a8,15,6357,20a8,12,621a,20a8,11"

    private fun formatUtcDateAndTime(nowUtc: Date): Pair<String, String> {
        val utc = TimeZone.getTimeZone("UTC")
        val dateFmt = SimpleDateFormat("ddMMyyyy", Locale.US).apply { timeZone = utc }
        val timeFmt = SimpleDateFormat("HHmmss", Locale.US).apply { timeZone = utc }
        return dateFmt.format(nowUtc) to timeFmt.format(nowUtc)
    }

    private fun formatUtcDateTimeCompact(nowUtc: Date): String {
        val fmt = SimpleDateFormat("ddMMyyyyHHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(nowUtc)
    }

    private val NON_ALNUM_REGEX = Regex("[^A-Z0-9]")
    private val NON_DIGIT_REGEX = Regex("[^0-9]")
    private val TOKEN_STRIP_REGEX = Regex("[^A-Za-z0-9._-]")

    fun normalizeVehicleReg(raw: String): String {
        val cleaned = raw.trim().uppercase(Locale.US).replace(NON_ALNUM_REGEX, "").take(30)
        return cleaned.ifBlank { VltdPacketConfig.DEFAULT_VEHICLE_REG }
    }

    fun normalizeImei(raw: String): String =
        raw.trim().replace(NON_DIGIT_REGEX, "").take(17)

    fun isValidImei(raw: String): Boolean {
        val digits = normalizeImei(raw)
        return digits.length in 10..17
    }

    /**
     * Strips AIS-140 protocol delimiters (`,`, `*`, `$`, CR/LF, whitespace) to prevent
     * packet field/frame injection from untrusted user or portal inputs.
     */
    fun sanitizeProtocolToken(raw: String, fallback: String, maxLen: Int = 24): String {
        val cleaned = raw.trim().replace(TOKEN_STRIP_REGEX, "").take(maxLen)
        return cleaned.ifBlank { fallback }
    }

    private fun safeLat(lat: Double): Double =
        if (lat.isFinite() && lat in -90.0..90.0) lat else VltdPacketConfig.DEFAULT_LATITUDE

    private fun safeLon(lon: Double): Double =
        if (lon.isFinite() && lon in -180.0..180.0) lon else VltdPacketConfig.DEFAULT_LONGITUDE

    private fun safeSpeed(speed: Double): Double =
        if (speed.isFinite()) speed.coerceIn(0.0, 999.9) else 0.0

    private fun safeHeading(heading: Double): Double =
        if (heading.isFinite()) ((heading % 360.0) + 360.0) % 360.0 else 247.54

    private fun safeAltitude(alt: Double): Double =
        if (alt.isFinite()) alt.coerceIn(-500.0, 20_000.0) else 37.0

    private fun wrappedPvtSeq(seqNum: Int): Int =
        ((seqNum.coerceAtLeast(1) - 1) % 999_999) + 1

    private fun wrappedEmergencySeq(seqNum: Int): Int =
        ((seqNum.coerceAtLeast(1) - 1) % 99_999_999) + 1

    fun normalizeMobile(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return VltdPacketConfig.DEFAULT_MOBILE
        val digits = trimmed.replace(NON_DIGIT_REGEX, "")
        return when {
            digits.length == 10 -> "+91$digits"
            digits.length == 12 && digits.startsWith("91") -> "+$digits"
            digits.length == 11 && digits.startsWith("0") -> "+91${digits.substring(1)}"
            trimmed.startsWith("+") && digits.length in 10..15 -> "+$digits"
            else -> VltdPacketConfig.DEFAULT_MOBILE
        }
    }

    /**
     * Builds VLTD $LGN Login packet.
     * Format: $LGN,{VREG},{IMEI},{FW},AIS140,{LAT},{LON},*
     */
    fun buildLoginPacket(config: VltdPacketConfig): String {
        val vreg = normalizeVehicleReg(config.vehicleReg)
        val imei = normalizeImei(config.imei)
        val fw = sanitizeProtocolToken(config.firmware, VltdPacketConfig.DEFAULT_FIRMWARE, maxLen = 20)
        val lat = safeLat(config.latitude)
        val lon = safeLon(config.longitude)
        val (latStr, lonStr) = if (lat == 0.0 && lon == 0.0) {
            "00.000000" to "00.000000"
        } else {
            String.format(Locale.US, "%09.6f", Math.abs(lat)) to
                String.format(Locale.US, "%09.6f", Math.abs(lon))
        }
        return "\$LGN,$vreg,$imei,$fw,AIS140,$latStr,$lonStr,*"
    }

    /**
     * Builds VLTD $HEL Health / Diagnostic packet.
     * Format: $HEL,{VENDOR},{FW},{IMEI},100,20,8,10,180,0000,00*
     */
    fun buildHealthPacket(config: VltdPacketConfig): String {
        val vendor = sanitizeProtocolToken(config.vendor, VltdPacketConfig.DEFAULT_VENDOR, maxLen = 24)
        val fw = sanitizeProtocolToken(config.firmware, VltdPacketConfig.DEFAULT_FIRMWARE, maxLen = 20)
        val imei = normalizeImei(config.imei)
        return "\$HEL,$vendor,$fw,$imei,100,20,8,10,180,0000,00*"
    }

    /**
     * Builds VLTD $PVT Position / Velocity / Time tracking packet.
     */
    fun buildPositionPacket(config: VltdPacketConfig, nowUtc: Date = Date()): String {
        val (dateStr, timeStr) = formatUtcDateAndTime(nowUtc)
        val vreg = normalizeVehicleReg(config.vehicleReg)
        val imei = normalizeImei(config.imei)
        val vendor = sanitizeProtocolToken(config.vendor, VltdPacketConfig.DEFAULT_VENDOR, maxLen = 24)
        val fw = sanitizeProtocolToken(config.firmware, VltdPacketConfig.DEFAULT_FIRMWARE, maxLen = 20)
        val op = sanitizeProtocolToken(config.operator, "AIRTEL", maxLen = 20)
        val mcc = sanitizeProtocolToken(config.mcc, "404", maxLen = 6)
        val mnc = sanitizeProtocolToken(config.mnc, "51", maxLen = 6)
        val lat = safeLat(config.latitude)
        val lon = safeLon(config.longitude)
        val latDir = if (lat < 0.0) "S" else "N"
        val lonDir = if (lon < 0.0) "W" else "E"
        val latStr = String.format(Locale.US, "%.7f", Math.abs(lat))
        val lonStr = String.format(Locale.US, "%.7f", Math.abs(lon))
        val seqStr = String.format(Locale.US, "%06d", wrappedPvtSeq(config.seqNum))
        val sats = config.satellites.coerceIn(0, 99)

        return "\$PVT,$vendor,$fw,NR,1,L,$imei,$vreg,1," +
            "$dateStr,$timeStr," +
            "$latStr,$latDir,$lonStr,$lonDir," +
            String.format(Locale.US, "%05.1f", safeSpeed(config.speed)) + "," +
            String.format(Locale.US, "%.2f", safeHeading(config.heading)) + "," +
            String.format(Locale.US, "%.0f", safeAltitude(config.altitude)) + "," +
            "20.940,0.75,0.46,$op,0,1,12.5,4.2,0,O,$sats," +
            "$mcc,$mnc,$DEFAULT_CELL_DATA,0001,00,$seqStr,D3*"
    }

    /**
     * Builds VLTD $EPB Emergency Alert (mode = "EMR") or Stop Emergency (mode = "SEM") packet.
     */
    fun buildEmergencyPacket(
        config: VltdPacketConfig,
        mode: String = "EMR",
        nowUtc: Date = Date()
    ): String {
        val cleanMode = if (mode.equals("SEM", ignoreCase = true)) "SEM" else "EMR"
        val dtStr = formatUtcDateTimeCompact(nowUtc)
        val vreg = normalizeVehicleReg(config.vehicleReg)
        val imei = normalizeImei(config.imei)
        val mobile = normalizeMobile(config.mobile)
        val lat = safeLat(config.latitude)
        val lon = safeLon(config.longitude)
        val latDir = if (lat < 0.0) "S" else "N"
        val lonDir = if (lon < 0.0) "W" else "E"
        val latStr = String.format(Locale.US, "%.7f", Math.abs(lat))
        val lonStr = String.format(Locale.US, "%.7f", Math.abs(lon))
        val seqStr = String.format(Locale.US, "%08d", wrappedEmergencySeq(config.seqNum))

        return "\$EPB,$cleanMode,$imei,NM,$dtStr,A," +
            "$latStr,$latDir,$lonStr,$lonDir," +
            "000.0,0.0,000.0,G,$vreg,$mobile,*,$seqStr"
    }

    fun buildPacket(
        type: VltdPacketType,
        config: VltdPacketConfig,
        nowUtc: Date = Date()
    ): String = when (type) {
        VltdPacketType.LGN -> buildLoginPacket(config)
        VltdPacketType.HEL -> buildHealthPacket(config)
        VltdPacketType.PVT -> buildPositionPacket(config, nowUtc)
        VltdPacketType.EMR -> buildEmergencyPacket(config, mode = "EMR", nowUtc = nowUtc)
        VltdPacketType.SEM -> buildEmergencyPacket(config, mode = "SEM", nowUtc = nowUtc)
    }

    /**
     * Returns only the VLTD TCP packet types that are still RED / pending in Vahan Activation Status,
     * preserving canonical transmission order: LGN -> HEL -> PVT -> EMR -> SEM.
     */
    fun missingPacketTypes(status: ActivationStatusResult): List<VltdPacketType> = buildList {
        if (!status.loginPassed) add(VltdPacketType.LGN)
        if (!status.healthPassed) add(VltdPacketType.HEL)
        if (!status.pvtPassed) add(VltdPacketType.PVT)
        if (!status.emrOnPassed) add(VltdPacketType.EMR)
        if (!status.emrOffPassed) add(VltdPacketType.SEM)
    }

    /**
     * Returns the VLTD TCP packet types that are ALREADY GREEN / passed in Vahan Activation Status,
     * so callers can skip them cleanly without re-sending duplicate packets.
     */
    fun passedPacketTypes(status: ActivationStatusResult): List<VltdPacketType> = buildList {
        if (status.loginPassed) add(VltdPacketType.LGN)
        if (status.healthPassed) add(VltdPacketType.HEL)
        if (status.pvtPassed) add(VltdPacketType.PVT)
        if (status.emrOnPassed) add(VltdPacketType.EMR)
        if (status.emrOffPassed) add(VltdPacketType.SEM)
    }

    fun allFiveDevicePacketsPassed(status: ActivationStatusResult): Boolean =
        status.loginPassed &&
            status.healthPassed &&
            status.pvtPassed &&
            status.emrOnPassed &&
            status.emrOffPassed

    fun filterPendingPackets(passedTypes: Set<VltdPacketType>): List<VltdPacketType> =
        VltdPacketType.FULL_SEQUENCE.filterNot { it in passedTypes }
}
