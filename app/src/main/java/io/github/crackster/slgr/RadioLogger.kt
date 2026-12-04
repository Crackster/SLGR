package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log

/** WiFi networks (wifi.csv) and Bluetooth LE devices (bluetooth.csv) around the phone. Only listens. */
@SuppressLint("MissingPermission")   // checked before the service is started
class RadioLogger(private val context: Context, private val wifiCsv: DataFile?, private val bluetoothCsv: DataFile?) {

    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val minDbm = Settings.bluetoothMin.get(context).removeSuffix(" dBm").toIntOrNull() ?: -999
    private var bluetooth: BluetoothLeScanner? = null
    private var handler: Handler? = null
    private var lastWifiUs = SystemClock.elapsedRealtimeNanos() / 1000   // nothing that was seen before START
    private var listensToWifi = false
    private val nearby = HashMap<String, Pair<Int, Long>>()   // Bluetooth address -> dBm and when (ms); thread of handler
    private var lastShownMs = 0L

    /** WiFi results arrive on the thread of [handler]. Returns what could not be started. */
    fun start(handler: Handler): List<String> {
        this.handler = handler
        val refused = mutableListOf<String>()
        if (wifiCsv != null) {
            if (wifi == null || !wifi.isWifiEnabled) refused += "WiFi (is off)"
            else {
                context.registerReceiver(
                    wifiResults, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), null, handler
                )
                listensToWifi = true
                handler.post(scanWifi)
            }
        }
        if (bluetoothCsv != null) {
            val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            if (scanner == null) refused += "Bluetooth (is off)"
            else {
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
                try {
                    scanner.startScan(null, settings, bluetoothResults)
                    bluetooth = scanner
                } catch (e: IllegalStateException) {   // switched off just now
                    Log.w("SLGR", "no Bluetooth scan", e)
                    refused += "Bluetooth"
                }
            }
        }
        return refused
    }

    fun stop() {
        handler?.removeCallbacks(scanWifi)
        if (listensToWifi) context.unregisterReceiver(wifiResults)
        try {
            bluetooth?.stopScan(bluetoothResults)
        } catch (e: IllegalStateException) {
            Log.w("SLGR", "Bluetooth was switched off", e)
        }
    }

    /** Android allows 4 scans in 2 minutes, so one every 30 s. */
    private val scanWifi = object : Runnable {
        override fun run() {
            @Suppress("DEPRECATION")   // there is no other way to ask for a scan
            wifi.startScan()
            handler?.postDelayed(this, 30_000)
        }
    }

    private val wifiResults = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val newest = wifi.scanResults.filter { it.timestamp > lastWifiUs }   // microseconds since boot
            lastWifiUs = newest.maxOfOrNull { it.timestamp } ?: return
            val t = lastWifiUs * 1000
            var written = 0
            for (r in newest) {
                if (Status.pausedAt(r.timestamp * 1000)) continue
                @Suppress("DEPRECATION")   // the new name does not exist on Android 10
                val ssid = DataFile.quote(r.SSID ?: "")
                wifiCsv?.line("${r.timestamp * 1000},${r.BSSID},$ssid,${r.level},${r.frequency}")
                written++
            }
            // For the card on the screen (and the rules and streams): how many, and the strongest.
            val summary = Sample("wifi", t, SUMMARY_KEYS, doubleArrayOf(newest.size.toDouble(), newest.maxOf { it.level }.toDouble()))
            if (written > 0) LiveHub.publish(summary) else if (Status.pausedAt(t)) LiveHub.publishPaused(summary)
        }
    }

    private val bluetoothResults = object : ScanCallback() {
        /** Comes on the main thread, hundreds of times per second in a crowd: the work is done elsewhere. */
        override fun onScanResult(type: Int, r: ScanResult) {
            if (r.rssi < minDbm) return
            handler?.post { bluetoothResult(r) }
        }

        override fun onScanFailed(code: Int) {
            Status.message = "Bluetooth scan failed ($code)"
        }
    }

    /** Thread of [handler]. */
    private fun bluetoothResult(r: ScanResult) {
        val paused = Status.pausedAt(r.timestampNanos)
        if (!paused) {
            val name = DataFile.quote(r.scanRecord?.deviceName ?: "")
            val data = r.scanRecord?.bytes?.let { Bytes.toHex(it) } ?: ""
            bluetoothCsv?.line("${r.timestampNanos},${r.device.address},$name,${r.rssi},$data")
        }
        // For the card: the devices heard in the last 10 s and the strongest, at most once per second.
        val now = SystemClock.elapsedRealtime()
        nearby[r.device.address] = r.rssi to now
        if (now - lastShownMs < 1000) return
        lastShownMs = now
        nearby.values.removeAll { now - it.second > 10_000 }
        val summary = Sample("bluetooth", r.timestampNanos, SUMMARY_KEYS,
            doubleArrayOf(nearby.size.toDouble(), nearby.values.maxOf { it.first }.toDouble()))
        if (paused) LiveHub.publishPaused(summary) else LiveHub.publish(summary)
    }

    private companion object {
        val SUMMARY_KEYS = listOf("count", "strongest_dbm")
    }
}
