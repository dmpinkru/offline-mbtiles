package dev.offlinembtiles.app.util

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

enum class CoordFormat { DEGREES, DMS }

/** Formatting helpers for WGS-84 coordinates (F5, F7, L5). */
object CoordFormatter {

    /** Format a single latitude with N/S suffix. */
    fun formatLatitude(lat: Double, format: CoordFormat): String =
        formatCoordinate(lat, format, 'N', 'S')

    /** Format a single longitude with E/W suffix. */
    fun formatLongitude(lon: Double, format: CoordFormat): String =
        formatCoordinate(lon, format, 'E', 'W')

    fun formatPair(lat: Double, lon: Double, format: CoordFormat, separator: String = ", "): String =
        formatLatitude(lat, format) + separator + formatLongitude(lon, format)

    private fun formatCoordinate(value: Double, format: CoordFormat, posSuffix: Char, negSuffix: Char): String {
        val hemisphere = if (value >= 0) posSuffix else negSuffix
        return when (format) {
            CoordFormat.DEGREES -> String.format(Locale.US, "%.6f°%c", abs(value), hemisphere)
            CoordFormat.DMS -> {
                val total = abs(value)
                var deg = floor(total).toInt()
                val minFloat = (total - deg) * 60.0
                var min = floor(minFloat).toInt()
                var sec = (minFloat - min) * 60.0
                // Rounding carry handling
                if (sec >= 59.995) {
                    sec = 0.0
                    min += 1
                }
                if (min >= 60) {
                    min = 0
                    deg += 1
                }
                String.format(Locale.US, "%d°%02d′%04.1f″%c", deg, min, sec, hemisphere)
            }
        }
    }

    /**
     * Parse a user-entered coordinate value ("55.751244", "55°45'04.5\"N", "-37.6", "37.6 W").
     * Returns null on invalid input.
     */
    fun parseCoordinate(input: String, isLatitude: Boolean): Double? {
        val s = input.trim()
        if (s.isEmpty()) return null
        val limit = if (isLatitude) 90.0 else 180.0

        // Degrees decimal with optional hemisphere letter
        val dec = Regex("^([+-]?\\d{1,3}(?:[.,]\\d+)?)\\s*°?\\s*([NSEWnsew])?$").find(s)
        if (dec != null) {
            val v = dec.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val hemi = dec.groupValues[2].uppercase()
            var result = v
            if (hemi == "S" || hemi == "W") result = -abs(v)
            if (result > limit || result < -limit) return null
            return result
        }

        // DMS: d° m' s" with optional hemisphere
        val dms = Regex(
            "^([+-]?\\d{1,3})[°d:]\\s*(\\d{1,2})['′m:]\\s*(\\d{1,2}(?:\\.\\d+)?)?[\"″s]?\\s*([NSEWnsew])?$"
        ).find(s)
        if (dms != null) {
            val d = dms.groupValues[1].toDoubleOrNull() ?: return null
            val m = dms.groupValues[2].toDoubleOrNull() ?: return null
            val sec = dms.groupValues[3].ifEmpty { "0" }.toDoubleOrNull() ?: return null
            if (m >= 60 || sec >= 60) return null
            val sign = if (d < 0) -1.0 else 1.0
            var result = sign * (abs(d) + m / 60.0 + sec / 3600.0)
            val hemi = dms.groupValues[4].uppercase()
            if (hemi == "S" || hemi == "W") result = -abs(result)
            if (result > limit || result < -limit) return null
            return result
        }
        return null
    }
}
