package io.github.crackster.slgr

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.util.Log
import kotlin.math.sqrt

/** One sensor that this phone has, or values calculated from it ([derived], see Derived.kt). */
class SensorKind(val sensor: Sensor, val derived: String? = null) {

    /** Name in the CSV files. */
    val csvName: String = when {
        derived != null -> derived
        sensor.type == Sensor.TYPE_ACCELEROMETER -> "accel"
        sensor.type == Sensor.TYPE_LINEAR_ACCELERATION -> "linear_accel"
        sensor.type == Sensor.TYPE_GYROSCOPE -> "gyro"
        // Android's own sensors are called e.g. "android.sensor.pressure"
        sensor.type < Sensor.TYPE_DEVICE_PRIVATE_BASE && sensor.stringType?.startsWith("android.sensor.") == true ->
            sensor.stringType.removePrefix("android.sensor.")
        // Sensors invented by the phone maker: the number is the only sure name
        else -> "type_${sensor.type}"
    }

    /** The original three are recorded unless switched off; all others only if switched on. */
    val onByDefault = csvName in setOf("accel", "linear_accel", "gyro")

    /** Three axes -> imu.csv. Anything else (1 value, 4 values, ...) -> other_sensors.csv. */
    val hasXyz = derived == null && sensor.type in XYZ_TYPES

    /** Continuous = samples at a fixed rate. Others report only when the value changes. */
    val continuous = sensor.reportingMode == Sensor.REPORTING_MODE_CONTINUOUS

    /** First line in the menu: what it is. */
    fun title(): String = when {
        csvName.startsWith("type_") -> "${sensor.name} ($csvName)"
        else -> titleOf(csvName)
    }

    /** Second line in the menu: speed and chip name. */
    fun details(): String {
        val rate = if (continuous && sensor.minDelay > 0) "max ${1_000_000 / sensor.minDelay} Hz" else "on change"
        return if (derived != null) "calculated · ${sensor.name}" else "$rate · ${sensor.name}"
    }

    /** Asked rate; the phone decides the real one (see session.json). */
    val rate = Option("rate_$csvName", title(),
        listOf("Fastest", "200 Hz", "100 Hz", "50 Hz", "25 Hz", "10 Hz", "5 Hz", "1 Hz"), "Fastest")

