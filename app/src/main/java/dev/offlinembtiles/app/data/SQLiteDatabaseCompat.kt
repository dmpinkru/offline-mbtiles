package dev.offlinembtiles.app.data

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * Thin wrapper around [android.database.sqlite] opening files strictly read-only
 * (SPEC §4.1, §8). Wrapped so the rest of the data layer stays unit-testable and
 * the open flags are centralized in one place.
 */
class SQLiteDatabaseCompat private constructor(private val db: SQLiteDatabase) : AutoCloseable {

    fun rawQuery(sql: String, selectionArgs: Array<String>?): Cursor =
        db.rawQuery(sql, selectionArgs)

    override fun close() = db.close()

    companion object {
        fun openReadOnly(file: File): SQLiteDatabaseCompat {
            // NO_LOCALIZED_COLLATORS | OPEN_READONLY — never write to user files.
            val db = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            return SQLiteDatabaseCompat(db)
        }
    }
}
