package io.github.crackster.slgr

import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.math.sqrt

/** Reads what can be plotted from a recording. Background thread. */
class PlotLoader(private val session: File) {
    companion object {
        const val STRENGTH = "Acceleration strength"
        const val SPEED = "Speed"
        const val LOUDNESS = "Loudness"
        const val TRACK = "Track"
        private const val BUCKETS = 400   // a plot is not wider than that
    }

    /** Set when the plot was closed before it was finished. */
    @Volatile var cancelled = false

    private val info = InfoFile.read(session, "session")
    private val startNs = info.optLong("start_elapsed_ns")
    private val endNs = info.optLong("stop_elapsed_ns")
    private var fromNs = startNs   // the part to read
    private var toNs = endNs

    /** What there is to see. A recording that was not finished (crash) cannot be plotted. */
    fun choices(): List<String> {
        if (endNs == 0L) return emptyList()
        val list = mutableListOf<String>()
        val sensors = info.optJSONObject("sensors") ?: JSONObject()
        for (name in sensors.keys()) {
            val samples = sensors.getJSONObject(name).optLong("samples")
            if (samples > 0 && name == "accel") list += STRENGTH
            if (samples > 0) list += name
        }
        if (info.optLong("gps_fixes") > 0) {
            list += SPEED
            list += TRACK
        }
        if (info.has("audio")) list += LOUDNESS
        info.optJSONObject("ble")?.let { ble -> for (key in ble.keys()) list += "BLE $key" }
        return list
    }

    /**
     * Keeps the smallest and the largest value of each bucket, so a short bump stays visible
     * however long the recording is.
     */
    private inner class Line(val name: String) {
        private val low = FloatArray(BUCKETS) { Float.NaN }
        private val high = FloatArray(BUCKETS) { Float.NaN }

        fun add(t: Long, y: Float) {
            if (t < fromNs && fromNs > startNs || t > toNs && toNs < endNs) return   // not in the visible part
            val b = ((t - fromNs) * BUCKETS / (toNs - fromNs).coerceAtLeast(1)).coerceIn(0, BUCKETS - 1L).toInt()
            if (low[b].isNaN() || y < low[b]) low[b] = y
            if (high[b].isNaN() || y > high[b]) high[b] = y
        }

        fun toSeries(): Series {
            val used = (0 until BUCKETS).filter { !low[it].isNaN() }
            val xs = FloatArray(used.size * 2)
            val ys = FloatArray(used.size * 2)
            used.forEachIndexed { i, b ->
                val x = ((fromNs - startNs + (b + 0.5) / BUCKETS * (toNs - fromNs)) / 1e9).toFloat()
                xs[2 * i] = x
                xs[2 * i + 1] = x
                ys[2 * i] = low[b]
                ys[2 * i + 1] = high[b]
            }
            return Series(name, xs, ys)
        }
    }

    /** The lines and the markers of the part between [from] and [to] seconds; NaN = everything. */
    fun loadSeries(what: String, from: Float, to: Float): Pair<List<Series>, List<Float>> {
        if (!from.isNaN() && !to.isNaN()) {
            fromNs = startNs + (from * 1e9).toLong()
            toNs = startNs + (to * 1e9).toLong()
        }
        val lines = when (what) {
            SPEED -> listOf(Line("km/h")).also { l ->
                rows("gps") { t, c -> c[5].toFloatOrNull()?.let { l[0].add(t, it * 3.6f) } }
            }
            LOUDNESS -> listOf(Line("dBFS")).also { l ->
                rows("loudness") { t, c -> c[2].toFloatOrNull()?.let { l[0].add(t, it) } }
            }
            STRENGTH -> listOf(Line("m/s²")).also { l ->
                rows("imu") { t, c ->
                    if (c[1] == "accel") {
                        val x = c[2].toFloat(); val y = c[3].toFloat(); val z = c[4].toFloat()
                        l[0].add(t, sqrt(x * x + y * y + z * z))
                    }
                }
            }
            else -> if (what.startsWith("BLE ")) ble(what) else sensor(what)
        }
        val series = lines.map { it.toSeries() }
        val marks = mutableListOf<Float>()
        rows("events") { t, c -> if (c[1] != "pause" && c[1] != "resume") marks += ((t - startNs) / 1e9).toFloat() }
        return series to marks
    }

    private fun sensor(name: String): List<Line> {
        val xyz = listOf(Line("x"), Line("y"), Line("z"))
        var found = false
        rows("imu") { t, c ->
            if (c[1] == name) {
                found = true
                for (i in 0..2) xyz[i].add(t, c[i + 2].toFloat())
            }
        }
        if (found) return xyz
        val lines = mutableListOf<Line>()
        val first = LivePlot.firstShown(name)
        rows("other_sensors") { t, c ->
            if (c[1] != name) return@rows
            val values = c[2].split(';')
            val keys = Schema.keysOf(name, values.size)
            for (i in first until minOf(values.size, first + 4)) {
                if (i - first == lines.size) lines += Line(keys[i])
                values[i].toFloatOrNull()?.let { lines[i - first].add(t, it) }
            }
        }
        return lines
    }

    /** Values of a BLE device, see BleLogger. */
    private fun ble(name: String): List<Line> {
        val line = Line(name.substringAfterLast(' '))
        rows("ble") { t, c -> if ("BLE ${c[1]} ${c[2]}" == name) c[3].toFloatOrNull()?.let { line.add(t, it) } }
        return listOf(line)
    }
    private fun rows(name: String, onRow: (Long, List<String>) -> Unit) {
        val file = DataFile.find(session, name) ?: return
        DataFile.read(file, onBytes = { if (cancelled) throw IOException("closed") }, onRow = onRow)
    }
}
