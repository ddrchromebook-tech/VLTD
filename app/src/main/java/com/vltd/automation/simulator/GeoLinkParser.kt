package com.vltd.automation.simulator

import java.net.URLDecoder
import java.util.regex.Pattern

/**
 * Universal extractor for Google Maps links, WhatsApp shared locations, geo: URIs,
 * and raw coordinate pairs (integrated from ais140-simulator).
 */
object GeoLinkParser {

    private val QUERY_PATTERN =
        Pattern.compile("""[?&](?:q|query|ll)=(-?\d{1,2}\.\d+)\s*,\s*(-?\d{1,3}\.\d+)""")
    private val AT_PATTERN =
        Pattern.compile("""@(-?\d{1,2}\.\d+)\s*,\s*(-?\d{1,3}\.\d+)""")
    private val BANG_PATTERN =
        Pattern.compile("""!3d(-?\d{1,2}\.\d+)!4d(-?\d{1,3}\.\d+)""")
    private val GEO_PATTERN =
        Pattern.compile("""geo:(-?\d{1,2}\.\d+)\s*,\s*(-?\d{1,3}\.\d+)""", Pattern.CASE_INSENSITIVE)
    private val RAW_PATTERN =
        Pattern.compile("""(?<![0-9A-Za-z.-])(-?\d{1,2}\.\d{3,})\s*,\s*(-?\d{1,3}\.\d{3,})(?![0-9A-Za-z.-])""")

    private const val MAX_INPUT_CHARS = 4_096

    private fun validPair(latStr: String?, lonStr: String?): Pair<Double, Double>? {
        val lat = latStr?.toDoubleOrNull() ?: return null
        val lon = lonStr?.toDoubleOrNull() ?: return null
        if (!lat.isFinite() || !lon.isFinite()) return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }

    fun extractCoordinates(raw: String?): Pair<Double, Double>? {
        if (raw.isNullOrBlank()) return null

        val trimmed = raw.trim().take(MAX_INPUT_CHARS)
        val decoded = try {
            URLDecoder.decode(trimmed, "UTF-8")
        } catch (_: Exception) {
            trimmed
        }

        // Check both decoded and raw text (handles double-encoded or literal '+' signs safely)
        for (candidate in listOf(decoded, trimmed).distinct()) {
            val mQuery = QUERY_PATTERN.matcher(candidate)
            if (mQuery.find()) {
                validPair(mQuery.group(1), mQuery.group(2))?.let { return it }
            }

            val mBang = BANG_PATTERN.matcher(candidate)
            if (mBang.find()) {
                validPair(mBang.group(1), mBang.group(2))?.let { return it }
            }

            val mAt = AT_PATTERN.matcher(candidate)
            if (mAt.find()) {
                validPair(mAt.group(1), mAt.group(2))?.let { return it }
            }

            val mGeo = GEO_PATTERN.matcher(candidate)
            if (mGeo.find()) {
                validPair(mGeo.group(1), mGeo.group(2))?.let { return it }
            }

            val mRaw = RAW_PATTERN.matcher(candidate)
            if (mRaw.find()) {
                validPair(mRaw.group(1), mRaw.group(2))?.let { return it }
            }
        }
        return null
    }
}
