package dev.offlinembtiles.app.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Progress snapshot for SAF import (F1, N4). */
sealed interface ImportState {
    data object Idle : ImportState
    data class Checking(val requiredBytes: Long, val freeBytes: Long) : ImportState
    /** bytes copied / total (total may be -1 when unknown), 0..100 percent or -1. */
    data class Running(val copied: Long, val total: Long, val percent: Int) : ImportState
    data class Done(val entry: MbtilesFileEntry) : ImportState
    data class Error(val reason: ImportFailure) : ImportState

    enum class ImportFailure { NOT_ENOUGH_SPACE, CANCELLED, IO, SOURCE_UNREADABLE }
}

/**
 * Imports MBTiles via SAF into app-internal storage `filesDir/mbtiles/` with progress,
 * cancellation and free-space check ≥ size × 1.1 (SPEC F1, N4, §13).
 */
class MbtilesImporter(
    private val context: Context,
    private val prefs: SettingsStore,
) {
    private val dir: File get() = File(context.filesDir, "mbtiles").apply { mkdirs() }
    private val mutex = Mutex()

    private val _state = MutableStateFlow<ImportState>(ImportState.Idle)
    val state: StateFlow<ImportState> = _state

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
        val s = _state.value
        if (s is ImportState.Running) {
            _state.value = ImportState.Error(ImportState.ImportFailure.CANCELLED)
        }
    }

    /** Stable file id: hash(path + size + mtime) per SPEC §7.2. */
    suspend fun import(
        uri: Uri,
        persistPermission: Boolean = true,
        sourceName: String? = null,
    ): Result<MbtilesFileEntry> = mutex.withLock {
        cancelled = false
        try {
            val doc = DocumentFile.fromSingleUri(context, uri)
            val name = sourceName ?: doc?.name ?: "map.mbtiles"
            val size = doc?.length() ?: -1L

            // Free space check before copying (N4): require size * 1.1
            if (size > 0) {
                val required = (size * 1.1).toLong()
                val free = dir.usableSpace
                _state.value = ImportState.Checking(required, free)
                if (free < required) {
                    _state.value = ImportState.Error(ImportState.ImportFailure.NOT_ENOUGH_SPACE)
                    return@withLock Result.failure(NotEnoughSpaceException())
                }
            }

            val tmp = File(dir, ".import_${System.currentTimeMillis()}.tmp")
            try {
                val input = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)
                } ?: throw SourceUnreadableException()
                val total = if (size > 0) size else -1L
                _state.value = ImportState.Running(0, total, 0)
                withContext(Dispatchers.IO) {
                    input.use { src ->
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(1 shl 20) // ≥ 1 MiB stream buffer (§8)
                            var copied = 0L
                            var lastPublish = 0L
                            while (true) {
                                if (cancelled) throw CancelledException()
                                coroutineContext.ensureActive()
                                val n = src.read(buffer)
                                if (n <= 0) break
                                output.write(buffer, 0, n)
                                copied += n
                                val now = System.currentTimeMillis()
                                if (now - lastPublish > 250) {
                                    lastPublish = now
                                    val pct =
                                        if (total > 0) ((copied * 100) / total).toInt().coerceIn(0, 100) else -1
                                    _state.value = ImportState.Running(copied, total, pct)
                                }
                            }
                        }
                    }
                }
            } catch (e: CancelledException) {
                tmp.delete()
                _state.value = ImportState.Error(ImportState.ImportFailure.CANCELLED)
                return@withLock Result.failure(e)
            } catch (e: Exception) {
                tmp.delete()
                _state.value = ImportState.Error(ImportState.ImportFailure.IO)
                return@withLock Result.failure(e)
            }

            // Final name: sanitize + dedupe
            val safeName = name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
            var target = File(dir, safeName)
            var i = 1
            while (target.exists()) target = File(dir, "${safeName.substringBeforeLast('.')}_$i.mbtiles").also { i++ }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }

            if (persistPermission) {
                runCatching { prefs.persistUriPermission(context, uri) }
            }

            val entry = MbtilesFileEntry(
                id = fileIdFor(target),
                displayName = target.name,
                internalPath = target.absolutePath,
                sizeBytes = target.length(),
                importedAtMillis = System.currentTimeMillis(),
                info = null
            )
            _state.value = ImportState.Done(entry)
            Result.success(entry)
        } catch (e: SourceUnreadableException) {
            _state.value = ImportState.Error(ImportState.ImportFailure.SOURCE_UNREADABLE)
            Result.failure(e)
        } catch (e: NotEnoughSpaceException) {
            Result.failure(e)
        } catch (e: Exception) {
            _state.value = ImportState.Error(ImportState.ImportFailure.IO)
            Result.failure(e)
        } finally {
            // leave terminal state visible; reset to Idle after new import starts
        }
    }

    fun resetState() {
        _state.value = ImportState.Idle
    }

    /** List imported files from disk, merging cached metadata from settings (F2). */
    suspend fun listFiles(): List<MbtilesFileEntry> = withContext(Dispatchers.IO) {
        dir.listFiles { f -> f.isFile && f.length() > 0 }
            ?.filter { it.name.endsWith(".mbtiles", true) || it.name.contains('.') }
            ?.map { f ->
                MbtilesFileEntry(
                    id = fileIdFor(f),
                    displayName = f.name,
                    internalPath = f.absolutePath,
                    sizeBytes = f.length(),
                    importedAtMillis = f.lastModified(),
                    info = null
                )
            }
            ?.sortedByDescending { it.importedAtMillis }
            ?: emptyList()
    }

    suspend fun delete(entry: MbtilesFileEntry): Boolean = withContext(Dispatchers.IO) {
        val ok = File(entry.internalPath).delete()
        if (ok) prefs.forgetFile(entry.id)
        ok
    }

    /**
     * Resolve a persisted SAF URI's parent folder document URI to remember the last-used
     * folder (F12, §7.3). Falls back to current/default value for opaque ids.
     */
    suspend fun rememberFolderFor(uri: Uri) {
        val folder = lastFolderFromDocument(context, uri)
        if (folder != null) prefs.setLastFolder(folder.toString())
    }

    class NotEnoughSpaceException : Exception("not_enough_space")
    class CancelledException : Exception("cancelled")
    class SourceUnreadableException : Exception("source_unreadable")
}

/**
 * Compute the parent folder document URI from a document URI:
 * `content://auth/document/primary%3ADownload%2Fx.mbtiles` → `.../document/primary%3ADownload`.
 * Returns null for non-documents URIs or opaque tree ids.
 */
fun lastFolderFromDocument(context: Context, uri: Uri): Uri? {
    if (!DocumentsContract.isDocumentUri(context, uri)) return null
    val docId = try { DocumentsContract.getDocumentId(uri) } catch (_: Exception) { return null }
    val slash = docId.lastIndexOf('/')
    if (slash <= 0) return null
    val parentId = docId.substring(0, slash)
    // Only reconstruct for hierarchical ids ("primary:Download/x"); opaque ids skipped.
    if (!parentId.contains(':')) return null
    return try {
        DocumentsContract.buildDocumentUri(uri.authority, parentId)
    } catch (_: Exception) {
        null
    }
}

fun fileIdFor(file: File): String {
    val src = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
    val digest = MessageDigest.getInstance("SHA-256").digest(src.toByteArray())
    return digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
}
