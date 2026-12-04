package io.github.crackster.slgr

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.util.PriorityQueue

/**
 * Reads one table of a SensorDb in time order, a block at a time, so even long rides need little
 * memory. Columns as in SensorDb. Values are Long, Double, String or null.
 */
class SortedTable(private val db: SQLiteDatabase, val name: String) {
    val columns: List<String> = db.rawQuery("SELECT * FROM \"$name\" LIMIT 0", null).use { it.columnNames.toList() }
    private val block = ArrayDeque<Array<Any?>>()
    private var lastTime = Long.MIN_VALUE
    private var lastId = Long.MIN_VALUE
    private var atEnd = false

    /** The next row, null at the end. */
    fun next(): Array<Any?>? {
        if (block.isEmpty() && !atEnd) load()
        return block.removeFirstOrNull()
    }

    private fun load() {
        // Row values (SQLite 3.15; Android 10 has 3.22) let SQLite jump to the place in the time index.
        // The same with OR made it read the index from the start for each block: minutes for long rides.
        val sql = "SELECT rowid, * FROM \"$name\" WHERE (time, rowid) > (?, ?) ORDER BY time, rowid LIMIT $BLOCK"
        db.rawQuery(sql, arrayOf("$lastTime", "$lastId")).use { c ->
            while (c.moveToNext()) {
                lastId = c.getLong(0)
                lastTime = c.getLong(1)
                block += Array(columns.size) { value(c, it + 1) }
            }
            if (c.count < BLOCK) atEnd = true
        }
    }

    private fun value(c: Cursor, i: Int): Any? = when (c.getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
        else -> c.getString(i)
    }

    companion object {
        private const val BLOCK = 2000

        /** All rows of all [tables] together, in time order. */
        fun merge(tables: List<SortedTable>, onRow: (SortedTable, Array<Any?>) -> Unit) {
            class Head(val table: SortedTable, val row: Array<Any?>)
            val heads = PriorityQueue<Head>(compareBy { it.row[0] as Long })   // column 0 = time
            for (t in tables) t.next()?.let { heads += Head(t, it) }
            while (true) {
                val head = heads.poll() ?: return
                onRow(head.table, head.row)
                head.table.next()?.let { heads += Head(head.table, it) }
            }
        }
    }
}
