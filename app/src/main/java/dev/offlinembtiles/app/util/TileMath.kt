package dev.offlinembtiles.app.util

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Tile / coordinate math for EPSG:3857 slippy maps (SPEC Appendix A).
 *
 * XYZ scheme: rows counted top-down (Google/OSM).
 * TMS scheme (MBTiles 1.2): tile_row = (1 shl z) - 1 - y_xyz.
 */
object TileMath {

    /** Latitude clamp for Web Mercator. */
    const val MAX_LATITUDE = 85.0511287798

    fun worldSizePx(zoomLevelDouble: Double, tileSizePx: Int): Double =
        tileSizePx * Math.pow(2.0, zoomLevelDouble)

    /** Longitude -> fractional X tile coordinate at integer zoom z. */
    fun lonToXf(lonDeg: Double, z: Int): Double = (lonDeg + 180.0) / 360.0 * (1L shl z)

    /** Latitude -> fractional Y (XYZ, top-down) tile coordinate at integer zoom z. */
    fun latToYf(latDeg: Double, z: Int): Double {
        val phi = max(-MAX_LATITUDE, min(MAX_LATITUDE, latDeg)) * Math.PI / 180.0
        return (1.0 - ln(tan(phi) + 1.0 / kotlin.math.cos(phi)) / Math.PI) / 2.0 * (1L shl z)
    }

    /** Integer floor of [lonToXf]; clamped into [0, 2^z - 1]. */
    fun lonToX(lonDeg: Double, z: Int): Int =
        lonToXf(lonDeg, z).toInt().coerceIn(0, (1 shl z) - 1)

    /** Integer floor of [latToYf] (XYZ row); clamped into [0, 2^z - 1]. */
    fun latToY(latDeg: Double, z: Int): Int =
        latToYf(latDeg, z).toInt().coerceIn(0, (1 shl z) - 1)

    /** Fractional X -> longitude degrees. */
    fun xfToLon(xf: Double, z: Int): Double = xf / (1L shl z) * 360.0 - 180.0

    /** Fractional Y (XYZ, top-down) -> latitude degrees. */
    fun yfToLat(yf: Double, z: Int): Double {
        val n = Math.PI - 2.0 * Math.PI * yf / (1L shl z)
        return Math.toDegrees(kotlin.math.atan(sinh(n)))
    }

    private fun sinh(x: Double): Double = (Math.exp(x) - Math.exp(-x)) / 2.0

    /** XYZ row -> TMS row (and vice versa — the transform is an involution). */
    fun xyzToTmsRow(y: Int, z: Int): Int = (1 shl z) - 1 - y

    /**
     * Convert a center given in "map pixels" (absolute mercator pixel space at the base
     * zoom, as used by osmdroid) to geographic coordinates.
     */
    fun mapXToLon(mapX: Double, worldSizePxAtBase: Double, baseZoomPixelsPerDegRef: Double = 0.0): Double =
        // kept for clarity; unused shortcut
        mapX / worldSizePxAtBase * 360.0 - 180.0
}
