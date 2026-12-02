package dev.offlinembtiles.app.data

import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.tan
import dev.offlinembtiles.app.util.TileMath

/**
 * Read-only MBTiles 1.2 reader tolerant to SASPlanet quirks (SPEC §4):
 *  - both storage schemas: direct `tiles` table and dedup VIEW (map+images),
 *  - metadata values stored as TEXT / missing / empty,
 *  - format detection by byte signature, not only metadata.format,
 *  - missing bounds/minzoom/maxzoom computed from tile extents,
 *  - TMS/XYZ heuristic for the Y axis.
 *
 * All queries go through the logical name `tiles` / `metadata`; physical structure
 * is never assumed. Service tables (android_metadata etc.) are ignored.
 */
class MbtilesReader(private val db: SQLiteDatabaseCompat) : AutoCloseable {

    companion object {
        /** Open read-only; throws typed [MbtilesException] on unusable files. */
        fun open(file: File): MbtilesReader {
            if (!file.exists() || file.length() < 16) throw MbtilesException.NotSqlite()
            // Magic header check "SQLite format 3\0"
            val header = ByteArray(16)
            try {
                file.inputStream().use { it.read(header) }
            } catch (_: Exception) {
                throw MbtilesException.Corrupted()
            }
            if (String(header, Charsets.ISO_8859_1) != "SQLite format 3\u0000") {
                throw MbtilesException.NotSqlite()
            }
            val db = try {
                SQLiteDatabaseCompat.openReadOnly(file)
            } catch (e: SQLiteException) {
                throw MbtilesException.Corrupted(cause = e)
            } catch (e: IllegalStateException) {
                throw MbtilesException.Corrupted(cause = e)
            }
            val reader = MbtilesReader(db)
            try {
                reader.validate()
            } catch (e: Throwable) {
                reader.close()
                throw e
            }
            return reader
        }

        /** Detect image format by magic bytes (PNG / JPEG / RIFF-WEBP). */
        fun detectFormat(blob: ByteArray?): TileFormat {
            if (blob == null || blob.size < 12) return TileFormat.UNKNOWN
            return when {
                blob[0] == 0x89.toByte() && blob[1] == 'P'.code.toByte() &&
                    blob[2] == 'N'.code.toByte() && blob[3] == 'G'.code.toByte() -> TileFormat.PNG

                blob[0] == 0xFF.toByte() && blob[1] == 0xD8.toByte() -> TileFormat.JPEG

                blob[0] == 'R'.code.toByte() && blob[1] == 'I'.code.toByte() &&
                    blob[2] == 'F'.code.toByte() && blob[3] == 'F'.code.toByte() &&
                    blob[8] == 'W'.code.toByte() && blob[9] == 'E'.code.toByte() &&
                    blob[10] == 'B'.code.toByte() && blob[11] == 'P'.code.toByte() -> TileFormat.WEBP

                else -> TileFormat.UNKNOWN
            }
        }

        /** Parse "west,south,east,north"; tolerant to ordering mistakes minimal. */
        fun parseBounds(value: String?): LatLonBox? {
            if (value.isNullOrBlank()) return null
            val parts = value.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            if (parts.size != 4) return null
            var (a, b, c, d) = parts
            // Some exporters write north,south pairs inconsistently; normalize order.
            val west = minOf(a, c); val east = maxOf(a, c)
            val south = minOf(b, d); val north = maxOf(b, d)
            if (west !in -180.0..180.0 || east !in -180.0..180.0) return null
            if (south < -90.0 || north > 90.0 || south >= north) return null
            return LatLonBox(west, south, east, north)
        }

        /** Tolerant int parsing (values may be TEXT or empty). */
        fun parseIntLoose(value: String?): Int? =
            value?.trim()?.toIntOrNull() ?: value?.trim()?.toDoubleOrNull()?.toInt()

        fun parseDoubleLoose(value: String?): Double? = value?.trim()?.toDoubleOrNull()
    }

    private fun validate() {
        if (!tableExists("tiles")) throw MbtilesException.NoTilesTable()
        if (!tableExists("metadata")) throw MbtilesException.NoMetadataTable()
    }

