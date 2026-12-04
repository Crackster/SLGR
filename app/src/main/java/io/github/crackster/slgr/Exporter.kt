package io.github.crackster.slgr

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes the tables of one recording in another file format. The recording itself is not
 * changed. Runs on a background thread. [progress] gets the number of bytes read since the last
 * call; it may throw to cancel.
 */
class Exporter(private val context: Context, private val session: File, private val progress: (Int) -> Unit) {

    companion object {
        const val ZIP_CSV = "Zipped CSV (one file per sensor)"
        const val COMBINED = "Combined CSV"
        const val JSON = "JSON (one list, sorted by time)"
        const val JSON_TABLES = "JSON (one list per table)"
        const val SQLITE = "SQLite"
        const val EXCEL = "Excel"
        const val KML = "KML (track for maps)"
        const val GPX = "GPX (track for GPS apps)"
        const val GEOJSON = "GeoJSON (track for GIS)"

        /** Format -> end of the file name */
        val FORMATS = linkedMapOf(
            ZIP_CSV to "_csv.zip", COMBINED to "_combined.csv", JSON to ".json", JSON_TABLES to "_tables.json",
            SQLITE to ".sqlite", EXCEL to ".xlsx", KML to ".kml", GPX to ".gpx", GEOJSON to ".geojson",
        )

        /** Columns of which the combined CSV keeps the first value of a row, not the average. */
        private val KEEP_FIRST = setOf("frame_index", "first_sample", "utc_ms", "bearing")

        /** Sensors whose values may be mixed. All others keep the last value when interpolating. */
        private val LINEAR = setOf(
            "accel", "linear_accel", "gyro", "gravity", "magnetic_field", "accelerometer_uncalibrated",
            "gyroscope_uncalibrated", "magnetic_field_uncalibrated", "pressure", "relative_altitude", "location",
        )
        const val INTERPOLATE = "Linear interpolation"
        /** They have many devices at the same time. */
        private val NOT_COMBINED = setOf("wifi", "bluetooth", "ble")
        private const val MAX_GAP_NS = 5_000_000_000L   // longer gaps stay empty

        private const val EXCEL_MAX_ROWS = 1_000_000
        private const val MAX_CELLS = 6_000_000   // of 8 bytes; must fit into the memory of the app
    }

    private val info = InfoFile.read(session, "session")
    private val startNs = info.optLong("start_elapsed_ns")

    private val clock = SessionClock.of(info, when (Settings.exportTime.get(context)) {
        "Local" -> ZoneId.systemDefault()
        "UTC" -> ZoneId.of("UTC")
        else -> null
    })

    fun write(format: String, file: File) = when (format) {
        ZIP_CSV -> zipCsv(file)
        COMBINED -> combined(file)
        JSON -> sortedJson(file)
        JSON_TABLES -> json(file)
        SQLITE -> sqlite(file)
        EXCEL -> excel(file)
        GPX -> gpx(file)
        GEOJSON -> geoJson(file)
        else -> kml(file)
    }

    // ------------------------------------------------------------- reading

    private fun tables(): List<File> = DataFile.tables(session)

    /** Calls [onRow] with the time and the cells of each row, and [onHeader] before. */
    private fun read(file: File, onHeader: (List<String>) -> Unit, onRow: (Long, List<String>) -> Unit) =
        DataFile.read(file, progress, onHeader, onRow)

    /** The columns that are added in front, see SessionClock. */
    private val extraHeader = clock.header

    private fun extraCells(t: Long): List<String> = clock.cells(t)

    /** All rows, sorted by time and with a table per sensor, in a temporary database. */
    private fun withSorted(near: File, work: (SensorDb) -> Unit) {
        val file = File(near.path + ".tmp")
        try {
            SensorDb(file, clock).use { db ->
                fill(db)
                work(db)
            }
        } finally {
            file.delete()
        }
    }

    private fun fill(db: SensorDb) {
        db.transaction {
            for (table in tables()) {
                var header = emptyList<String>()
                read(table, { header = it }) { t, cells -> db.add(table.nameWithoutExtension, header, t, cells) }
            }
        }
        db.index()
    }

    private fun numberOrNull(column: String, cell: String): Double? = DataFile.numberOrNull(column, cell)

    // ------------------------------------------------------------- formats