    /** Android wants the time between two samples in microseconds; 0 = fastest. */
    fun periodUs(context: Context): Int {
        val hz = Settings.number(rate.get(context))
        return if (hz == 0) SensorManager.SENSOR_DELAY_FASTEST else 1_000_000 / hz
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences("slgr", Context.MODE_PRIVATE).getBoolean("sensor_$csvName", onByDefault)

    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences("slgr", Context.MODE_PRIVATE).edit().putBoolean("sensor_$csvName", on).apply()

    companion object {
        @Suppress("DEPRECATION")   // TYPE_ORIENTATION is old, but phones still offer it
        private val XYZ_TYPES = setOf(
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_GRAVITY,
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_ORIENTATION,
        )

        fun titleOf(csvName: String): String = when (csvName) {
            "accel" -> "Accelerometer"
            "linear_accel" -> "Linear acceleration"
            "gyro" -> "Gyroscope"
            Derived.ATTITUDE -> "Orientation and compass"
            Derived.RELATIVE_ALTITUDE -> "Relative altitude"
            else -> csvName.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }

        /** Empty if unknown or if there is none. */
        fun unitOf(csvName: String): String = when (csvName) {
            "accel", "linear_accel", "gravity", "accelerometer_uncalibrated" -> "m/s²"
            "gyro", "gyroscope_uncalibrated" -> "rad/s"
            "magnetic_field", "magnetic_field_uncalibrated" -> "µT"
            "orientation", "hinge_angle", Derived.ATTITUDE -> "°"
            Derived.RELATIVE_ALTITUDE -> "m"
            "light" -> "lx"
            "pressure" -> "hPa"
            "proximity" -> "cm"
            "relative_humidity" -> "%"
            "ambient_temperature" -> "°C"
            "heart_rate" -> "bpm"
            else -> ""
        }

        /** "Accelerometer (m/s²)" */
        fun titleWithUnit(csvName: String): String {
            val unit = unitOf(csvName)
            return if (unit.isEmpty()) titleOf(csvName) else "${titleOf(csvName)} ($unit)"
        }

        @Suppress("DEPRECATION")
        private val SCALAR_TYPES = setOf(
            Sensor.TYPE_LIGHT, Sensor.TYPE_PRESSURE, Sensor.TYPE_PROXIMITY, Sensor.TYPE_TEMPERATURE,
            Sensor.TYPE_RELATIVE_HUMIDITY, Sensor.TYPE_AMBIENT_TEMPERATURE,
        )

        /** Some phones pad one-value sensors with zeros to three values; drop the padding. */
        fun valuesOf(event: SensorEvent): List<Float> = event.values.take(sizeOf(event))

        fun sizeOf(event: SensorEvent): Int = if (event.sensor.type in SCALAR_TYPES) 1 else event.values.size

        /** These need more permissions, so they are only listed if switched on in the settings. */
        private val STEP_TYPES = setOf(Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR)
        private val HEART_TYPES = setOf(Sensor.TYPE_HEART_RATE, Sensor.TYPE_HEART_BEAT)

        /** Asks the phone which sensors it has. */
        fun allOnPhone(context: Context): List<SensorKind> {
            val manager = context.getSystemService(SensorManager::class.java)
            val hidden = when {
                !Settings.body.isOn(context) -> STEP_TYPES + HEART_TYPES
                Build.VERSION.SDK_INT >= 36 -> HEART_TYPES
                else -> emptySet()
            }
            val measured = manager.getSensorList(Sensor.TYPE_ALL)
                .map { it.type }
                .distinct()   // some phones list the same sensor twice (with and without wake-up)
                .filter { it !in hidden }
                .mapNotNull { manager.getDefaultSensor(it) }
                // One-shot sensors fire once and switch themselves off: useless for logging.
                .filter { it.reportingMode != Sensor.REPORTING_MODE_ONE_SHOT }
                .map { SensorKind(it) }
                .sortedWith(compareBy({ !it.onByDefault }, { it.sensor.type }))
            val calculated = listOf(
                Derived.ATTITUDE to Sensor.TYPE_ROTATION_VECTOR, Derived.RELATIVE_ALTITUDE to Sensor.TYPE_PRESSURE,
            ).mapNotNull { (name, type) -> measured.firstOrNull { it.sensor.type == type }?.let { SensorKind(it.sensor, name) } }
            return measured + calculated
        }
    }
}

/**
 * Writes the samples of the selected sensors to imu.csv and other_sensors.csv. The sensor thread
 * only puts them into a ring buffer; the writer thread makes text of them and passes them on.
 */
class SensorLogger(
    private val context: Context,
    private val imuCsv: DataFile,
    newTable: (String, String) -> DataFile,   // (name, header)
) {

    /** Per-sensor bookkeeping (think: a struct, one per sensor). */
    class Channel(val kind: SensorKind, val enabled: Boolean, periodUs: Int) {
        private val clock = ClockFixer()
        private val periodNs = periodUs * 1000L
        private var nextDueNs = 0L
        val derived = kind.derived?.let { Derived(it) }

        /**
         * Android delivers faster than asked if anyone else (even another sensor on the same
         * chip) wants more. So we skip samples until the next one is due. Fastest = keep all.
         */
        fun tooEarly(t: Long): Boolean {
            if (periodNs == 0L || !kind.continuous) return false
            if (t < nextDueNs - periodNs / 10) return true   // 10 % tolerance for jitter
            nextDueNs = if (nextDueNs + periodNs < t) t + periodNs else nextDueNs + periodNs
            return false
        }

        @Volatile var available = true
        @Volatile var count = 0L
        @Volatile private var countSinceStart = 0L
        @Volatile var firstNs = 0L
        @Volatile var lastNs = 0L
        private var pausedAtFirst = 0L
        @Volatile private var pausedAtLast = 0L

        fun add(t: Long) {
            count++
            // The old, remembered values of on-change sensors say nothing about the rate.
            if (t < Status.startElapsedNs) return
            if (countSinceStart == 0L) {
                firstNs = t
                pausedAtFirst = Status.pausedNs
            }
            lastNs = t
            pausedAtLast = Status.pausedNs
            countSinceStart++
        }

        // On-change sensors first report an old, remembered value. Its age would fool
        // ClockFixer, so for them we trust Android's rule (elapsedRealtimeNanos).
        fun toElapsed(rawNs: Long): Long = if (kind.continuous) clock.toElapsed(rawNs) else rawNs
        val clockBase: String get() = if (kind.continuous) clock.base else "elapsedRealtime_assumed"
        val clockOffsetNs: Long get() = clock.offsetNs

        /** Number of intervals / time between the first and the last sample since START, without the pauses in between. */
        fun averageHz(): Double {
            val ns = lastNs - firstNs - (pausedAtLast - pausedAtFirst)
            return if (countSinceStart < 2 || ns <= 0) 0.0 else (countSinceStart - 1) * 1e9 / ns
        }
    }

    /** The selected sensors, and the three default ones even if switched off (for session.json). */
    val channels = SensorKind.allOnPhone(context)
        .map { Channel(it, it.isEnabled(context), it.periodUs(context)) }
        .filter { it.enabled || it.kind.onByDefault }
    val accel: Channel? = channels.firstOrNull { it.kind.csvName == "accel" }

    /** Only created if a sensor needs it. */
    private val otherCsv: DataFile? =
        if (channels.any { it.enabled && !it.kind.hasXyz })
            newTable("other_sensors", "t_ns,sensor_type,values")
        else null

    private val manager = context.getSystemService(SensorManager::class.java)
    private val ring = RingBuffer(RING_SIZE, RING_WIDTH)
    private var writer: Thread? = null
    @Volatile private var writing = true

    /** Samples lost because the phone could not write them fast enough. */
    val dropped: Long get() = ring.dropped

    @Volatile private var accelPeak = 0.0

    /** Strongest acceleration since the last call, m/s² (at rest 9.8). For the rules. */
    fun takePeak(): Double {
        val peak = accelPeak
        accelPeak = 0.0
        return peak
    }

    /**
     * Callbacks run on the thread that owns [handler], so the UI never delays them.
     * Returns the names of sensors that Android refused to start.
     */
    fun start(handler: Handler): List<String> {
        writer = Thread(::writeLoop, "writer").apply { start() }
        // A measured and a calculated channel can share a sensor: register it once, at the faster rate.
        for ((sensor, shared) in channels.filter { it.enabled }.groupBy { it.kind.sensor }) {
            // Default: the highest rate the chip offers (usually 200-500 Hz).
            // The 0 = no batching: deliver each sample immediately.
            val ok = try {
                val listener = Listener(shared)
                listeners += listener
                manager.registerListener(listener, sensor, shared.minOf { it.kind.periodUs(context) }, 0, handler)
            } catch (e: SecurityException) {
                Log.w("SLGR", "sensor needs a permission: ${sensor.name}", e)
                false
            }
            for (ch in shared) ch.available = ok
        }
        return channels.filter { !it.available }.map { it.kind.csvName }
    }

    fun stop() {
        for (l in listeners) manager.unregisterListener(l)
    }

    /** After the sensor thread has ended: writes what is still in the ring buffer. Blocks. */
    fun finish() {
        writing = false
        writer?.join()
    }

    /**
     * Each sensor has its own listener. Android calculates some sensors (linear acceleration, rotation
     * vector) from others, and within one listener a slow calculated sensor slows those down, too.
     */
    private inner class Listener(shared: List<Channel>) : SensorEventListener {
        private val own = shared.map { channels.indexOf(it) }.toIntArray()

        /** Sensor thread. Must never wait for anything. */
        override fun onSensorChanged(event: SensorEvent) {
            val v = event.values
            for (i in own) {
                val ch = channels[i]
                val t = ch.toElapsed(event.timestamp)
                if (ch === accel) {
                    val strength = sqrt((v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble())
                    if (strength > accelPeak) accelPeak = strength
                }
                // In a pause only the rules get the readings (marked PAUSED), and only if a rule wants them.
                val paused = Status.pausedAt(t)
                if (paused && !LiveHub.wantsPaused || ch.tooEarly(t)) continue
                if (ring.push(if (paused) i or PAUSED else i, t, v, SensorKind.sizeOf(event)) && !paused) ch.add(t)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    private val listeners = mutableListOf<Listener>()

    private fun writeLoop() {
        while (true) {
            val last = !writing   // read before draining, so nothing that came earlier is missed
            val n = ring.drain(::write)
            if (last) return
            if (n == 0) Thread.sleep(10)
        }
    }

    /** Writer thread. */
    private fun write(channel: Int, t: Long, v: FloatArray, n: Int) {
        val ch = channels[channel and PAUSED.inv()]
        val name = ch.kind.csvName
        val calculated = ch.derived?.let { it.compute(v, n) ?: return }
        val values = calculated ?: DoubleArray(n) { v[it].toDouble() }
        if (channel and PAUSED != 0) {
            LiveHub.publishPaused(Sample(name, t, Schema.keysOf(name, values.size), values))
            return
        }
        when {
            ch.kind.hasXyz -> imuCsv.line("$t,$name,${v[0]},${v[1]},${v[2]}")
            calculated != null -> otherCsv?.line("$t,$name,${calculated.joinToString(";") { it.toFloat().toString() }}")
            else -> {
                val text = StringBuilder().append(t).append(',').append(name).append(',')
                for (i in 0 until n) {
                    if (i > 0) text.append(';')
                    text.append(v[i])
                }
                otherCsv?.line(text.toString())
            }
        }
        LiveHub.publish(Sample(name, t, Schema.keysOf(name, values.size), values))
    }

    private companion object {
        const val RING_SIZE = 8192   // about 4 s of everything at full speed
        const val RING_WIDTH = 16    // the largest sensor of Android has 15 values
        const val PAUSED = 1 shl 30  // added to the channel number of a reading from a pause
    }
}