    private fun tableExists(name: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND lower(name)=lower(?) LIMIT 1",
            arrayOf(name)
        ).use { return it.count > 0 }
    }

    /** Raw metadata map (lowercased keys). */
    fun readMetadataRaw(): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        try {
            db.rawQuery("SELECT name, value FROM metadata", null).use { c ->
                while (c.moveToNext()) {
                    val k = c.getString(0)?.lowercase(Locale.US) ?: continue
                    val v = c.getString(1) ?: ""
                    if (k.isNotEmpty()) map[k] = v
                }
            }
        } catch (_: SQLiteException) {
            throw MbtilesException.Corrupted()
        }
        return map
    }

    /** Fetch one tile by XYZ coordinates, honoring the Y-axis mode. */
    fun getTile(z: Int, x: Int, yXyz: Int, mode: YAxisMode): ByteArray? {
        val row = if (mode == YAxisMode.TMS) TileMath.xyzToTmsRow(yXyz, z) else yXyz
        return try {
            db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1",
                arrayOf(z.toString(), x.toString(), row.toString())
            ).use { c -> if (c.moveToFirst()) c.getBlob(0) else null }
        } catch (_: SQLiteException) {
            null
        }
    }

    /** Any sample tile blob for format/size sniffing. */
    private fun anySampleBlob(): ByteArray? {
        return try {
            db.rawQuery("SELECT tile_data FROM tiles LIMIT 1", null)
                .use { c -> if (c.moveToFirst()) c.getBlob(0) else null }
        } catch (_: SQLiteException) {
            null
        }
    }

    /** Count of tiles; returns 0 when the view is broken. */
    fun countTiles(): Long =
        try {
            db.rawQuery("SELECT COUNT(*) FROM tiles", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        } catch (_: SQLiteException) {
            0L
        }

    /**
     * Compute (minZoom, maxZoom, bounds) from actual tile extents when metadata lacks them
     * (SPEC §4.2, §10). Uses per-zoom column/row extents (Appendix A SQL).
     */
    private fun computeExtents(): Triple<Int, Int, LatLonBox?> {
        var minZ = Int.MAX_VALUE
        var maxZ = -1
        var w = 180.0; var e = -180.0; var s = 90.0; var n = -90.0
        var ok = false
        try {
            db.rawQuery(
                "SELECT zoom_level, MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) " +
                    "FROM tiles GROUP BY zoom_level",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val z = c.getInt(0)
                    minZ = minOf(minZ, z); maxZ = maxOf(maxZ, z)
                    // Use the lowest zoom level for geographic extent (best precision)
                    if (z == minZ) {
                        val n1 = (1L shl z).toDouble()
                        val colMin = c.getInt(1); val colMax = c.getInt(2)
                        val rowMin = c.getInt(3); val rowMax = c.getInt(4)
                        // Assume TMS rows here; symmetric enough for a fallback box.
                        val yTopXyz = n1 - 1.0 - rowMax  // TMS max row -> smallest XYZ y
                        val yBotXyz = n1 - 1.0 - rowMin
                        w = minOf(w, xfToLon(colMin.toDouble(), n1))
                        e = maxOf(e, xfToLon((colMax + 1).toDouble(), n1))
                        n = maxOf(n, xfToLat(yTopXyz, n1))
                        s = minOf(s, xfToLat((yBotXyz + 1.0), n1))
                        ok = true
                    }
                }
            }
        } catch (_: SQLiteException) {
            return Triple(0, 0, null)
        }
        if (maxZ < 0) return Triple(0, 0, null)
        return Triple(minZ, maxZ, if (ok) LatLonBox(w.coerceIn(-180.0, 180.0), s, e, n) else null)
    }

    private fun xfToLon(xf: Double, world: Double) = xf / world * 360.0 - 180.0

    private fun xfToLat(yf: Double, world: Double): Double {
        val m = Math.PI - 2.0 * Math.PI * yf / world
        return Math.toDegrees(kotlin.math.atan((Math.exp(m) - Math.exp(-m)) / 2.0))
    }

    /**
     * Y-axis heuristic (SPEC §4.3): compare coverage around center/bounds under both
     * interpretations using land/ocean plausibility. Real maps concentrate non-empty tiles
     * in the exported area; mirrored indexing puts them into an unlikely zone.
     * Returns null when ambiguous.
     */
    private fun guessYMode(meta: Map<String, String>, minZ: Int, maxZ: Int, bounds: LatLonBox?): YAxisMode? {
        val probeZ = ((minZ + maxZ) / 2).coerceIn(minZ, maxZ)
        if (probeZ > 20) return null
        val world = 1L shl probeZ

        // Candidate region: bounds center at probe zoom, window of tiles.
        val lat: Double; val lon: Double
        when {
            bounds != null -> { lat = bounds.centerLat; lon = bounds.centerLon }
            meta["center"] != null -> {
                val p = meta.getValue("center").split(",").mapNotNull { it.trim().toDoubleOrNull() }
                if (p.size < 2) return null
                lon = p[0]; lat = p[1]
            }
            else -> return null
        }
        if (abs(lat) < 3.0) return null // near equator both modes are identical-ish; ambiguous

        val cx = TileMath.lonToX(lon, probeZ).toDouble()
        val cyXyz = TileMath.latToYf(lat, probeZ)

        // Query hits inside a small window for each interpretation.
        fun hitsFor(mode: YAxisMode): Int {
            var hits = 0
            for (dx in -2..2) for (dy in -2..2) {
                val x = (cx + dx).toInt()
                val yXyz = cyXyz.toInt() + dy
                if (x < 0 || x >= world || yXyz < 0 || yXyz >= world) continue
                val row = if (mode == YAxisMode.TMS) (world - 1 - yXyz).toInt() else yXyz
                try {
                    db.rawQuery(
                        "SELECT 1 FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1",
                        arrayOf(probeZ.toString(), x.toString(), row.toString())
                    ).use { if (it.moveToFirst()) hits++ }
                } catch (_: SQLiteException) {
                    return -1
                }
            }
            return hits
        }

        val tmsHits = hitsFor(YAxisMode.TMS)
        val xyzHits = hitsFor(YAxisMode.XYZ)
        if (tmsHits < 0 || xyzHits < 0) return null
        return when {
            tmsHits == 0 && xyzHits == 0 -> null
            tmsHits > xyzHits -> YAxisMode.TMS
            xyzHits > tmsHits -> YAxisMode.XYZ
            else -> null // equal coverage -> ambiguous; default TMS + hint (handled in UI)
        }
    }

    /** Full tolerant info parse used at open time and for catalog caching (F6). */
    fun readInfo(): MbtilesInfo {
        val meta = readMetadataRaw()
        val fmtMeta = meta["format"]?.trim()?.lowercase(Locale.US)
        val isVector = fmtMeta == "pbf" || fmtMeta == "mvt" || fmtMeta == "vector_tiles" ||
            fmtMeta == "application/x-protobuf"

        val count = countTiles()
        if (count == 0L) throw MbtilesException.Empty()

        val sample = anySampleBlob()
        val sigFormat = detectFormat(sample)
        val format = if (isVector) TileFormat.UNKNOWN
        else when (sigFormat) {
            TileFormat.UNKNOWN -> when (fmtMeta) {
                "png" -> TileFormat.PNG
                "jpg", "jpeg" -> TileFormat.JPEG
                "webp" -> TileFormat.WEBP
                else -> TileFormat.UNKNOWN
            }
            else -> sigFormat
        }

        var minZ = parseIntLoose(meta["minzoom"])
        var maxZ = parseIntLoose(meta["maxzoom"])
        var bounds = parseBounds(meta["bounds"])

        if (minZ == null || maxZ == null || bounds == null) {
            val (czMin, czMax, cb) = computeExtents()
            minZ = minZ ?: czMin
            maxZ = maxZ ?: czMax
            bounds = bounds ?: cb
        }
        // Sanity clamp
        minZ = minZ.coerceIn(0, 30)
        maxZ = maxZ.coerceIn(minZ, 30)

        val centerPair = meta["center"]?.let { c ->
            val p = c.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            if (p.size >= 2) Pair(p[1], p[0]) else null
        }

        var tilePx = 256
        if (sample != null && !isVector) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(sample, 0, sample.size, opts)
            if (opts.outWidth > 0) tilePx = opts.outWidth
        }

        val heuristic = if (isVector) null else guessYMode(meta, minZ, maxZ, bounds)

        return MbtilesInfo(
            name = meta["name"]?.ifBlank { null },
            format = format,
            minZoom = minZ,
            maxZoom = maxZ,
            bounds = bounds,
            center = centerPair,
            attribution = meta["attribution"]?.ifBlank { null },
            version = meta["version"]?.ifBlank { null },
            tileCount = count,
            tileWidthPx = tilePx,
            isVector = isVector,
            yModeHeuristic = heuristic
        )
    }

    override fun close() {
        try { db.close() } catch (_: Exception) {}
    }
}
