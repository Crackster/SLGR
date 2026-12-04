package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** A BLE sensor the user chose. */
class BleDevice(val address: String, val name: String, val kind: String, val key: String = "", val decoder: String = "") {
    companion object {
        const val ADVERT = "Ruuvi, Xiaomi or BTHome"
        const val CONNECT = "Heart rate, cycling or power (connect)"
        const val OWN = "Own decoder"
        val KINDS = listOf(ADVERT, CONNECT, OWN)
        const val MAX = 20

        private fun prefs(context: Context) = context.getSharedPreferences("slgr", Context.MODE_PRIVATE)

        fun load(context: Context): List<BleDevice> = fromJson(JSONArray(prefs(context).getString("ble_devices", "[]")))

        fun save(context: Context, list: List<BleDevice>) =
            prefs(context).edit().putString("ble_devices", toJson(list, withKeys = true).toString()).apply()

        fun fromJson(array: JSONArray): List<BleDevice> = List(array.length()) { i ->
            val o = array.getJSONObject(i)
            BleDevice(o.getString("address"), cleanName(o.getString("name")), o.getString("kind"), o.optString("key"), o.optString("decoder"))
        }

        /** session.csv uses dots to separate names. */
        fun cleanName(name: String) = name.replace('.', '_').trim().take(40).ifEmpty { "sensor" }

        fun isAddress(text: String) = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}").matches(text)

        fun toJson(list: List<BleDevice>, withKeys: Boolean): JSONArray {
            val array = JSONArray()
            for (d in list) {
                val o = JSONObject().put("address", d.address).put("name", d.name).put("kind", d.kind)
                if (withKeys && d.key.isNotEmpty()) o.put("key", d.key)
                if (d.decoder.isNotEmpty()) o.put("decoder", d.decoder)
                array.put(o)
            }
            return array
        }
    }
}

/** Writes the values of BLE sensors to ble.csv and publishes them. */
@SuppressLint("MissingPermission")   // checked before the service is started
class BleLogger(private val context: Context, private val csv: DataFile) {

    private class Device(val info: BleDevice, val key: ByteArray?, val decoder: BleDecoder?)

    private val all = Settings.bleAll.isOn(context)
    private val wheelMm = Settings.wheel.get(context).toDoubleOrNull() ?: 2105.0
    private val devices = BleDevice.load(context).map { d ->
        val decoder = if (d.kind != BleDevice.OWN) null else try {
            BleDecoder.of(d.decoder)
        } catch (e: IllegalArgumentException) {
            Streams.status[d.name] = "Decoder: ${e.message}"
            null
        }
        Device(d, Bytes.hex(d.key)?.takeIf { it.size == 16 }, decoder)
    }
    private val byAddress = devices.associateBy { it.info.address.uppercase() }
    private val thread = HandlerThread("ble")
    private lateinit var handler: Handler
    private var scanner: BluetoothLeScanner? = null
    private val links = mutableListOf<GattSensor>()
    private val lastAdvert = HashMap<String, Pair<Int, Long>>()

    /** "device quantity" -> number of values. */
    val counts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Returns what could not be started. */
    fun start(): List<String> {
        thread.start()
        handler = Handler(thread.looper)
        for (d in devices) if (d.info.kind == BleDevice.CONNECT) {
            val link = GattSensor(context, d.info.address, handler, wheelMm, { write(d.info.name, SystemClock.elapsedRealtimeNanos(), 0, it) }) {
                Streams.status[d.info.name] = it
            }
            links += link
            link.open()
        }
        val filters = filters()
        if (filters.isEmpty()) return emptyList()
        val s = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return listOf("Bluetooth (is off)")
        return try {
            s.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), results)
            scanner = s
            emptyList()
        } catch (e: IllegalStateException) {   // switched off just now
            listOf("Bluetooth")
        }
    }

    /** With filters Android goes on scanning while the screen is off. */
    private fun filters(): List<ScanFilter> {
        val list = devices.filter { it.info.kind != BleDevice.CONNECT }
            .map { ScanFilter.Builder().setDeviceAddress(it.info.address.uppercase()).build() }.toMutableList()
        if (all) {
            for (s in BleParsers.SERVICES) list += ScanFilter.Builder().setServiceData(ParcelUuid(BleLink.uuid(s)), ByteArray(0)).build()
            list += ScanFilter.Builder().setManufacturerData(BleParsers.RUUVI, ByteArray(0)).build()
        }
        return list
    }

    fun stop() {
        try {
            scanner?.stopScan(results)
        } catch (e: IllegalStateException) {
            Log.w("SLGR", "Bluetooth was switched off", e)
        }
        for (l in links) l.close()
        thread.quitSafely()
        thread.join()
    }

    private val results = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) { handler.post { advert(r) } }

        override fun onScanFailed(code: Int) {
            Status.message = "Bluetooth scan failed ($code)"
        }
    }

    private fun advert(r: ScanResult) {
        if (Status.pausedAt(r.timestampNanos) && !LiveHub.wantsPaused) return
        val address = r.device.address
        val device = byAddress[address]
        if (device == null && !all) return
        val bytes = r.scanRecord?.bytes ?: return
        // The same message is sent many times.
        val hash = bytes.contentHashCode()
        val old = lastAdvert[address]
        if (old != null && old.first == hash && r.timestampNanos - old.second < REPEAT_NS) return
        lastAdvert[address] = hash to r.timestampNanos
        val advert = advertOf(r) ?: return
        val readings = if (device?.info?.kind == BleDevice.OWN) device.decoder?.decode(advert) ?: emptyList()
        else BleParsers.parse(advert, device?.key)
        write(device?.info?.name ?: address, r.timestampNanos, r.rssi, readings)
    }

    private fun write(device: String, t: Long, rssi: Int, readings: List<Reading>) {
        if (Status.pausedAt(t)) {   // nothing recorded, but a rule may wait for it
            for (reading in readings) LiveHub.publishPaused(Sample(channelOf(device, reading.quantity), t, KEYS, doubleArrayOf(reading.value)))
            return
        }
        for (reading in readings) {
            csv.line("$t,${DataFile.quote(device)},${reading.quantity},${reading.value},${DataFile.quote(reading.unit)},${if (rssi == 0) "" else rssi}")
            counts.merge("$device ${reading.quantity}", 1L, Long::plus)
            LiveHub.publish(channelOf(device, reading.quantity), t, KEYS, reading.value)
        }
        if (readings.isNotEmpty()) Streams.status[device] = readings.take(3).joinToString(" · ") { "${it.quantity} ${"%.1f".format(it.value)} ${it.unit}".trim() }
    }

    companion object {
        private const val REPEAT_NS = 10_000_000_000L
        private val KEYS = listOf("value")

        fun channelOf(device: String, quantity: String) = "ble_" + Schema.fileName("${device}_$quantity")

        fun advertOf(r: ScanResult): Advert? {
            val record = r.scanRecord ?: return null
            val manufacturer = HashMap<Int, ByteArray>()
            record.manufacturerSpecificData?.let { m -> for (i in 0 until m.size()) manufacturer[m.keyAt(i)] = m.valueAt(i) }
            val service = HashMap<Int, ByteArray>()
            for ((uuid, data) in record.serviceData ?: emptyMap()) BleLink.short(uuid.uuid)?.let { service[it] = data }
            return Advert(r.device.address, manufacturer, service)
        }
    }
}
