package io.github.crackster.slgr

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.util.UUID

/** Choosing Bluetooth sensors and radios. */
class BleMenu(private val activity: Activity, private val onChange: () -> Unit) {

    // ------------------------------------------------------------- sensors

    fun show() {
        val devices = BleDevice.load(activity)
        val rows = devices.map { Row(it.name, "${it.kind} · ${it.address}", R.drawable.ic_bluetooth) }
        val builder = Ui.list(activity, if (devices.isEmpty()) "No sensors yet" else "Bluetooth sensors", rows) { i -> edit(devices[i]) }
        if (devices.size < BleDevice.MAX) builder.setPositiveButton("Add") { _, _ ->
            find("Looking for sensors ...", null) { found -> askName(found) }
        }
        builder.setOnDismissListener { onChange() }
        builder.show()
    }

    private fun save(old: BleDevice?, new: BleDevice?) {
        val list = BleDevice.load(activity).filter { it.address != old?.address && it.address != new?.address }
        BleDevice.save(activity, if (new == null) list else list + new)
        show()
    }

    private fun askName(found: Found) {
        Ui.askText(activity, "Name of the sensor", found.name.ifEmpty { found.address.takeLast(5).replace(":", "") }, onCancel = ::show) { text ->
            val taken = BleDevice.load(activity).filter { it.address != found.address }.map { it.name }
            var name = BleDevice.cleanName(text)
            while (name in taken) name += "_"
            if (found.kind != null) save(null, BleDevice(found.address, name, found.kind))
            else chooseKind(::show) { kind ->
                val device = BleDevice(found.address, name, kind)
                if (kind == BleDevice.OWN) askDecoder(device) else save(null, device)
            }
        }
    }

    private fun chooseKind(back: () -> Unit, onOk: (String) -> Unit) =
        Ui.list(activity, "Kind of sensor", BleDevice.KINDS.map { Row(it) }, onBack = back) { i -> onOk(BleDevice.KINDS[i]) }.show()

    private fun edit(d: BleDevice) {
        fun with(kind: String = d.kind, key: String = d.key, decoder: String = d.decoder) = BleDevice(d.address, d.name, kind, key, decoder)
        val rows = mutableListOf(Row("Kind", d.kind))
        if (d.kind == BleDevice.ADVERT) rows += Row("Key (bind key)", if (d.key.isEmpty()) "None; needed if the sensor sends encrypted values" else "set")
        if (d.kind == BleDevice.OWN) rows += Row("Decoder", d.decoder.take(60).ifEmpty { "None" })
        val builder = Ui.list(activity, d.name, rows, onBack = ::show) { i ->
            when {
                i == 0 -> chooseKind({ edit(d) }) { kind -> save(d, with(kind = kind)) }
                d.kind == BleDevice.OWN -> askDecoder(d)
                else -> Ui.askText(activity, "Key (32 hex digits)", d.key, isSecret = true, onCancel = { edit(d) }) { text ->
                    if (text.isNotEmpty() && Bytes.hex(text)?.size != 16) Ui.message(activity, "A key has 32 hex digits.", onClose = { edit(d) })
                    else save(d, with(key = text))
                }
            }
        }
        builder.setPositiveButton("Delete") { _, _ ->
            Ui.confirmDelete(activity, "Delete this sensor?", d.name, onCancel = ::show) { save(d, null) }
        }
        builder.show()
    }

    /** JSON or JavaScript, see BleDecoder. */
    private fun askDecoder(d: BleDevice) {
        Ui.askText(activity, "Decoder (JSON or JavaScript)", d.decoder.ifEmpty { EXAMPLE }, sentences = false, lines = 12, onCancel = ::show) { text ->
            Thread {
                val error = try {
                    BleDecoder.of(text)
                    null
                } catch (e: IllegalArgumentException) {
                    e.message ?: "unknown mistake"
                }
                activity.runOnUiThread {
                    if (activity.isDestroyed) return@runOnUiThread
                    val device = BleDevice(d.address, d.name, d.kind, d.key, text)
                    if (error == null) save(d, device)
                    else Ui.message(activity, "The decoder does not work: $error", onClose = { askDecoder(device) })
                }
            }.start()
        }
    }

    // ---------------------------------------------------------------- find

    /** [kind] null = cannot tell. */
    class Found(val address: String, val name: String, val kind: String?)

    /** Lists what is heard. [service] null = everything. */
    @SuppressLint("MissingPermission")   // checked here
    fun find(title: String, service: UUID?, onFound: (Found) -> Unit) {
        val needed = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        val all = needed + Manifest.permission.ACCESS_FINE_LOCATION + Manifest.permission.ACCESS_COARSE_LOCATION
        if (all.any { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            activity.requestPermissions(all.toTypedArray(), MainActivity.REQUEST_FOR_BUTTON)   // then tap again
            return
        }
        val scanner = activity.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            Ui.message(activity, "Bluetooth is off, or this phone has none.")
            return
        }
        val found = ArrayList<Found>()
        val rows = ArrayList<Row>()
        val adapter = Ui.RowAdapter(activity, rows)
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {   // main thread
                val uuids = r.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
                if (service != null && service !in uuids) return
                val advert = BleLogger.advertOf(r) ?: return
                val values = BleParsers.parse(advert)
                val known = advert.manufacturer.containsKey(BleParsers.RUUVI) || advert.service.keys.any { it in BleParsers.SERVICES }
                val kind = when {
                    uuids.any { BleLink.short(it) in GattParser.SERVICES.keys } -> BleDevice.CONNECT
                    known -> BleDevice.ADVERT
                    else -> null
                }
                val name = r.scanRecord?.deviceName.orEmpty()
                val what = values.take(3).joinToString(" · ") { "${it.quantity} ${"%.1f".format(it.value)} ${it.unit}".trim() }
                    .ifEmpty { if (known) "encrypted, or no values yet" else kind ?: "unknown kind" }
                val row = Row(name.ifEmpty { r.device.address }, "$what · ${r.rssi} dBm · ${r.device.address}", R.drawable.ic_bluetooth, marked = kind != null)
                val i = found.indexOfFirst { it.address == r.device.address }
                if (i < 0) {   // always below the others: nothing may move under the finger
                    found += Found(r.device.address, name, kind)
                    rows += row
                } else if (name.isNotEmpty() || found[i].name.isEmpty()) {
                    found[i] = Found(r.device.address, name, kind ?: found[i].kind)
                    rows[i] = row
                }
                adapter.notifyDataSetChanged()
            }
        }
        fun stop() = try {
            scanner.stopScan(callback)
        } catch (e: IllegalStateException) {   // Bluetooth was switched off
        }
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        } catch (e: IllegalStateException) {
            Ui.message(activity, "Bluetooth is off.")
            return
        }
        // When the screen is built again (rotation), the dialog goes without being dismissed: the
        // scan must still stop, or it would run on at full power and keep the old screen in memory.
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val onDestroy = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) stop() }
        lifecycle?.addObserver(onDestroy)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setAdapter(adapter) { _, i -> onFound(found[i]) }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener {
                stop()
                lifecycle?.removeObserver(onDestroy)
            }
            .show()
    }

    private companion object {
        const val EXAMPLE = "{\"service\": \"181a\", \"values\": [\n" +
            " {\"name\": \"temperature\", \"offset\": 6, \"type\": \"int16be\", \"scale\": 0.1, \"unit\": \"°C\"}\n]}"
    }
}
