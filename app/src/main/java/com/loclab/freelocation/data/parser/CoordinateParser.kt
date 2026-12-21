package com.loclab.freelocation.data.parser

import com.loclab.freelocation.data.model.MockLocationItem
import java.util.Base64
import java.util.Locale

/**
 * Pure JVM parser for WGS84 coordinates, LocLab S-Codes, map links, and GPX/JSON snippets.
 * Uses java.util.Base64 so it is directly testable via JUnit without Robolectric.
 */
object CoordinateParser {

    const val SCODE_PREFIX = "LOCLAB://v1/"

    private val COORD_REGEX = Regex(
        """^\s*(-?\d+(?:\.\d+)?)\s*[,，\s]\s*(-?\d+(?:\.\d+)?)(?:\s*[,，\s]\s*(-?\d+(?:\.\d+)?))?\s*$"""
    )
    private val GEO_URI_REGEX = Regex("""geo:(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val GMAPS_AT_REGEX = Regex("""@(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""")
    private val Q_PARAM_REGEX = Regex("""[?&](?:q|ll|center|loc)=(-?\d+(?:\.\d+)?)(?:%2C|,)(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val LAT_LNG_PARAM_REGEX = Regex("""[?&]lat=(-?\d+(?:\.\d+)?).*?[?&](?:lng|lon)=(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val GPX_PT_REGEX = Regex("""<(?:wpt|trkpt)\b[^>]*lat="(-?\d+(?:\.\d+)?)"[^>]*lon="(-?\d+(?:\.\d+)?)"""", RegexOption.IGNORE_CASE)
    private val EMBEDDED_PAIR_REGEX = Regex("""(-?\d{1,2}\.\d+)\s*[,，]\s*(-?\d{1,3}\.\d+)""")

    fun isValid(lat: Double, lng: Double): Boolean =
        lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0

    fun encodeSCode(item: MockLocationItem): String {
        val safeName = escapeJson(item.name)
        val safeAddr = escapeJson(item.address)
        val payload = """{"name":"$safeName","addr":"$safeAddr","lat":${item.latitude},"lng":${item.longitude},"alt":${item.altitude}}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
        return SCODE_PREFIX + encoded
    }

    fun parse(rawInput: String): MockLocationItem? {
        val input = rawInput.trim()
        if (input.isEmpty()) return null

        if (input.startsWith(SCODE_PREFIX, ignoreCase = true)) {
            return parseSCode(input.substring(SCODE_PREFIX.length))
        }

        COORD_REGEX.matchEntire(input)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull() ?: return null
            val lng = m.groupValues[2].toDoubleOrNull() ?: return null
            val alt = m.groupValues[3].takeIf { it.isNotBlank() }?.toDoubleOrNull() ?: 0.0
            if (isValid(lat, lng)) {
                return buildItem(lat, lng, alt, labelFromCoords(lat, lng))
            }
            return null
        }

        GEO_URI_REGEX.find(input)?.let { return fromMatch(it) }
        GMAPS_AT_REGEX.find(input)?.let { return fromMatch(it) }
        Q_PARAM_REGEX.find(input)?.let { return fromMatch(it) }
        LAT_LNG_PARAM_REGEX.find(input)?.let { return fromMatch(it) }
        GPX_PT_REGEX.find(input)?.let { return fromMatch(it) }

        // Fallback: line-by-line or embedded decimal coordinate pair
        for (line in input.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            COORD_REGEX.matchEntire(t)?.let { m ->
                val lat = m.groupValues[1].toDoubleOrNull()
                val lng = m.groupValues[2].toDoubleOrNull()
                val alt = m.groupValues[3].takeIf { it.isNotBlank() }?.toDoubleOrNull() ?: 0.0
                if (lat != null && lng != null && isValid(lat, lng)) {
                    return buildItem(lat, lng, alt, labelFromCoords(lat, lng))
                }
            }
        }

        EMBEDDED_PAIR_REGEX.find(input)?.let { return fromMatch(it) }
        return null
    }

    private fun fromMatch(m: MatchResult): MockLocationItem? {
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lng = m.groupValues[2].toDoubleOrNull() ?: return null
        if (!isValid(lat, lng)) return null
        return buildItem(lat, lng, 0.0, labelFromCoords(lat, lng))
    }

    private fun parseSCode(b64: String): MockLocationItem? {
        return runCatching {
            val json = String(Base64.getUrlDecoder().decode(b64.trim()), Charsets.UTF_8)
            val lat = extractJsonDouble(json, "lat") ?: return null
            val lng = extractJsonDouble(json, "lng") ?: return null
            if (!isValid(lat, lng)) return null
            val alt = extractJsonDouble(json, "alt") ?: 0.0
            val name = extractJsonString(json, "name").orEmpty().ifBlank { labelFromCoords(lat, lng) }
            val addr = extractJsonString(json, "addr").orEmpty()
            MockLocationItem(
                name = name,
                address = addr,
                latitude = lat,
                longitude = lng,
                altitude = alt
            )
        }.getOrNull()
    }

    private fun buildItem(lat: Double, lng: Double, alt: Double, name: String): MockLocationItem =
        MockLocationItem(
            name = name,
            address = labelFromCoords(lat, lng),
            latitude = lat,
            longitude = lng,
            altitude = alt
        )

    private fun labelFromCoords(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.6f, %.6f", lat, lng)

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    private fun extractJsonDouble(json: String, key: String): Double? {
        val rx = Regex(""""$key"\s*:\s*(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""")
        return rx.find(json)?.groupValues?.get(1)?.toDoubleOrNull()
    }

    private fun extractJsonString(json: String, key: String): String? {
        val rx = Regex(""""$key"\s*:\s*"((?:\\.|[^"\\])*)"""")
        return rx.find(json)?.groupValues?.get(1)
            ?.replace("\\\"", "\"")
            ?.replace("\\\\", "\\")
    }
}