    /** One object with a list of rows per file: {"imu": [{"t_ns": 1, ...}, ...], ...} */
    private fun json(file: File) {
        file.bufferedWriter().use { out ->
            out.write("{\n\"session\": $info")
            for (table in tables()) {
                var header = emptyList<String>()
                var first = true
                out.write(",\n\"${table.nameWithoutExtension}\": [")
                read(table, { header = extraHeader + it }) { t, cells ->
                    out.write(if (first) "\n{" else ",\n{")
                    first = false
                    (extraCells(t) + cells).forEachIndexed { i, cell ->
                        if (i > 0) out.write(", ")
                        val value = when {
                            numberOrNull(header[i], cell) != null -> cell
                            cell.isEmpty() && !DataFile.isText(header[i]) -> "null"   // a number that was not measured
                            else -> JSONObject.quote(cell)
                        }
                        out.write("\"${header[i]}\": $value")
                    }
                    out.write("}")
                }
                out.write("\n]")
            }
            out.write("\n}\n")
        }
    }

    /** One object per reading: [{"sensor": "accel", "time": 1, "seconds_elapsed": 0.1, "t_ns": 1, "x": 1}, ...] */
    private fun sortedJson(file: File) = withSorted(file) { db ->
        file.bufferedWriter().use { out ->
            out.write("[")
            var first = true
            SortedTable.merge(db.names.map { SortedTable(db.db, it) }) { table, row ->
                progress(0)
                out.write(if (first) "\n{" else ",\n{")
                first = false
                out.write("\"sensor\": ${JSONObject.quote(table.name)}")
                table.columns.forEachIndexed { i, column ->
                    out.write(", \"$column\": " + when (val v = row[i]) {
                        null -> "null"
                        is String -> JSONObject.quote(v)
                        is Double -> if (v.isFinite()) v.toString() else "null"
                        else -> v.toString()
                    })
                }
                out.write("}")
            }
            out.write("\n]\n")
        }
    }

    /** One CSV file per sensor, what was recorded with, the markers, and video, photos and sound. */
    private fun zipCsv(file: File) = withSorted(file) { db ->
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            val out = zip.bufferedWriter()
            for (name in db.names) {
                zip.putNextEntry(ZipEntry(if (name == "annotation") "Annotations.csv" else "${Schema.fileName(name)}.csv"))
                val table = SortedTable(db.db, name)
                out.write(table.columns.joinToString(",") + "\n")
                while (true) {
                    val row = table.next() ?: break
                    progress(0)
                    out.write(row.joinToString(",") { v -> if (v is String) DataFile.quote(v) else v?.toString() ?: "" } + "\n")
                }
                out.flush()
                zip.closeEntry()
            }
            if ("annotation" !in db.names) {
                zip.putNextEntry(ZipEntry("Annotations.csv"))
                out.write("time,seconds_elapsed,t_ns,text\n")
                out.flush()
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("Metadata.csv"))
            val meta = metadata()
            out.write(meta.keys.joinToString(",") + "\n" + meta.values.joinToString(",") { DataFile.quote(it) } + "\n")
            out.flush()
            zip.closeEntry()
            zip.setLevel(0)   // these are compressed already
            for (media in session.walkTopDown().filter { it.isFile && it.extension in SessionShare.MEDIA }) {
                zip.putNextEntry(ZipEntry(media.relativeTo(session).invariantSeparatorsPath))
                media.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        progress(0)
                        zip.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }
    }

    /** What the recording was made with. */
    private fun metadata(): Map<String, String> {
        val sensors = info.optJSONObject("sensors") ?: JSONObject()
        val used = sensors.keys().asSequence().filter { sensors.getJSONObject(it).optLong("samples") > 0 }.toList()
        val ntp = info.optJSONObject("ntp")
        val notes = Notes.load(session)
        return linkedMapOf(
            "session" to info.optString("session"),
            "name" to notes.name,
            "tags" to notes.tags,
            "device_manufacturer" to info.optString("device_manufacturer"),
            "device_model" to info.optString("device_model"),
            "os" to "Android",
            "os_version" to info.optString("android_version"),
            "app_version" to info.optString("app_version"),
            "start_time" to clock.timeNs(startNs).toString(),
            "start_t_ns" to startNs.toString(),
            "timezone_of_export" to ZoneId.systemDefault().id,
            "sensors" to used.joinToString("|"),
            "requested_rates" to used.joinToString("|") { sensors.getJSONObject(it).optString("requested_rate") },
            "measured_rates_hz" to used.joinToString("|") { "%.2f".format(Locale.US, sensors.getJSONObject(it).optDouble("measured_rate_hz")) },
            "dropped_samples" to info.optString("dropped_samples"),
            "clock" to if (ntp == null) "phone" else "ntp",
            "ntp_server" to (ntp?.optString("server") ?: ""),
            "ntp_offset_ns" to (ntp?.optString("phone_clock_error_ns") ?: ""),
            "ntp_round_trip_ns" to (ntp?.optString("round_trip_ns") ?: ""),
        )
    }

