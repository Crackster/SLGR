package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.util.Log
import java.util.UUID

/**
 * A lasting connection to one BLE device. Android can only do one thing at a time with it, so
 * everything waits in a queue. All work happens on the thread of [handler].
 */
@SuppressLint("MissingPermission")   // checked before the service is started
abstract class BleLink(private val context: Context, val address: String, protected val handler: Handler) {

    private var gatt: BluetoothGatt? = null
    private val queue = ArrayDeque<(BluetoothGatt) -> Boolean>()   // false = cannot be done
    private var busy = false
    private var closed = false

    /** The connection is ready: queue what to do first. */
    protected abstract fun onReady(gatt: BluetoothGatt)
    protected abstract fun onData(characteristic: UUID, data: ByteArray, wasRead: Boolean)
    protected abstract fun onState(text: String)

    fun open() { handler.post(::connect) }

    fun close() {
        handler.post {
            closed = true
            handler.removeCallbacks(reconnect)
            handler.removeCallbacks(giveUp)
            queue.clear()
            gatt?.disconnect()
            gatt?.close()
            gatt = null
        }
    }

    private val reconnect = Runnable { connect() }

    private fun connect() {
        if (closed || gatt != null) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onState("Bluetooth is off")
            handler.postDelayed(reconnect, 10_000)
            return
        }
        onState("Connecting ...")
        try {
            gatt = adapter.getRemoteDevice(address).connectGatt(
                context, false, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
            )
        } catch (e: RuntimeException) {   // not an address, or not allowed
            Log.w("SLGR", "ble", e)
            onState(e.message ?: "Cannot connect")
        }
    }

    private fun lost(text: String) {
        handler.removeCallbacks(giveUp)
        queue.clear()
        busy = false
        gatt?.close()
        gatt = null
        if (closed) return
        onState(text)
        handler.removeCallbacks(reconnect)
        handler.postDelayed(reconnect, 5_000)
    }

    // --------------------------------------------------------------- queue

    private fun add(work: (BluetoothGatt) -> Boolean) {
        queue.addLast(work)
        next()
    }

    private fun next() {
        val g = gatt ?: return
        if (busy) return
        val work = queue.removeFirstOrNull() ?: return
        busy = true
        handler.postDelayed(giveUp, 15_000)   // e.g. while the user types a pairing code, it takes long
        if (!work(g)) done()
    }

    private fun done(of: BluetoothGatt? = gatt) {
        if (of !== gatt) return   // of an earlier connection
        handler.removeCallbacks(giveUp)
        busy = false
        next()
    }

    private val giveUp = Runnable { done() }

    private fun find(g: BluetoothGatt, service: UUID, characteristic: UUID): BluetoothGattCharacteristic? =
        g.getService(service)?.getCharacteristic(characteristic)

    protected fun mtu(size: Int) = add { it.requestMtu(size) }

    @Suppress("DEPRECATION")   // the new calls do not exist before Android 13
    protected fun subscribe(service: UUID, characteristic: UUID) = add { g ->
        val c = find(g, service, characteristic)
        val d = c?.getDescriptor(CONFIG)
        if (c == null || d == null || !g.setCharacteristicNotification(c, true)) false
        else {
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }
    }

    protected fun read(service: UUID, characteristic: UUID) = add { g ->
        find(g, service, characteristic)?.let { g.readCharacteristic(it) } ?: false
    }

    @Suppress("DEPRECATION")
    protected fun write(service: UUID, characteristic: UUID, data: ByteArray) = add { g ->
        val c = find(g, service, characteristic)
        if (c == null) false
        else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = data
            g.writeCharacteristic(c)
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (g !== gatt) return
            if (state == BluetoothProfile.STATE_CONNECTED) {
                onState("Connected")
                g.discoverServices()
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) lost("Not in reach ($status)")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) onReady(g) else g.disconnect()
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = done(g)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = done(g)
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) onState("Writing failed ($status)")
            done(g)
        }

        @Deprecated("Deprecated in Java")   // Android 13 and newer call this one, too
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val data = c.value
            done(g)
            if (status == BluetoothGatt.GATT_SUCCESS && data != null) onData(c.uuid, data, true)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { onData(c.uuid, it.copyOf(), false) }
        }
    }

    companion object {
        private val CONFIG: UUID = uuid(0x2902)

        /** 0x180D -> 0000180d-0000-1000-8000-00805f9b34fb */
        fun uuid(short: Int): UUID = UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(short))

        /** The 16-bit number of a standard UUID, null for others. */
        fun short(uuid: UUID): Int? =
            if (uuid == uuid((uuid.mostSignificantBits ushr 32).toInt())) (uuid.mostSignificantBits ushr 32).toInt() else null
    }
}

