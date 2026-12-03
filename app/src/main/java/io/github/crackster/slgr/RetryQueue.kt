package io.github.crackster.slgr

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log

/**
 * Messages that could not be sent yet, on disk, oldest first. Each belongs to the address it was
 * made for: if the user enters another server, it does not get the old ones.
 */
class RetryQueue(context: Context) : AutoCloseable {
    class Entry(val id: Long, val body: String)

    private val db: SQLiteDatabase

    init {
        val file = context.getDatabasePath("queue.sqlite")
        file.parentFile?.mkdirs()
        db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS queue (id INTEGER PRIMARY KEY AUTOINCREMENT, url TEXT, body TEXT, size INTEGER)")
    }

    /** Full: the oldest messages go. Returns how many. */
    @Synchronized
    fun add(url: String, body: String): Int {
        try {
            db.insertOrThrow("queue", null, ContentValues().apply {
                put("url", url)
                put("body", body)
                put("size", body.length)
            })
            var removed = 0
            while (bytes() > MAX_BYTES) {
                val n = db.delete("queue", "id IN (SELECT id FROM queue ORDER BY id LIMIT 20)", null)
                if (n == 0) break
                removed += n
            }
            return removed
        } catch (e: SQLiteException) {   // no space left
            Log.w("SLGR", "cannot queue", e)
            return 1
        }
    }

    @Synchronized
    fun first(url: String): Entry? = safely(null) {
        db.rawQuery("SELECT id, body FROM queue WHERE url = ? ORDER BY id LIMIT 1", arrayOf(url)).use {
            if (it.moveToFirst()) Entry(it.getLong(0), it.getString(1)) else null
        }
    }

    @Synchronized
    fun remove(entry: Entry) {
        safely(0) { db.delete("queue", "id = ?", arrayOf(entry.id.toString())) }
    }

    @Synchronized
    fun clear() {
        safely(0) { db.delete("queue", null, null) }
    }

    @Synchronized
    fun count(): Long = number("SELECT COUNT(*) FROM queue")

    @Synchronized
    fun count(url: String): Long = number("SELECT COUNT(*) FROM queue WHERE url = ?", url)

    @Synchronized
    fun bytes(): Long = number("SELECT SUM(size) FROM queue")

    private fun number(sql: String, vararg args: String): Long =
        safely(0L) { db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getLong(0) else 0L } }

    /** A full or damaged disk must not stop the recording. */
    private fun <T> safely(other: T, work: () -> T): T = try {
        work()
    } catch (e: SQLiteException) {
        Log.w("SLGR", "queue", e)
        other
    }

    @Synchronized
    override fun close() = db.close()

    private companion object {
        const val MAX_BYTES = 100_000_000L
    }
}