    /** One table per sensor with an index on the time, and the table metadata. */
    private fun sqlite(file: File) {
        SensorDb(file, clock).use { db ->
            fill(db)
            db.db.execSQL("CREATE TABLE metadata (key TEXT, value TEXT)")
            for ((key, value) in metadata()) db.db.execSQL("INSERT INTO metadata VALUES (?, ?)", arrayOf(key, value))
        }
    }

    /** One sheet per file. An xlsx file is a zip file full of XML. */
    private fun excel(file: File) {
        val sheets = mutableListOf<String>()
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            val out = zip.bufferedWriter()
            fun part(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                out.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n$text")
                out.flush()
                zip.closeEntry()
            }

            fun row(columns: List<String>, cells: List<String>) {
                out.write("<row>")
                cells.forEachIndexed { i, cell ->
                    // Excel only keeps 15 digits, so nanoseconds stay text.
                    val isNumber = columns[i] != "t_ns" && columns[i] != "time" && numberOrNull(columns[i], cell) != null
                    if (isNumber) out.write("<c><v>$cell</v></c>")
                    else out.write("<c t=\"inlineStr\"><is><t>${xml(cell)}</t></is></c>")
                }
                out.write("</row>\n")
            }

            val main = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            fun beginSheet(name: String, header: List<String>) {
                sheets += name
                zip.putNextEntry(ZipEntry("xl/worksheets/sheet${sheets.size}.xml"))
                out.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<worksheet xmlns=\"$main\"><sheetData>\n")
                row(header.map { "name" }, header)   // "name" = write as text
            }

            fun endSheet() {
                out.write("</sheetData></worksheet>")
                out.flush()
                zip.closeEntry()
            }

            for (table in tables()) {
                var header = emptyList<String>()   // stays empty if the file is empty
                var rows = 0
                var part = 1
                read(table, {
                    header = extraHeader + it
                    beginSheet(table.nameWithoutExtension, header)
                }) { t, cells ->
                    if (rows == EXCEL_MAX_ROWS) {   // a sheet cannot hold more
                        endSheet()
                        part++
                        rows = 0
                        beginSheet("${table.nameWithoutExtension}_$part", header)
                    }
                    row(header, extraCells(t) + cells)
                    rows++
                }
                if (header.isNotEmpty()) endSheet()
            }

