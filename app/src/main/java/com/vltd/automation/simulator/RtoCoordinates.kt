package com.vltd.automation.simulator

import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class RtoLocation(
    val code: String,
    val name: String,
    val lat: Double,
    val lon: Double
) {
    override fun toString(): String = "$code – $name"
}

/**
 * Official Gujarat & UT (Daman, Diu, Dadra & Nagar Haveli) RTO GPS coordinate catalog
 * integrated from ais140-simulator, with Haversine nearest-RTO lookup and vehicle-reg auto-matching.
 */
object RtoCoordinates {

    const val DEFAULT_RTO_CODE = "GJ-16"

    val RTO_LIST: List<RtoLocation> = listOf(
        RtoLocation("GJ-01", "Ahmedabad (West - Subhash Bridge)", 23.061700, 72.580200),
        RtoLocation("GJ-02", "Mehsana", 23.588000, 72.369300),
        RtoLocation("GJ-03", "Rajkot", 22.303900, 70.802200),
        RtoLocation("GJ-04", "Bhavnagar", 21.764500, 72.151900),
        RtoLocation("GJ-05", "Surat (City)", 21.170200, 72.831100),
        RtoLocation("GJ-06", "Vadodara (City)", 22.307200, 73.181200),
        RtoLocation("GJ-07", "Nadiad (Kheda)", 22.691600, 72.863400),
        RtoLocation("GJ-08", "Palanpur (Banaskantha)", 24.171800, 72.434600),
        RtoLocation("GJ-09", "Himmatnagar (Sabarkantha)", 23.597900, 72.969800),
        RtoLocation("GJ-10", "Jamnagar", 22.470700, 70.057700),
        RtoLocation("GJ-11", "Junagadh", 21.522200, 70.457900),
        RtoLocation("GJ-12", "Bhuj (Kutch)", 23.242000, 69.666900),
        RtoLocation("GJ-13", "Surendranagar", 22.727200, 71.648700),
        RtoLocation("GJ-14", "Amreli", 21.604000, 71.221800),
        RtoLocation("GJ-15", "Valsad", 20.611600, 72.928900),
        RtoLocation("GJ-16", "Bharuch", 21.705100, 72.995900),
        RtoLocation("GJ-17", "Godhra (Panchmahal)", 22.775800, 73.614900),
        RtoLocation("GJ-18", "Gandhinagar", 23.215600, 72.636900),
        RtoLocation("GJ-19", "Bardoli (Surat East)", 21.121500, 73.111800),
        RtoLocation("GJ-20", "Dahod", 22.834700, 74.254600),
        RtoLocation("GJ-21", "Navsari", 20.946700, 72.952000),
        RtoLocation("GJ-22", "Rajpipla (Narmada)", 21.870300, 73.502700),
        RtoLocation("GJ-23", "Anand", 22.564500, 72.928900),
        RtoLocation("GJ-24", "Patan", 23.849400, 72.126600),
        RtoLocation("GJ-25", "Porbandar", 21.641700, 69.629300),
        RtoLocation("GJ-26", "Vyara (Tapi)", 21.112100, 73.393400),
        RtoLocation("GJ-27", "Ahmedabad (East - Vastral)", 22.998600, 72.646800),
        RtoLocation("GJ-28", "Surat (Rural - Pal)", 21.195900, 72.775300),
        RtoLocation("GJ-29", "Vadodara (Rural)", 22.315000, 73.200000),
        RtoLocation("GJ-30", "Ahwa (Dang)", 20.758400, 73.687400),
        RtoLocation("GJ-31", "Modasa (Aravalli)", 23.461600, 73.300500),
        RtoLocation("GJ-32", "Veraval (Gir Somnath)", 20.907700, 70.367600),
        RtoLocation("GJ-33", "Botad", 22.169800, 71.665900),
        RtoLocation("GJ-34", "Chhota Udepur", 22.304100, 74.014700),
        RtoLocation("GJ-35", "Lunawada (Mahisagar)", 23.132500, 73.618600),
        RtoLocation("GJ-36", "Morbi", 22.817300, 70.837300),
        RtoLocation("GJ-37", "Khambhalia (Devbhumi Dwarka)", 22.205600, 69.658300),
        RtoLocation("GJ-38", "Bavla (Ahmedabad Rural)", 22.834400, 72.361900),
        RtoLocation("GJ-39", "Gandhidham (Kutch East)", 23.075300, 70.133700),
        RtoLocation("GJ-40", "Tharad (Banaskantha)", 24.396100, 71.626700),
        RtoLocation("DD-01", "Daman", 20.397400, 72.832800),
        RtoLocation("DD-02", "Diu", 20.714400, 70.987400),
        RtoLocation("DN-01", "Silvassa (Dadra & Nagar Haveli)", 20.273300, 72.998600),
        RtoLocation("DN-09", "Dadra & Nagar Haveli (Silvassa)", 20.273300, 72.998600)
    )

