package dev.offlinembtiles.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class CoordFormatPref { DEGREES, DMS }

/** Map camera state persisted for restore (F2, F13). */
data class CameraState(val lat: Double, val lon: Double, val zoom: Double)

/** Immutable snapshot of persisted settings/state (SPEC §7.2). */
data class AppSettings(
    val lastFileId: String? = null,
    val lastFileName: String? = null,
    val lastFileUri: String? = null,
    val lastFilePath: String? = null,
    val lastFolderUri: String? = null,
    val mapCenterLat: Double? = null,
    val mapCenterLon: Double? = null,
    val mapZoom: Double? = null,
    /** fileId -> true when the user forced XYZ for that file. */
    val yInvertOverrides: Map<String, Boolean> = emptyMap(),
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val coordFormat: CoordFormatPref = CoordFormatPref.DEGREES,
    val followDefault: Boolean = true,
    val keepScreenOn: Boolean = false,
    val prefsVersion: Int = PREFS_VERSION,
) {
    companion object {
        const val PREFS_VERSION = 1
    }
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * DataStore(Preferences)-backed persistence with atomic writes, versioning and
 * corruption-tolerant reads (§7.1): on any damage we reset to defaults and log —
 * never crash. Camera writes are debounced (500 ms / gesture end); structural
 * changes flush immediately; [flushNow] is called from onStop.
 */
class SettingsStore(private val context: Context) {

    private val ds = context.dataStore

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings

    @Volatile
    private var loaded = false

    // camera debounce
    private val cameraDirty = AtomicLong(0)
    private val cameraMutex = Mutex()
    @Volatile private var pendingCamera: Triple<Double, Double, Double>? = null

    suspend fun load(): AppSettings {
        if (loaded) return _settings.value
        val snapshot = try {
            ds.data.first()
        } catch (e: IOException) {
            android.util.Log.w(TAG, "DataStore unreadable, resetting to defaults", e)
            emptyPreferences()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "DataStore corrupted, resetting to defaults", e)
            emptyPreferences()
        }
        _settings.value = try {
            parse(snapshot).migrate()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Preference parse failure — defaults", e)
            AppSettings()
        }
        loaded = true
        return _settings.value
    }

    /** Version migration hook (§7.2 prefs_version). Unknown newer version → defaults. */
    private fun AppSettings.migrate(): AppSettings = when (prefsVersion) {
        1 -> this
        else -> {
            android.util.Log.w(TAG, "prefs_version $prefsVersion unsupported — using defaults")
            AppSettings()
        }
    }

    private fun parse(p: Preferences): AppSettings = AppSettings(
        lastFileId = p[str(KEY_LAST_FILE_ID)],
        lastFileName = p[str(KEY_LAST_FILE_NAME)],
        lastFileUri = p[str(KEY_LAST_FILE_URI)],
        lastFilePath = p[str(KEY_LAST_FILE_PATH)],
        lastFolderUri = p[str(KEY_LAST_FOLDER_URI)],
        mapCenterLat = p[dbl(KEY_CENTER_LAT)],
        mapCenterLon = p[dbl(KEY_CENTER_LON)],
        mapZoom = p[dbl(KEY_ZOOM)],
        yInvertOverrides = parseYOverrides(p[str(KEY_Y_OVERRIDES)]),
        theme = p[str(KEY_THEME)]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
        coordFormat = p[str(KEY_COORD_FORMAT)]?.let { runCatching { CoordFormatPref.valueOf(it) }.getOrNull() }
            ?: CoordFormatPref.DEGREES,
        followDefault = p[bool(KEY_FOLLOW_DEFAULT)] ?: true,
        keepScreenOn = p[bool(KEY_KEEP_SCREEN_ON)] ?: false,
        prefsVersion = p[int(KEY_PREFS_VERSION)] ?: AppSettings.PREFS_VERSION,
    )

    private fun parseYOverrides(json: String?): Map<String, Boolean> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val o = JSONObject(json)
            buildMap { o.keys().forEach { k -> put(k, o.getBoolean(k)) } }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private suspend fun write(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        try {
            ds.edit(block)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Preference write failed", e)
        }
    }

    /** Immediate write on open/close of a file (§7.1). */
    suspend fun setLastFile(entry: MbtilesFileEntry?, sourceUri: Uri?, camera: CameraState? = null) {
        write { p ->
            if (entry == null) {
                p.remove(KEY_LAST_FILE_ID); p.remove(KEY_LAST_FILE_NAME)
                p.remove(KEY_LAST_FILE_PATH); p.remove(KEY_LAST_FILE_URI)
                p.remove(KEY_CENTER_LAT); p.remove(KEY_CENTER_LON); p.remove(KEY_ZOOM)
            } else {
                p[KEY_LAST_FILE_ID] = entry.id
                p[KEY_LAST_FILE_NAME] = entry.displayName
                p[KEY_LAST_FILE_PATH] = entry.internalPath
                p[KEY_LAST_FILE_URI] = sourceUri?.toString()
                if (camera != null) {
                    p[KEY_CENTER_LAT] = camera.lat
                    p[KEY_CENTER_LON] = camera.lon
                    p[KEY_ZOOM] = camera.zoom
                } else {
                    p.remove(KEY_CENTER_LAT); p.remove(KEY_CENTER_LON); p.remove(KEY_ZOOM)
                }
            }
            p[KEY_PREFS_VERSION] = AppSettings.PREFS_VERSION
        }
        pendingCamera = null
        _settings.value = _settings.value.copy(
            lastFileId = entry?.id,
            lastFileName = entry?.displayName,
            lastFilePath = entry?.internalPath,
            lastFileUri = sourceUri?.toString() ?: _settings.value.lastFileUri,
            mapCenterLat = if (entry == null) null else camera?.lat ?: _settings.value.mapCenterLat,
            mapCenterLon = if (entry == null) null else camera?.lon ?: _settings.value.mapCenterLon,
            mapZoom = if (entry == null) null else camera?.zoom ?: _settings.value.mapZoom,
        )
    }

    /** Debounced camera save (500 ms) — call on every camera change; flush at gesture end/onStop. */
    fun publishCamera(lat: Double, lon: Double, zoom: Double, scope: CoroutineScope) {
        pendingCamera = Triple(lat, lon, zoom)
        cameraDirty.set(System.currentTimeMillis())
        scope.launch(Dispatchers.IO) {
            // simple trailing debounce
            kotlinx.coroutines.delay(500)
            if (System.currentTimeMillis() - cameraDirty.get() >= 490) flushCamera()
        }
    }

    suspend fun flushCamera() {
        val c = pendingCamera ?: return
        pendingCamera = null
        cameraMutex.withLock {
            write { p ->
                p[KEY_CENTER_LAT] = c.first
                p[KEY_CENTER_LON] = c.second
                p[KEY_ZOOM] = c.third
            }
            _settings.value = _settings.value.copy(mapCenterLat = c.first, mapCenterLon = c.second, mapZoom = c.third)
        }
    }

    /** Guaranteed flush before backgrounding (§7.1). */
    suspend fun flushNow() {
        flushCamera()
    }

    suspend fun setYOverride(fileId: String, invertToXyz: Boolean) {
        val map = _settings.value.yInvertOverrides + (fileId to invertToXyz)
        write { p -> p[KEY_Y_OVERRIDES] = JSONObject(map as Map<*, *>).toString() }
        _settings.value = _settings.value.copy(yInvertOverrides = map)
    }

    suspend fun forgetFile(fileId: String) {
        val map = _settings.value.yInvertOverrides - fileId
        write { p ->
            p[KEY_Y_OVERRIDES] = JSONObject(map as Map<*, *>).toString()
            if (_settings.value.lastFileId == fileId) {
                p.remove(KEY_LAST_FILE_ID); p.remove(KEY_LAST_FILE_NAME)
                p.remove(KEY_LAST_FILE_PATH); p.remove(KEY_LAST_FILE_URI)
                p.remove(KEY_CENTER_LAT); p.remove(KEY_CENTER_LON); p.remove(KEY_ZOOM)
            }
        }
        _settings.value = _settings.value.copy(
            yInvertOverrides = map,
            lastFileId = if (_settings.value.lastFileId == fileId) null else _settings.value.lastFileId,
            lastFileName = if (_settings.value.lastFileId == fileId) null else _settings.value.lastFileName,
            lastFilePath = if (_settings.value.lastFileId == fileId) null else _settings.value.lastFilePath,
        )
    }

    /** Remember last picker folder (F12). */
    suspend fun setLastFolder(uri: String) {
        write { p -> p[KEY_LAST_FOLDER_URI] = uri }
        _settings.value = _settings.value.copy(lastFolderUri = uri)
    }

    suspend fun setTheme(mode: ThemeMode) {
        write { p -> p[KEY_THEME] = mode.name }
        _settings.value = _settings.value.copy(theme = mode)
    }

    suspend fun setCoordFormat(fmt: CoordFormatPref) {
        write { p -> p[KEY_COORD_FORMAT] = fmt.name }
        _settings.value = _settings.value.copy(coordFormat = fmt)
    }

    suspend fun setFollowDefault(v: Boolean) {
        write { p -> p[KEY_FOLLOW_DEFAULT] = v }
        _settings.value = _settings.value.copy(followDefault = v)
    }

    suspend fun setKeepScreenOn(v: Boolean) {
        write { p -> p[KEY_KEEP_SCREEN_ON] = v }
        _settings.value = _settings.value.copy(keepScreenOn = v)
    }

    /** takePersistableUriPermission for the picked source (§7.3). */
    fun persistUriPermission(context: Context, uri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Cannot persist URI permission: ${e.message}")
        }
    }

    /** Effective initial directory for ACTION_OPEN_DOCUMENT (F12, §7.3). */
    fun initialFolderUri(): Uri {
        val saved = _settings.value.lastFolderUri
        if (!saved.isNullOrBlank()) {
            val uri = runCatching { Uri.parse(saved) }.getOrNull()
            if (uri != null && DocumentsContract.isDocumentUri(context, uri)) return uri
        }
        return defaultDownloadsUri()
    }

    private fun defaultDownloadsUri(): Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents", "primary:Download"
    )

    private fun str(k: String) = stringPreferencesKey(k)
    private fun dbl(k: String) = doublePreferencesKey(k)
    private fun bool(k: String) = booleanPreferencesKey(k)
    private fun int(k: String) = intPreferencesKey(k)

    private companion object {
        const val TAG = "SettingsStore"
        val KEY_LAST_FILE_ID = stringPreferencesKey("last_file_id")
        val KEY_LAST_FILE_NAME = stringPreferencesKey("last_file_name")
        val KEY_LAST_FILE_URI = stringPreferencesKey("last_file_uri")
        val KEY_LAST_FILE_PATH = stringPreferencesKey("last_file_path")
        val KEY_LAST_FOLDER_URI = stringPreferencesKey("last_folder_uri")
        val KEY_CENTER_LAT = doublePreferencesKey("map_center_lat")
        val KEY_CENTER_LON = doublePreferencesKey("map_center_lon")
        val KEY_ZOOM = doublePreferencesKey("map_zoom")
        val KEY_Y_OVERRIDES = stringPreferencesKey("y_invert_overrides")
        val KEY_THEME = stringPreferencesKey("theme")
        val KEY_COORD_FORMAT = stringPreferencesKey("coord_format")
        val KEY_FOLLOW_DEFAULT = booleanPreferencesKey("follow_default")
        val KEY_KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val KEY_PREFS_VERSION = intPreferencesKey("prefs_version")
    }
}