/** A heart rate belt, cycling sensor or power meter. */
class GattSensor(
    context: Context, address: String, handler: Handler, wheelMm: Double,
    private val onReadings: (List<Reading>) -> Unit, private val showState: (String) -> Unit,
) : BleLink(context, address, handler) {
    private val parser = GattParser(wheelMm)

    override fun onReady(gatt: BluetoothGatt) {
        var found = false
        for ((service, characteristic) in GattParser.SERVICES) {
            if (gatt.getService(uuid(service)) == null) continue
            found = true
            subscribe(uuid(service), uuid(characteristic))
        }
        if (!found) onState("No heart rate, speed, cadence or power in this device")
    }

    override fun onData(characteristic: UUID, data: ByteArray, wasRead: Boolean) {
        val list = parser.parse(short(characteristic) ?: return, data)
        if (list.isNotEmpty()) onReadings(list)
    }

    override fun onState(text: String) = showState(text)
}

/** A Meshtastic radio: sends texts and positions over it. See MeshCodec. */
class Meshtastic(
    context: Context, address: String, handler: Handler, private val channel: Int, private val showState: (String) -> Unit,
) : BleLink(context, address, handler) {
    private var ready = false
    private var sent = 0
    private val waiting = ArrayDeque<ByteArray>()

    fun sendText(text: String) = send { MeshCodec.text(text, channel, it) }

    fun sendPosition(lat: Double, lon: Double, altitude: Double?, utcSeconds: Long) =
        send { MeshCodec.position(lat, lon, altitude, utcSeconds, channel, it) }

    private fun send(make: (Int) -> ByteArray) {
        handler.post {
            val id = random.nextInt()
            if (waiting.size >= MAX_WAITING) waiting.removeFirst()
            waiting.addLast(make(id))
            sendWaiting()
        }
    }

    private fun sendWaiting() {
        if (!ready) return
        while (true) {
            write(SERVICE, TO_RADIO, waiting.removeFirstOrNull() ?: break)
            sent++
        }
        if (sent > 0) showState("Connected · $sent messages sent")
    }

    override fun onReady(gatt: BluetoothGatt) {
        if (gatt.getService(SERVICE) == null) {
            onState("This is not a Meshtastic radio")
            return
        }
        mtu(512)
        write(SERVICE, TO_RADIO, MeshCodec.wantConfig(random.nextInt()))
        read(SERVICE, FROM_RADIO)   // and again until it is empty, see onData
        subscribe(SERVICE, FROM_NUM)
    }

    override fun onData(characteristic: UUID, data: ByteArray, wasRead: Boolean) {
        if (characteristic == FROM_NUM) {   // there is something new
            read(SERVICE, FROM_RADIO)
            return
        }
        if (data.isEmpty()) return
        if (MeshCodec.isConfigComplete(data)) {
            ready = true
            onState("Connected")
            sendWaiting()
        }
        read(SERVICE, FROM_RADIO)
    }

    override fun onState(text: String) {
        if (text != "Connected") ready = false
        showState(text)
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
        private val TO_RADIO: UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
        private val FROM_RADIO: UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
        private val FROM_NUM: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
        private const val MAX_WAITING = 20
        private val random = java.security.SecureRandom()
    }
}
