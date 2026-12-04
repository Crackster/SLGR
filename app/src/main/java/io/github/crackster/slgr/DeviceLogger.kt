package io.github.crackster.slgr

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings as AndroidSettings

/** State of the phone, one value per row: device.csv. */
class DeviceLogger(private val context: Context, private val csv: DataFile?) {

    /** 0..100, or null if the phone does not say. */
    fun batteryPercent(): Double? {
        val b = battery() ?: return null
        val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level < 0 || scale <= 0) null else level * 100.0 / scale
    }

    // Android keeps the last battery message; a null receiver just returns it.
    private fun battery(): Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun isCharging(b: Intent?): Boolean = when (b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
        BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
        else -> false
    }

    /** Battery and brightness, as the screen and the rules see them. */
    private fun samples(t: Long, b: Intent?, brightness: Int): List<Sample> = listOfNotNull(
        batteryPercent()?.let { Sample("battery", t, BATTERY_KEYS, doubleArrayOf(it, if (isCharging(b)) 1.0 else 0.0)) },
        if (brightness >= 0) Sample("brightness", t, BRIGHTNESS_KEYS, doubleArrayOf(brightness / 255.0)) else null,
    )

    private fun brightness(): Int = AndroidSettings.System.getInt(context.contentResolver, AndroidSettings.System.SCREEN_BRIGHTNESS, -1)

    /** In a pause: nothing is written, but a rule may wait for the battery or the brightness. */
    fun checkPaused() {
        if (csv == null || !LiveHub.wantsPaused) return
        for (s in samples(SystemClock.elapsedRealtimeNanos(), battery(), brightness())) LiveHub.publishPaused(s)
    }

    fun write() {
        val out = csv ?: return
        val t = SystemClock.elapsedRealtimeNanos()
        val b = battery()
        val brightness = brightness()
        for (s in samples(t, b, brightness)) LiveHub.publish(s)
        if (b != null) {
            out.line("$t,battery_percent,${batteryPercent() ?: ""}")
            out.line("$t,battery_voltage_mv,${b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)}")
            out.line("$t,battery_temperature_c,${b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0}")
            out.line("$t,battery_charging,${if (isCharging(b)) 1 else 0}")
            out.line("$t,battery_plugged,${if (b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) 1 else 0}")
        }
        out.line("$t,screen_brightness,$brightness")
        out.line("$t,network,${network()}")
        val rssi = wifiDbm()
        out.line("$t,wifi_connected,${if (rssi == null) 0 else 1}")
        if (rssi != null) out.line("$t,wifi_rssi_dbm,$rssi")
        val bluetooth = context.getSystemService(BluetoothManager::class.java)?.adapter
        out.line("$t,bluetooth_on,${if (bluetooth?.isEnabled == true) 1 else 0}")
        out.line("$t,bluetooth_connected,${connectedDevices()}")
    }

    /** Signal strength of the WiFi network in use, null if there is none. */
    private fun wifiDbm(): Int? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        @Suppress("DEPRECATION")   // the new way only works with a callback
        val info = wifi.connectionInfo ?: return null
        return if (info.networkId == -1 && network() != "wifi") null else info.rssi
    }

    /** Number of connected Bluetooth LE devices; empty if not allowed to know. */
    @SuppressLint("MissingPermission")   // checked here
    private fun connectedDevices(): String {
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return ""
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return ""
        return manager.getConnectedDevices(BluetoothProfile.GATT).size.toString()
    }

    private fun network(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val c = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "none"
        return when {
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        }
    }

    private companion object {
        val BATTERY_KEYS = listOf("percent", "charging")
        val BRIGHTNESS_KEYS = listOf("brightness")
    }
}
