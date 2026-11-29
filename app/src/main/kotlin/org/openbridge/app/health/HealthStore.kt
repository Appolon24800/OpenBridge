package org.openbridge.app.health

import android.annotation.SuppressLint
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable

/**
 * Remembers what OpenBridge wrote into Health Connect, by the id of the watch's row.
 *
 * The watch sends its rows again after a reset and whenever a run starts from a last sync time of 0. A
 * row whose `datauuid` and `update_time` are known was written; one whose `update_time` changed replaces
 * what was written; a deletion removes it. Each record is kept as `<record type>:<id>`, the id Health
 * Connect returned, which is what a deletion by id needs.
 *
 * The `meta` table keeps the last sync time of the watch ([HealthImport.LAST_SYNC]) and, under
 * [COUNTER] and a record type, the number of records of that type OpenBridge has in Health Connect.
 *
 * One SQLite file in the app's folder. All methods are synchronous and safe from any thread: the
 * database serializes them.
 */
class HealthStore(context: Context) : Closeable {
    class Written(val updateTime: Long, val records: List<String>)

    private val db: SQLiteDatabase = context.openOrCreateDatabase(FILE, Context.MODE_PRIVATE, null).also { db ->
        db.execSQL("CREATE TABLE IF NOT EXISTS written (datauuid TEXT PRIMARY KEY, update_time INTEGER NOT NULL, records TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }

    fun written(dataUuid: String): Written? = db.rawQuery("SELECT update_time, records FROM written WHERE datauuid = ?", arrayOf(dataUuid)).use { cursor ->
        if (!cursor.moveToFirst()) return null
        Written(cursor.getLong(0), recordsOf(cursor.getString(1)))
    }

    fun put(dataUuid: String, updateTime: Long, records: List<String>) {
        db.execSQL(
            "INSERT OR REPLACE INTO written (datauuid, update_time, records) VALUES (?, ?, ?)",
            arrayOf<Any>(dataUuid, updateTime, records.joinToString("\n")),
        )
    }

    fun remove(dataUuid: String) {
        db.delete("written", "datauuid = ?", arrayOf(dataUuid))
    }

    /** The rows whose records are in Health Connect. */
    fun writtenCount(): Int = db.rawQuery("SELECT COUNT(*) FROM written WHERE records <> ''", null).use { it.moveToFirst(); it.getInt(0) }

    fun get(key: String): String? = db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }

    fun put(key: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)", arrayOf<Any>(key, value))
    }

    /** Adds [n] to a counter kept in the store. A counter never goes below zero. Returns the new value. */
    /** Adds [n] to a counter kept in the store. A counter never goes below zero. Returns the new value. */
    @SuppressLint("UseKtx") // sqlite-ktx is not a dependency of the app
    fun add(key: String, n: Long): Long {
        db.beginTransaction()
        try {
            val value = ((get(key)?.toLongOrNull() ?: 0L) + n).coerceAtLeast(0L)
            put(key, value.toString())
            db.setTransactionSuccessful()
            return value
        } finally {
            db.endTransaction()
        }
    }

    /** Every counter, by record type, without the [COUNTER] prefix. */
    fun counters(): Map<String, Int> = db.rawQuery("SELECT key, value FROM meta WHERE key LIKE ?", arrayOf("$COUNTER%")).use { cursor ->
        buildMap {
            while (cursor.moveToNext()) put(cursor.getString(0).removePrefix(COUNTER), cursor.getString(1).toIntOrNull() ?: 0)
        }
    }

    /** Forgets every row and counter. The last sync time stays. */
    fun clear() {
        db.delete("written", null, null)
        db.delete("meta", "key LIKE ?", arrayOf("$COUNTER%"))
    }

    override fun close() = db.close()

    private fun recordsOf(text: String): List<String> = if (text.isEmpty()) emptyList() else text.lines()

    companion object {
        const val FILE = "health_store.db"

        /** Before a record type: the number of its records OpenBridge has in Health Connect. */
        const val COUNTER = "counter:"
    }
}
