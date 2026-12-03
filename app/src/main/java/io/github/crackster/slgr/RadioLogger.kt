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
            for (r in newest) {
                if (Status.pausedAt(r.timestamp * 1000)) continue
                @Suppress("DEPRECATION")   // the new name does not exist on Android 10
                val ssid = DataFile.quote(r.SSID ?: "")
                wifiCsv?.line("${r.timestamp * 1000},${r.BSSID},$ssid,${r.level},${r.frequency}")
            }
        }
    }

    private val bluetoothResults = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            if (Status.pausedAt(r.timestampNanos) || r.rssi < minDbm) return
            val name = DataFile.quote(r.scanRecord?.deviceName ?: "")
            val data = r.scanRecord?.bytes?.joinToString("") { "%02x".format(it) } ?: ""
            bluetoothCsv?.line("${r.timestampNanos},${r.device.address},$name,${r.rssi},$data")
        }

        override fun onScanFailed(code: Int) {
            Status.message = "Bluetooth scan failed ($code)"
        }
    }
}
