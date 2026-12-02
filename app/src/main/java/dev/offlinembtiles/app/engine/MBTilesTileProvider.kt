package dev.offlinembtiles.app.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import dev.offlinembtiles.app.data.MbtilesReader
import dev.offlinembtiles.app.data.YAxisMode
import org.osmdroid.tileprovider.MapTile
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.util.TileLooper
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Custom tile provider over [MbtilesReader] (SPEC §8): explicit TMS↔XYZ conversion,
 * VIEW-schema support, underzoom fallback and an adaptive LRU bitmap cache.
 * The stock osmdroid MBTilesTileProvider is intentionally NOT used.
 */
class MBTilesTileProvider(
    private val reader: MbtilesReader,
    private val tileSizePx: Int,
    minZoom: Int,
    maxZoom: Int,
    memoryCacheBytes: Int,
) : MapTileProviderBase(
    // Tile stack: current zoom first, then parents for underzoom fallback (§4.4).
    TileLooper(minZoom, maxZoom, maxZoom - minZoom + 1)
) {
    /** Volatile so the UI thread can flip it without locks; IO threads read per tile. */
    @Volatile
    var yAxisMode: YAxisMode = YAxisMode.TMS

    private val zoomRange = minZoom..maxZoom

    private val bitmapCache = object : LruCache<Long, Bitmap>(memoryCacheBytes) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
        override fun entryRemoved(evicted: Boolean, key: Long, oldValue: Bitmap, newValue: Bitmap?) {
            // Do NOT recycle: osmdroid may still hold references while drawing.
            // GC reclaims bitmaps since Android 3+ stores pixels on the Java heap.
        }
    }

    /** Tiles known to be absent/corrupt — avoid repeated DB hits; bounded FIFO. */
    private val missSet: MutableSet<Long> =
        Collections.synchronizedSet(object : LinkedHashSet<Long>(4096, 0.75f) {
            private var overflowRemovalEligible = true
            override fun add(element: Long): Boolean {
                if (size >= MAX_MISSES) clear()
                return super.add(element)
            }
        })

    private val decodeThread = Executors.newFixedThreadPool(
        DECODE_THREADS,
        object : ThreadFactory {
            private val n = AtomicInteger(0)
            override fun newThread(r: Runnable) =
                Thread(r, "mbtiles-decode-${n.incrementAndGet()}").apply { isDaemon = true; priority = Thread.NORM_PRIORITY + 1 }
        }
    )

    init {
        setZoomLevel(minZoom, maxZoom)
    }

    fun clearCaches() {
        bitmapCache.evictAll()
        missSet.clear()
    }

    override fun onDetach() {
        super.onDetach()
        decodeThread.shutdownNow()
        clearCaches()
    }

    override fun loadTile(mapTile: MapTile) {
        val z = mapTile.zoomLevel
        if (z !in zoomRange) {
            // Out of file range: let osmdroid show parents (underzoom) via TileLooper.
            tileResponseMojo?.mojoCompleteForTile(mapTile)
            return
        }
        val key = keyOf(z, mapTile.x, mapTile.y)
        if (missSet.contains(key)) {
            tileResponseMojo?.mojoCompleteForTile(mapTile)
            return
        }
        val cached = bitmapCache.get(key)
        if (cached != null) {
            pushTileToLayers(mapTile, cached)
            tileResponseMojo?.mojoCompleteForTile(mapTile)
            return
        }
        decodeThread.execute {
            try {
                val bmp = decodeTile(z, mapTile.x, mapTile.y)
                if (bmp != null) {
                    bitmapCache.put(key, bmp)
                    pushTileToLayers(mapTile, bmp)
                } else {
                    missSet.add(key)
                }
            } catch (e: Throwable) {
                // Broken blob / DB error: log, placeholder handled by osmdroid; never crash (§10)
                android.util.Log.w(TAG, "Tile $mapTile load failed: ${e.message}")
                missSet.add(key)
            } finally {
                tileResponseMojo?.mojoCompleteForTile(mapTile)
            }
        }
    }

    private fun pushTileToLayers(tile: MapTile, bmp: Bitmap) {
        try {
            mTileRequestHandlerGson ?: Unit // no-op guard for older APIs
        } catch (_: Throwable) {}
        try {
            tile.layers.forEach { layer -> layer.pushTileDrawable(android.graphics.drawable.BitmapDrawable(bmp), tile) }
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "pushTile failed: ${e.message}")
        }
    }

    /** Decode with underzoom: try requested z, then walk up to parent tiles (§4.4). */
    private fun decodeTile(z: Int, x: Int, y: Int): Bitmap? {
        var cz = z
        var cx = x
        var cy = y
        while (cz >= zoomRange.first) {
            val blob = reader.getTile(cz, cx, cy, yAxisMode)
            if (blob != null && blob.isNotEmpty()) {
                val bmp = BitmapFactory.decodeByteArray(blob, 0, blob.size)
                if (bmp != null) {
                    return if (cz == z && bmp.width >= tileSizePx) bmp
                    else scaleToTile(bmp, tileSizePx shl (z - cz))
                }
            }
            cz--; cx = cx shr 1; cy = cy shr 1
        }
        return null
    }

    private fun scaleToTile(src: Bitmap, targetPx: Int): Bitmap {
        if (src.width == targetPx && src.height == targetPx) return src
        val scaled = Bitmap.createScaledBitmap(src, targetPx, targetPx, true)
        if (scaled !== src) src.recycle()
        return scaled
    }

    companion object {
        private const val TAG = "MBTilesTileProvider"
        private const val DECODE_THREADS = 4
        private const val MAX_MISSES = 200_000
        fun keyOf(z: Int, x: Int, y: Int): Long =
            (z.toLong() shl 40) or (x.toLong() shl 20) or y.toLong()
    }
}