    private val byCode: Map<String, RtoLocation> = RTO_LIST.associateBy { it.code }
    private val vehiclePrefixRegex = Regex("""^(GJ|DD|DN)(\d{2})""")

    fun defaultRto(): RtoLocation = byCode[DEFAULT_RTO_CODE] ?: RTO_LIST[15]

    /**
     * Resolves an RTO by standard code ("GJ-16"), compact code ("GJ16"),
     * or Vahan numeric Gujarat RTO code ("16" / "1").
     */
    fun getByCode(rawCode: String?): RtoLocation? {
        val cleaned = rawCode?.trim()?.uppercase(Locale.US).orEmpty()
        if (cleaned.isEmpty()) return null
        byCode[cleaned]?.let { return it }

        val compact = cleaned.replace(Regex("[^A-Z0-9]"), "")
        if (compact.length == 4 && compact.substring(0, 2) in listOf("GJ", "DD", "DN")) {
            val formatted = "${compact.substring(0, 2)}-${compact.substring(2, 4)}"
            byCode[formatted]?.let { return it }
        }
        val numOnly = cleaned.toIntOrNull()
        if (numOnly != null && numOnly in 1..40) {
            val formatted = String.format(Locale.US, "GJ-%02d", numOnly)
            byCode[formatted]?.let { return it }
        }
        return null
    }

    /**
     * Auto-matches RTO GPS coordinates from a vehicle registration number (e.g. "GJ05AB1234" -> GJ-05 Surat).
     */
    fun findByVehicleReg(vehicleReg: String?): RtoLocation? {
        val compact = vehicleReg?.trim()?.uppercase(Locale.US)
            ?.replace(Regex("[^A-Z0-9]"), "")
            .orEmpty()
        val match = vehiclePrefixRegex.find(compact) ?: return null
        val code = "${match.groupValues[1]}-${match.groupValues[2]}"
        return byCode[code]
    }

    fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadiusKm = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return earthRadiusKm * c
    }

    fun findNearestRto(lat: Double, lon: Double): RtoLocation =
        RTO_LIST.minByOrNull { haversineKm(lat, lon, it.lat, it.lon) } ?: defaultRto()

    fun searchRto(query: String): List<RtoLocation> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return RTO_LIST

        val cityPrefix = mutableListOf<RtoLocation>()
        val wordPrefix = mutableListOf<RtoLocation>()
        val codeMatch = mutableListOf<RtoLocation>()
        val containsMatch = mutableListOf<RtoLocation>()

        for (item in RTO_LIST) {
            val nl = item.name.lowercase(Locale.US)
            val cl = item.code.lowercase(Locale.US)
            val words = nl.replace('(', ' ').replace(')', ' ').replace('-', ' ')
                .split(Regex("\\s+")).filter { it.isNotEmpty() }

            when {
                words.isNotEmpty() && words[0].startsWith(q) -> cityPrefix.add(item)
                words.drop(1).any { it.startsWith(q) } -> wordPrefix.add(item)
                cl.startsWith(q) ||
                    cl.replace("-", "").startsWith(q) ||
                    cl.substringAfter("-").startsWith(q) -> codeMatch.add(item)
                nl.contains(q) || cl.contains(q) -> containsMatch.add(item)
            }
        }
        return (cityPrefix + wordPrefix + codeMatch + containsMatch).distinctBy { it.code }
    }
}
