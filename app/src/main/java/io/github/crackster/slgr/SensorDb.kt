package io.github.crackster.slgr

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * An SQLite file with one table per sensor. Columns: time (UTC, ns since 1970), seconds_elapsed
 * (since START), t_ns (since boot), then the values of the sensor.
 */
class SensorDb(private val file: File, private val clock: SessionClock) : Closeable {

    private class Table(val keys: List<String>, val insert: SQLiteStatement)

    val db: SQLiteDatabase = run {
        file.createNewFile()   // SQLite itself would make a file that a PC may not read (adb pull)
        SQLiteDatabase.openOrCreateDatabase(file, null)
    }
    private val tables = LinkedHashMap<String, Table>()
    val names: Set<String> get() = tables.keys

    /** Many rows in one transaction are hundreds of times faster than one by one. */
    fun transaction(work: () -> Unit) {
        db.beginTransaction()
        try {
            work()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** One row of a table of the recording. [source] = its name without the ending. */
    fun add(source: String, header: List<String>, t: Long, cells: List<String>) {
        val row = Schema.split(source, header, cells)
        val table = tables.getOrPut(row.sensor) { create(row.sensor, row.keys) }
        val extra = clock.cells(t)
        val insert = table.insert
        insert.clearBindings()   // columns that this row does not have stay NULL
        insert.bindLong(1, clock.timeNs(t))
        insert.bindDouble(2, clock.seconds(t))
        insert.bindLong(3, t)
        val first = 4
        if (clock.hasText) insert.bindString(first, extra[1])
        val shift = if (clock.hasText) first + 1 else first
        for (i in 0 until minOf(row.cells.size, table.keys.size)) {
            val cell = row.cells[i]
            val whole = cell.toLongOrNull()
            val number = DataFile.numberOrNull(row.keys[i], cell)
            when {
                cell.isEmpty() -> {}
                number == null -> insert.bindString(shift + i, cell)
                whole != null -> insert.bindLong(shift + i, whole)
                else -> insert.bindDouble(shift + i, number)
            }
        }
        insert.executeInsert()
    }

    private fun create(name: String, keys: List<String>): Table {
        val columns = listOf("time INTEGER", "seconds_elapsed REAL", "t_ns INTEGER") +
            (if (clock.hasText) listOf("time_text TEXT") else emptyList()) + keys.map { "\"$it\"" }
        db.execSQL("CREATE TABLE \"$name\" (" + columns.joinToString() + ")")
        return Table(keys, db.compileStatement("INSERT INTO \"$name\" VALUES (" + columns.joinToString { "?" } + ")"))
    }

    /** Fast search by time. */
    fun index() {
        for (name in names) db.execSQL("CREATE INDEX IF NOT EXISTS \"${name}_time\" ON \"$name\" (time)")
    }

    override fun close() {
        db.close()
        File(file.path + "-journal").delete()   // empty helper file of SQLite
    }
}

/**
 * Optional copy of the recording as session.sqlite while it runs. Rows wait in a queue and are written
 * once per second on a thread of its own, so this never slows down the sensors.
 */
class LiveSqlite(file: File, clock: SessionClock) {
    private class Row(val source: String, val header: List<String>, val text: String)

    private val queue = ConcurrentLinkedQueue<Row>()
    private val sensorDb = SensorDb(file, clock)
    @Volatile private var running = true
    @Volatile var failed = false
        private set

    private val thread = Thread({
        while (running) {
            Thread.sleep(1000)
            write()
        }
    }, "sqlite").apply { start() }

    fun add(source: String, header: List<String>, text: String) {
        if (!failed) queue += Row(source, header, text)
    }

    private fun write() {
        try {
            sensorDb.transaction {
                while (true) {
                    val row = queue.poll() ?: break
                    val cells = DataFile.split(row.text)
                    val t = cells.getOrNull(row.header.indexOf("t_ns"))?.toLongOrNull()
                    if (t != null && cells.size == row.header.size) sensorDb.add(row.source, row.header, t, cells)
                }
            }
        } catch (e: Exception) {   // the CSV files are complete without it
            android.util.Log.e("SLGR", "session.sqlite failed", e)
            failed = true
            queue.clear()
        }
    }

    /** Blocks until everything is written. */
    fun finish() {
        running = false
        thread.join()
        write()
        try {
            if (!failed) sensorDb.index()
        } catch (e: Exception) {
            failed = true
        }
        sensorDb.close()
    }
}
