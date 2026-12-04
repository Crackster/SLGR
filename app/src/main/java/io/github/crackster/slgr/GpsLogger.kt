package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import java.math.BigDecimal
import java.util.Locale

/**
 * Writes GPS fixes to gps.csv, and other location sources to location_other.csv if wanted. Uses
 * the plain Android LocationManager, so it also works on phones without Google Play Services.
 */
class GpsLogger(context: Context, private val csv: DataFile, private val otherCsv: DataFile?) : LocationListener {

    private val selected = Settings.gps.isOn(context)
    private val intervalMs = Settings.number(Settings.gpsInterval.get(context)) * 1000L
    private val cloak = Settings.gpsCloak.get(context)

    private val manager = context.getSystemService(LocationManager::class.java)

    @Volatile var fixCount = 0L
        private set
    @Volatile var lastFix: Location? = null
        private set

    /** The permission is checked in MainActivity before the service is started. */
    @SuppressLint("MissingPermission")
    fun start(looper: Looper) {
        val wanted = mutableListOf<String>()
        if (selected) wanted += LocationManager.GPS_PROVIDER
        if (otherCsv != null) {
            wanted += LocationManager.NETWORK_PROVIDER
            if (Build.VERSION.SDK_INT >= 31) wanted += LocationManager.FUSED_PROVIDER
        }
        // A phone without e.g. a GPS chip has no such provider and would throw.
        for (provider in wanted)
            if (provider in manager.allProviders) manager.requestLocationUpdates(provider, intervalMs, 0f, this, looper)
    }

    fun stop() = manager.removeUpdates(this)

    /** false if the user switched Location off in the phone settings. */
    fun isEnabled(): Boolean = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)

    override fun onLocationChanged(loc: Location) {
        val isGps = loc.provider == LocationManager.GPS_PROVIDER
        // 0 satellites and no speed accuracy = not measured but guessed by the phone (e.g. Huawei
        // QuickGPS), with false zeros for speed and altitude. 0 satellites alone is not enough: some
        // devices (the emulator) always report 0 and would lose all fixes.
        if (isGps && loc.extras?.getInt("satellites", -1) == 0 && !loc.hasSpeedAccuracy()) return
        if (isGps) lastFix = loc
        if (Status.pausedAt(loc.elapsedRealtimeNanos)) {
            if (isGps && LiveHub.wantsPaused) LiveHub.publishPaused(sample(loc))   // for the rules only
            return
        }
        // Values the receiver did not report are left empty in the CSV.
        val alt = if (loc.hasAltitude()) loc.altitude.toString() else ""
        val speed = if (loc.hasSpeed()) loc.speed.toString() else ""
        val bearing = if (loc.hasBearing()) loc.bearing.toString() else ""
        val acc = if (loc.hasAccuracy()) loc.accuracy.toString() else ""
        val row = "${loc.elapsedRealtimeNanos},${utcMs(loc)},${hide(loc.latitude)},${hide(loc.longitude)}," +
            "$alt,$speed,$bearing,$acc"
        if (isGps) {
            fixCount++
            csv.line(row)
            publish(loc)
        } else {
            otherCsv?.line("$row,${loc.provider}")
        }
    }

    /** To the screen and the streams. */
    private fun publish(loc: Location) = LiveHub.publish(sample(loc))

    /** With the same privacy as in the file. */
    private fun sample(loc: Location): Sample {
        val keys = mutableListOf<String>()
        val values = mutableListOf<Double>()
        fun add(key: String, value: Double?) {
            if (value == null) return
            keys += key
            values += value
        }
        add("lat", hide(loc.latitude).toDoubleOrNull())
        add("lon", hide(loc.longitude).toDoubleOrNull())
        if (loc.hasAltitude()) add("alt", loc.altitude)
        if (loc.hasSpeed()) add("speed_mps", loc.speed.toDouble())
        if (loc.hasBearing()) add("bearing", loc.bearing.toDouble())
        if (loc.hasAccuracy()) add("acc_m", loc.accuracy.toDouble())
        return Sample("location", loc.elapsedRealtimeNanos, keys, values.toDoubleArray())
    }

    /**
     * GPS satellites count the weeks only from 0 to 1023, then start again. Some older receivers get
     * this wrong and report a date 1024 weeks (19.6 years) ago. The phone's clock shows how many
     * times 1024 weeks are missing; everything finer still comes from GPS.
     */
    private fun utcMs(loc: Location): Long {
        val behindMs = System.currentTimeMillis() - loc.time
        val missing = Math.floorDiv(behindMs + ROLLOVER_MS / 2, ROLLOVER_MS)   // rounded; 0 = time is right
        return loc.time + missing.coerceAtLeast(0) * ROLLOVER_MS
    }

    /** Rounds a coordinate (or leaves it out) if the user wants privacy. */
    private fun hide(degrees: Double): String = when (cloak) {
        "About 100 m" -> "%.3f".format(Locale.US, degrees)
        "About 10 km" -> "%.1f".format(Locale.US, degrees)
        "No coordinates" -> ""
        else -> BigDecimal.valueOf(degrees).toPlainString()   // never 5.0E-4 (near the equator or Greenwich)
    }

    // Android 10 calls these three and would crash if they were missing.
    // (Newer Android versions have built-in empty versions.)
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    private companion object {
        const val ROLLOVER_MS = 1024L * 7 * 24 * 3600 * 1000   // 1024 weeks
    }
}
