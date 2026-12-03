package io.github.crackster.slgr

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/** Shows the last readings of one sensor. Independent of the recording, so it works before START too. */
class LivePlot(context: Context, private val view: PlotView) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val lines = mutableListOf<Series>()
    private var name = ""
    private var derived: Derived? = null   // calculated from the sensor, e.g. the compass

    fun start(kind: SensorKind) {
        stop()
        lines.clear()
        name = kind.csvName
        derived = kind.derived?.let { Derived(it) }
        view.isLive = true
        view.title = SensorKind.titleWithUnit(kind.csvName)
        view.series = emptyList()
        view.invalidate()
        manager.registerListener(this, kind.sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() = manager.unregisterListener(this)

    override fun onSensorChanged(event: SensorEvent) {
        val n = SensorKind.sizeOf(event)
        val d = derived
        // The values the recording has under this name: calculated ones in ° or m, not the raw sensor.
        val all = if (d == null) DoubleArray(n) { event.values[it].toDouble() } else d.compute(event.values, n) ?: return
        val first = firstShown(name)
        if (all.size <= first) return
        if (lines.isEmpty()) {
            val keys = Schema.keysOf(name, all.size).drop(first)
            val names = when {
                keys.size == 1 -> listOf("")
                keys.size == 3 && keys[0] == "value_1" -> listOf("x", "y", "z")
                else -> keys
            }
            for (key in names.take(4)) lines += Series(key, FloatArray(LENGTH) { it.toFloat() }, FloatArray(LENGTH), 0)
            view.series = lines.toList()
        }
        if (all.size < first + lines.size) return   // a short reading would leave a gap (NaN) in the plot
        lines.forEachIndexed { i, s ->
            if (s.count == LENGTH) System.arraycopy(s.ys, 1, s.ys, 0, LENGTH - 1) else s.count++   // full: shift left
            s.ys[s.count - 1] = all[first + i].toFloat()
        }
        view.invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    companion object {
        private const val LENGTH = 200

        /** Orientation and compass: the angles in °, not the quaternion before them. */
        fun firstShown(name: String) = if (name == Derived.ATTITUDE) 4 else 0
    }
}
