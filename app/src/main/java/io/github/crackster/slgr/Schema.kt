package io.github.crackster.slgr

/**
 * Names of the values of each sensor, and how the tables of a recording are split into one table
 * per sensor for exports and streams.
 */
object Schema {
    private val XYZ = listOf("x", "y", "z")
    private val XYZ_BIAS = listOf("x", "y", "z", "bias_x", "bias_y", "bias_z")
    private val QUATERNION = listOf("qx", "qy", "qz", "qw", "accuracy")

    private val KEYS = Derived.KEYS + mapOf(
        "accel" to XYZ, "linear_accel" to XYZ, "gyro" to XYZ, "gravity" to XYZ, "magnetic_field" to XYZ,
        "orientation" to listOf("azimuth", "pitch", "roll"),
        "accelerometer_uncalibrated" to XYZ_BIAS, "gyroscope_uncalibrated" to XYZ_BIAS,
        "magnetic_field_uncalibrated" to XYZ_BIAS,
        "rotation_vector" to QUATERNION, "game_rotation_vector" to QUATERNION, "geomagnetic_rotation_vector" to QUATERNION,
        "pressure" to listOf("pressure"), "light" to listOf("lux"), "proximity" to listOf("distance"),
        "relative_humidity" to listOf("humidity"), "ambient_temperature" to listOf("temperature"),
        "step_counter" to listOf("steps"), "step_detector" to listOf("step"), "heart_rate" to listOf("bpm"),
        "hinge_angle" to listOf("angle"),
    )

    /** Names for [n] values; the phone may report fewer or more than expected. */
    fun keysOf(sensor: String, n: Int): List<String> {
        val known = KEYS[sensor] ?: if (n == 1) listOf("value") else emptyList()
        return List(n) { known.getOrElse(it) { i -> "value_${i + 1}" } }
    }

    /** Names of the values that a sensor usually has. */
    fun usualKeys(sensor: String): List<String> = KEYS[sensor] ?: listOf("value")

    /** One row of a table of its own: which sensor, the names and the cells of its values. */
    class Split(val sensor: String, val keys: List<String>, val cells: List<String>)

    /** [table] = name of the file. t_ns is left out of the result. */
    fun split(table: String, header: List<String>, cells: List<String>): Split {
        when (table) {
            "imu" -> return Split(cells[1], keysOf(cells[1], 3), cells.subList(2, 5))
            "other_sensors" -> {
                val values = cells[2].split(';')
                return Split(cells[1], keysOf(cells[1], values.size), values)
            }
            "device" -> return Split(cells[1], listOf("value"), listOf(cells[2]))
            "gps" -> return Split("location", header.drop(1), cells.drop(1))
            "events" -> return Split("annotation", listOf("text"), listOf(cells[1]))
        }
        val keep = header.indices.filter { header[it] != "t_ns" }
        return Split(table, keep.map { header[it] }, keep.map { cells[it] })
    }

    /** Only letters, digits and _ : safe as a file, table or topic name. */
    fun fileName(text: String): String =
        text.map { if (it.code < 128 && it.isLetterOrDigit() || it == '_') it else '_' }.joinToString("").ifEmpty { "x" }
}