            val relations = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            val packageRel = "http://schemas.openxmlformats.org/package/2006/relationships"
            val type = "application/vnd.openxmlformats-officedocument.spreadsheetml"
            part("xl/workbook.xml", "<workbook xmlns=\"$main\" xmlns:r=\"$relations\"><sheets>" +
                sheets.mapIndexed { i, s -> "<sheet name=\"$s\" sheetId=\"${i + 1}\" r:id=\"rId${i + 1}\"/>" }.joinToString("") +
                "</sheets></workbook>")
            part("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"$packageRel\">" +
                sheets.indices.joinToString("") {
                    "<Relationship Id=\"rId${it + 1}\" Type=\"$relations/worksheet\" Target=\"worksheets/sheet${it + 1}.xml\"/>"
                } + "</Relationships>")
            part("_rels/.rels", "<Relationships xmlns=\"$packageRel\"><Relationship Id=\"rId1\" " +
                "Type=\"$relations/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>")
            part("[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                "<Override PartName=\"/xl/workbook.xml\" ContentType=\"$type.sheet.main+xml\"/>" +
                sheets.indices.joinToString("") {
                    "<Override PartName=\"/xl/worksheets/sheet${it + 1}.xml\" ContentType=\"$type.worksheet+xml\"/>"
                } + "</Types>")
        }
    }

    private fun xml(text: String) = text.filter { it >= ' ' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** 2026-01-02T15:30:00.123Z, the only time format of KML */
    private fun utc(t: Long): String = Instant.ofEpochMilli(Math.floorDiv(clock.timeNs(t), 1_000_000L)).toString()

    /** One GPS fix; [alt] may be empty. Text as in gps.csv, so nothing is rounded. */
    private class Fix(val t: Long, val lat: String, val lon: String, val alt: String)

    /**
     * "5.0E-4" -> "0.00050". Near the equator and Greenwich, gps.csv of older versions has such numbers;
     * GPX allows no exponent (xsd:decimal), and many KML readers do not expect one either.
     */
    private fun decimal(text: String): String =
        if ('E' in text || 'e' in text) text.toBigDecimalOrNull()?.toPlainString() ?: text else text

    private fun track(): List<Fix> {
        val track = mutableListOf<Fix>()
        var header = emptyList<String>()
        DataFile.find(session, "gps")?.let { gps -> read(gps, { header = it }) { t, cells ->
            val lat = cells[header.indexOf("lat")]
            if (lat.isNotEmpty()) track += Fix(t, decimal(lat), decimal(cells[header.indexOf("lon")]), decimal(cells[header.indexOf("alt")]))
        } }
        if (track.isEmpty()) throw IOException("this recording has no positions")
        return track
    }

    /** The markers (not pause and resume), each at the fix closest in time. */
    private fun markers(track: List<Fix>, onMarker: (Long, String, Fix) -> Unit) {
        DataFile.find(session, "events")?.let { events -> read(events, {}) { t, cells ->
            if (cells[1] == "pause" || cells[1] == "resume") return@read
            onMarker(t, cells[1], track.minByOrNull { kotlin.math.abs(it.t - t) }!!)
        } }
    }

    /** The GPS track and the markers, for Google Earth and other maps. */
    private fun kml(file: File) {
        val track = track()
        fun coordinates(f: Fix) = "${f.lon},${f.lat},${f.alt.ifEmpty { "0" }}"
        file.bufferedWriter().use { out: Writer ->
            out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document>\n")
            out.write("<name>${xml(session.name)}</name>\n<Placemark><name>Track</name><LineString><coordinates>\n")
            for (f in track) out.write(coordinates(f) + "\n")
            out.write("</coordinates></LineString><TimeSpan><begin>${utc(track.first().t)}</begin>" +
                "<end>${utc(track.last().t)}</end></TimeSpan></Placemark>\n")
            markers(track) { t, label, at ->
                out.write("<Placemark><name>${xml(label)}</name><TimeStamp><when>${utc(t)}</when></TimeStamp>" +
                    "<Point><coordinates>${coordinates(at)}</coordinates></Point></Placemark>\n")
            }
            out.write("</Document></kml>\n")
        }
    }

    /** GPX 1.1: the markers as waypoints, then the track with height and time of every fix. */
    private fun gpx(file: File) {
        val track = track()
        file.bufferedWriter().use { out: Writer ->
            out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"SLGR\" " +
                "xmlns=\"http://www.topografix.com/GPX/1/1\">\n<metadata><name>${xml(session.name)}</name>" +
                "<time>${utc(track.first().t)}</time></metadata>\n")
            fun point(tag: String, f: Fix, t: Long, name: String?) {
                out.write("<$tag lat=\"${f.lat}\" lon=\"${f.lon}\">")
                if (f.alt.isNotEmpty()) out.write("<ele>${f.alt}</ele>")
                out.write("<time>${utc(t)}</time>")
                if (name != null) out.write("<name>${xml(name)}</name>")
                out.write("</$tag>\n")
            }
            markers(track) { t, label, at -> point("wpt", at, t, label) }   // GPX wants them before the track
            out.write("<trk><name>Track</name><trkseg>\n")
            for (f in track) point("trkpt", f, f.t, null)
            out.write("</trkseg></trk>\n</gpx>\n")
        }
    }

    /** GeoJSON (RFC 7946): the track as a LineString, each marker as a Point; times in UTC. */
    private fun geoJson(file: File) {
        val track = track()
        fun coordinates(f: Fix) = "[${f.lon},${f.lat}" + (if (f.alt.isEmpty()) "]" else ",${f.alt}]")
        file.bufferedWriter().use { out: Writer ->
            out.write("{\"type\":\"FeatureCollection\",\"features\":[\n")
            out.write("{\"type\":\"Feature\",\"properties\":{\"name\":${JSONObject.quote(session.name)}," +
                "\"start\":\"${utc(track.first().t)}\",\"end\":\"${utc(track.last().t)}\"},")
            out.write("\"geometry\":{\"type\":\"LineString\",\"coordinates\":[\n")
            track.forEachIndexed { i, f -> out.write((if (i > 0) ",\n" else "") + coordinates(f)) }
            out.write("]}}")
            markers(track) { t, label, at ->
                out.write(",\n{\"type\":\"Feature\",\"properties\":{\"label\":${JSONObject.quote(label)}," +
                    "\"time\":\"${utc(t)}\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":${coordinates(at)}}}")
            }
            out.write("\n]}\n")
        }
    }

    // ------------------------------------------------------- combined CSV

    /** One column of the combined CSV. Samples must come in time order. */
    private inner class Column(rows: Int, private val keepFirst: Boolean) {
        val numbers = DoubleArray(rows) { Double.NaN }   // NaN = empty
        private val bucket = mutableListOf<Double>()     // the samples of the current row
        private var row = -1

        fun add(r: Int, value: Double) {
            if (r != row) finishRow()
            row = r
            bucket += value
        }

        fun finishRow() {
            if (bucket.isEmpty()) return
            numbers[row] = when {
                keepFirst -> bucket.first()
                many == "Maximum" -> bucket.max()
                many == "Minimum" -> bucket.min()
                many == "Median" -> bucket.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
                else -> bucket.average()
            }
            bucket.clear()
        }
    }

    private val many = Settings.exportMany.get(context)

    /**
     * One table with one row per time step. WiFi and Bluetooth are left out: they have many
     * devices at the same time.
     */
    private fun combined(file: File) {
        val stepNs = Settings.number(Settings.exportInterval.get(context)) * 1_000_000L
        val repeat = Settings.exportNone.get(context) == "Repeat last"
        var endNs = info.optLong("stop_elapsed_ns")
        if (endNs == 0L) for (table in tables()) read(table, {}) { t, _ -> if (t > endNs) endNs = t }   // after a crash
        val rows = ((endNs - startNs) / stepNs + 1).coerceAtLeast(1).toInt()

        val columns = LinkedHashMap<String, Column>()
        val texts = LinkedHashMap<String, HashMap<Int, String>>()

        fun number(name: String, r: Int, cell: String, keepFirst: Boolean = false) {
            val value = cell.toDoubleOrNull() ?: return
            val column = columns.getOrPut(name) {
                if ((columns.size + 1L) * rows > MAX_CELLS)
                    throw IOException("too many rows, choose a longer step in Settings > Export")
                Column(rows, keepFirst)
            }
            column.add(r, value)
        }

        fun text(name: String, r: Int, cell: String) {
            val column = texts.getOrPut(name) { HashMap() }
            val old = column[r]
            column[r] = if (old == null) cell else "$old; $cell"
        }

        if (many == INTERPOLATE) interpolate(file, rows, stepNs, columns, texts)
        else for (table in tables()) {
            val name = table.nameWithoutExtension
            if (name in NOT_COMBINED) continue
            var header = emptyList<String>()
            read(table, { header = it }) { t, c ->
                val r = ((t - startNs) / stepNs).coerceIn(0, rows - 1L).toInt()
                when (name) {
                    // The average of two compass directions would be nonsense (359° and 1° -> 180°).
                    "imu" -> for (i in 2..4) number("${c[1]}_${header[i]}", r, c[i], keepFirst = c[1] == "orientation")
                    "other_sensors" -> {
                        val values = c[2].split(';')
                        values.forEachIndexed { i, v -> number(
                            when {
                                values.size == 1 -> c[1]
                                c[1] == "attitude" -> "attitude_" + Schema.keysOf("attitude", values.size)[i]
                                else -> "${c[1]}_${i + 1}"
                            }, r, v, keepFirst = c[1] == "attitude",
                        ) }
                    }
                    "device" -> if (c[2].toDoubleOrNull() != null) number(c[1], r, c[2]) else text(c[1], r, c[2])
                    "location_other" -> for (i in 1..7)   // a column for each source, not a mix
                        number("location_${c[8]}_${header[i]}", r, c[i], keepFirst = header[i] in KEEP_FIRST)
                    "events" -> text("event", r, c[1])
                    "photos" -> text("photo", r, c[1])
                    else -> for (i in header.indices) {
                        val column = header[i]
                        if (column == "t_ns") continue
                        if (DataFile.isText(column)) text("${name}_$column", r, c[i])
                        else number("${name}_$column", r, c[i], keepFirst = column in KEEP_FIRST)
                    }
                }
            }
        }
        for (c in columns.values) c.finishRow()

        file.bufferedWriter().use { out ->
            out.write((extraHeader + "t_ns" + columns.keys + texts.keys).joinToString(",") + "\n")
            val last = HashMap<String, String>()
            for (r in 0 until rows) {
                progress(0)
                val t = startNs + r * stepNs
                val cells = (extraCells(t) + t.toString()).toMutableList()
                for ((name, c) in columns) {
                    val value = if (c.numbers[r].isNaN()) "" else plain(c.numbers[r])
                    if (repeat && value.isNotEmpty()) last[name] = value
                    cells += if (repeat && value.isEmpty()) last[name] ?: "" else value
                }
                for (c in texts.values) cells += DataFile.quote(c[r] ?: "")   // labels are never repeated
                out.write(cells.joinToString(",") + "\n")
            }
        }
    }

    /** Fills [columns] with one value per time step, see Interpolator. */
    private fun interpolate(
        file: File, rows: Int, stepNs: Long, columns: LinkedHashMap<String, Column>, texts: LinkedHashMap<String, HashMap<Int, String>>,
    ) = withSorted(file) { db ->
        for (name in db.names.filter { it !in NOT_COMBINED }) {
            val table = SortedTable(db.db, name)
            val lines = HashMap<String, Interpolator>()   // by column
            val firstValue = table.columns.indexOf("t_ns") + (if (clock.hasText) 2 else 1)
            // Network and fused positions are far apart: a column for each source, not a mix of both.
            val provider = if (name == "location_other") table.columns.indexOf("provider") else -1
            while (true) {
                val row = table.next() ?: break
                progress(0)
                val t = row[2] as Long
                for (i in firstValue until table.columns.size) {
                    if (i == provider) continue
                    val key = table.columns[i]
                    val column = when {   // the same names as without interpolation
                        key == "value" -> name
                        name == "location" -> "gps_$key"
                        provider >= 0 -> "location_${row[provider] ?: "other"}_$key"
                        else -> "${name}_$key"
                    }
                    when (val v = row[i]) {
                        null -> {}
                        is String -> texts.getOrPut(column) { HashMap() }.let { cells ->
                            val r = ((t - startNs) / stepNs).coerceIn(0, rows - 1L).toInt()
                            cells[r] = cells[r]?.let { "$it; $v" } ?: v
                        }
                        is Number -> lines.getOrPut(column) {
                            if ((columns.size + 1L) * rows > MAX_CELLS)
                                throw IOException("too many rows, choose a longer step in Settings > Export")
                            val c = Column(rows, false)
                            columns[column] = c
                            Interpolator(c.numbers, startNs, stepNs, name in LINEAR && key !in KEEP_FIRST, MAX_GAP_NS)
                        }.add(t, v.toDouble())
                    }
                }
            }
        }
        // Nothing was recorded in a pause, so nothing is made up for it.
        for ((begin, end) in pauses()) {
            val first = (begin - startNs + stepNs - 1) / stepNs
            for (r in first.coerceAtLeast(0)..((end - startNs) / stepNs).coerceAtMost(rows - 1L))
                for (c in columns.values) c.numbers[r.toInt()] = Double.NaN
        }
    }

    private fun pauses(): List<Pair<Long, Long>> {
        val list = mutableListOf<Pair<Long, Long>>()
        var begin = 0L
        DataFile.find(session, "events")?.let { events -> read(events, {}) { t, cells ->
            if (cells[1] == "pause") begin = t
            if (cells[1] == "resume" && begin != 0L) list += begin to t
        } }
        return list
    }

    /** Whole numbers without ".0" and without an exponent. */
    private fun plain(x: Double): String = if (x == Math.rint(x) && Math.abs(x) < 1e15) x.toLong().toString() else x.toString()
}
