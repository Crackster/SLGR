package io.github.crackster.slgr

import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException

/**
 * One table of a recording (imu, gps, ...) as CSV, TSV or JSON Lines, with a buffer in front of
 * it (like fopen + setvbuf + fputs in C). The service flushes it once per second, so a crash loses
 * at most about the last second; all formats have one row per line, so only the last row can be
 * cut off. The rest of the app always uses CSV rows; the conversion happens here.
 *
 * @Synchronized = take a mutex around the function. Needed because sensor/GPS/camera
 * threads write lines while the once-per-second timer thread flushes.
 */
class DataFile(file: File, header: String, private val onLine: ((String) -> Unit)? = null) {
    private val out = BufferedWriter(FileWriter(file), 64 * 1024)
    private val extension = file.extension
    private val columns = header.split(',')
    private var closed = false
    private var headerDone = false   // onLine only gets the rows

    /** Set when the disk refuses a write; the service checks it and stops the recording. */
    @Volatile var failed = false
        private set

    init {
        if (extension != "jsonl") line(header)   // JSON Lines repeats the names in each row
        headerDone = true
    }

    /** Writes one row, given as CSV text. */
    @Synchronized
    fun line(text: String) {
        if (closed) return   // late callbacks after Stop are ignored
        try {
            out.write(when (extension) {
                "tsv" -> split(text).joinToString("\t") { it.replace('\t', ' ') }
                "jsonl" -> jsonObject(columns, split(text))
                else -> text
            })
            out.write("\n")
            if (headerDone) onLine?.invoke(text)
        } catch (e: IOException) {
            failed = true
        }
    }

    @Synchronized
    fun flush() {
        if (closed) return
        try {
            out.flush()
        } catch (e: IOException) {
            failed = true
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        try {
            out.close()
        } catch (e: IOException) {
            failed = true
        }
    }

    companion object {
        /** Value of the setting -> end of the file name. These are the formats written while recording. */
        val FORMATS = linkedMapOf("CSV" to "csv", "TSV" to "tsv", "JSON Lines" to "jsonl")

        /**
         * Excel cannot be the file that is written while recording: an .xlsx is a zip file that is
         * only readable once it is complete (a crash would lose everything), and a sheet holds at
         * most 1,048,576 rows (about 12 minutes of three sensors at 500 Hz). So this choice records
         * CSV, crash-safe as always, and makes session.xlsx from it at STOP.
         */
        const val EXCEL = "Excel (CSV + .xlsx at STOP)"

        /** The choices of the setting. */
        val CHOICES = FORMATS.keys.toList() + EXCEL

        /** The file written while recording for a choice of the setting. */
        fun extensionOf(choice: String): String = FORMATS[choice] ?: "csv"

        /** Columns that are text even if they look like a number. All others are numbers if possible. */
        private val TEXT_COLUMNS = setOf(
            "sensor_type", "values", "type", "name", "provider", "file", "bssid", "ssid", "address", "data_hex",
            "text", "time_text", "device", "quantity", "unit",
        )

        fun isText(column: String) = column in TEXT_COLUMNS

        fun numberOrNull(column: String, cell: String): Double? =
            if (isText(column)) null else cell.toDoubleOrNull()?.takeIf { it.isFinite() }

        /** Text that contains a comma or a quote must be quoted in a CSV file. */
        fun quote(text: String): String =
            if (text.none { it in ",\"\n\r" }) text
            else "\"" + text.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ') + "\""

        /** Splits one line of a CSV file; the opposite of [quote]. */
        fun split(line: String): List<String> {
            if ('"' !in line) return line.split(',')
            val cells = mutableListOf<String>()
            val cell = StringBuilder()
            var quoted = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    c == '"' && quoted && i + 1 < line.length && line[i + 1] == '"' -> { cell.append('"'); i++ }
                    c == '"' -> quoted = !quoted
                    c == ',' && !quoted -> { cells += cell.toString(); cell.clear() }
                    else -> cell.append(c)
                }
                i++
            }
            cells += cell.toString()
            return cells
        }

        /** {"t_ns": 1, "name": "x", "speed_mps": null} */
        private fun jsonObject(columns: List<String>, cells: List<String>): String =
            columns.indices.joinToString(", ", "{", "}") { i ->
                val value = when {
                    cells[i].isEmpty() -> "null"
                    numberOrNull(columns[i], cells[i]) != null -> cells[i]
                    else -> JSONObject.quote(cells[i])
                }
                "\"${columns[i]}\": $value"
            }

        /** The tables of a recording. session.csv and notes.csv are none: see InfoFile. */
        fun tables(session: File): List<File> =
            (session.listFiles { f -> f.extension in FORMATS.values && f.nameWithoutExtension !in InfoFile.NAMES }
                ?: emptyArray()).sortedBy { it.name }

        /** E.g. "gps" -> gps.csv or gps.tsv or gps.jsonl, null if there is none. */
        fun find(session: File, name: String): File? =
            FORMATS.values.map { File(session, "$name.$it") }.firstOrNull { it.exists() }

        /** Calls [onHeader] once, then [onRow] with the time and the cells of each row. [onBytes] gets the length read. */
        fun read(
            file: File,
            onBytes: (Int) -> Unit = {},
            onHeader: (List<String>) -> Unit = {},
            onRow: (Long, List<String>) -> Unit,
        ) {
            file.bufferedReader().use { reader ->
                var header = emptyList<String>()
                var timeColumn = -1
                while (true) {
                    val line = reader.readLine() ?: break
                    onBytes(line.length + 1)
                    val json = if (file.extension == "jsonl") parse(line) ?: continue else null   // half a row, after a crash
                    val cells = when {
                        json != null -> json.keys().asSequence().map { if (json.isNull(it)) "" else json.get(it).toString() }.toList()
                        file.extension == "tsv" -> line.split('\t')
                        else -> split(line)
                    }
                    if (header.isEmpty()) {
                        header = json?.keys()?.asSequence()?.toList() ?: cells
                        timeColumn = header.indexOf("t_ns")
                        if (timeColumn < 0) return   // half a header, after a crash
                        onHeader(header)
                        if (json == null) continue   // the line was the header
                    }
                    if (cells.size != header.size) continue   // half a row, after a crash
                    onRow(cells[timeColumn].toLongOrNull() ?: continue, cells)
                }
            }
        }

        private fun parse(line: String): JSONObject? = try {
            JSONObject(line)
        } catch (e: JSONException) {
            null
        }
    }
}
