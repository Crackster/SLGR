package io.github.crackster.slgr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Values that are calculated from a sensor instead of measured. Plain arithmetic, no Android, so it
 * can be tested on the PC.
 */
class Derived(val name: String) {
    private var firstAltitude = Double.NaN

    /** Returns null if the source has too few values. Degrees and metres. */
    fun compute(v: FloatArray, n: Int): DoubleArray? = when (name) {
        ATTITUDE -> if (n < 3) null else attitude(v, n)
        else -> {
            val altitude = altitude(v[0].toDouble())
            if (firstAltitude.isNaN()) firstAltitude = altitude
            doubleArrayOf(altitude - firstAltitude)
        }
    }

    companion object {
        const val ATTITUDE = "attitude"
        const val RELATIVE_ALTITUDE = "relative_altitude"

        val KEYS = mapOf(
            ATTITUDE to listOf("qx", "qy", "qz", "qw", "yaw", "pitch", "roll", "heading"),
            RELATIVE_ALTITUDE to listOf("relative_altitude"),
        )

        /** Height above sea level in the standard atmosphere, m. Only differences are meaningful. */
        fun altitude(hPa: Double): Double = 44_330.0 * (1 - (hPa / 1013.25).pow(1 / 5.255))

        /**
         * Quaternion, the angles azimuth/pitch/roll as Android defines them, and a tilt-compensated
         * compass heading. Heading: where the top edge points if the phone lies flat, where the rear
         * camera points if it is held upright.
         */
        fun attitude(v: FloatArray, n: Int): DoubleArray {
            val x = v[0].toDouble()
            val y = v[1].toDouble()
            val z = v[2].toDouble()
            val w = if (n > 3) v[3].toDouble() else sqrt((1 - x * x - y * y - z * z).coerceAtLeast(0.0))
            // Columns of the rotation matrix: the phone's axes in east, north, up.
            val yEast = 2 * (x * y - z * w)
            val yNorth = 1 - 2 * (x * x + z * z)
            val yUp = 2 * (y * z + x * w)
            val zEast = 2 * (x * z + y * w)
            val zNorth = 2 * (y * z - x * w)
            val xUp = 2 * (x * z - y * w)
            val zUp = 1 - 2 * (x * x + y * y)
            val yaw = degrees(atan2(yEast, yNorth))
            val pitch = degrees(asin((-yUp).coerceIn(-1.0, 1.0)))
            val roll = degrees(atan2(-xUp, zUp))
            val heading = if (abs(zUp) >= 0.5) yaw else degrees(atan2(-zEast, -zNorth))
            return doubleArrayOf(x, y, z, w, yaw, pitch, roll, (heading + 360) % 360)
        }

        private fun degrees(radians: Double) = radians * 180 / PI
    }
}
