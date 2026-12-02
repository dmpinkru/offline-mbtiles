package dev.offlinembtiles.app.data

/** Axis scheme for tile rows inside an MBTiles file. */
enum class YAxisMode {
    /** Standard MBTiles 1.2: rows counted bottom-up. */
    TMS,

    /** SASPlanet quirk: rows actually stored top-down (Google/OSM style). */
    XYZ
}

enum class TileFormat { PNG, JPEG, WEBP, UNKNOWN }

/** Geographic bounds in WGS-84 degrees (west, south, east, north). */
data class LatLonBox(val west: Double, val south: Double, val east: Double, val north: Double) {
    val centerLat get() = (south + north) / 2.0
    val centerLon get() = (west + east) / 2.0
    fun contains(lat: Double, lon: Double): Boolean =
        lat in south..north && lon in west..east
}

/** Parsed, tolerant metadata of one MBTiles file (SPEC §4.2). */
data class MbtilesInfo(
    val name: String?,
    val format: TileFormat,
    val minZoom: Int,
    val maxZoom: Int,
    val bounds: LatLonBox?,
    val center: Pair<Double, Double>?, // lat, lon
    val attribution: String?,
    val version: String?,
    val tileCount: Long,
    val tileWidthPx: Int,             // decoded from a sample tile (256 or 512)
    val isVector: Boolean,            // pbf detected -> unsupported in v1
    val yModeHeuristic: YAxisMode?    // null when ambiguous / not applicable
)

/** Catalog entry describing an imported file (F2). */
data class MbtilesFileEntry(
    val id: String,           // hash(path + size + mtime)
    val displayName: String,
    val internalPath: String,
    val sizeBytes: Long,
    val importedAtMillis: Long,
    val info: MbtilesInfo?    // cached summary (may be null until first open)
)

/** Typed, diagnosable errors surfaced to the UI (SPEC §10). */
sealed class MbtilesException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NotSqlite : MbtilesException("not_sqlite")
    class Corrupted : MbtilesException("corrupted")
    class NoTilesTable : MbtilesException("no_tiles_table")
    class NoMetadataTable : MbtilesException("no_metadata_table")
    class VectorUnsupported : MbtilesException("vector_unsupported")
    class Empty : MbtilesException("empty_tiles")
}
