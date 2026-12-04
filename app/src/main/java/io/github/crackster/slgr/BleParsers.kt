package io.github.crackster.slgr

import android.os.SystemClock

/** One value of a BLE sensor. */
class Reading(val quantity: String, val value: Double, val unit: String = "")

/** What one BLE advertisement says. Keys: manufacturer number and 16-bit service number. */
class Advert(val address: String, val manufacturer: Map<Int, ByteArray>, val service: Map<Int, ByteArray>)

/** Little helpers for bytes. [at] = offset. */
object Bytes {
    fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF

    /** [size] bytes, lowest first. */
    fun le(b: ByteArray, at: Int, size: Int, signed: Boolean = false): Long {
        var x = 0L
        for (i in size - 1 downTo 0) x = x shl 8 or u8(b, at + i).toLong()
        return if (signed) sign(x, size) else x
    }

    /** [size] bytes, highest first. */
    fun be(b: ByteArray, at: Int, size: Int, signed: Boolean = false): Long {
        var x = 0L
        for (i in 0 until size) x = x shl 8 or u8(b, at + i).toLong()
        return if (signed) sign(x, size) else x
    }

    private fun sign(x: Long, size: Int): Long = if (x shr (8 * size - 1) and 1 == 1L) x - (1L shl 8 * size) else x

    private const val DIGITS = "0123456789abcdef"

    /** 2 bytes -> "0aff". Without String.format, which is slow for many short texts. */
    fun toHex(b: ByteArray): String {
        val text = CharArray(b.size * 2)
        for (i in b.indices) {
            val v = b[i].toInt() and 0xFF
            text[2 * i] = DIGITS[v shr 4]
            text[2 * i + 1] = DIGITS[v and 15]
        }
        return String(text)
    }

    /** "0A ff" -> 2 bytes; null if it is not hex. */
    fun hex(text: String): ByteArray? {
        val t = text.filter { !it.isWhitespace() && it != ':' }
        if (t.length % 2 != 0 || t.any { Character.digit(it, 16) < 0 }) return null
        return ByteArray(t.length / 2) { t.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}

/** Advertisements of common sensors: RuuviTag, Xiaomi and its free firmwares, BTHome. */
object BleParsers {
    const val RUUVI = 0x0499
    const val BTHOME = 0xFCD2
    const val XIAOMI = 0xFE95
    const val ATC = 0x181A
    val SERVICES = listOf(BTHOME, XIAOMI, ATC)

    /** Empty if it is unknown, damaged, or encrypted without the right [key]. */
    fun parse(a: Advert, key: ByteArray? = null): List<Reading> = try {
        a.manufacturer[RUUVI]?.let { ruuvi(it) } ?: a.service[BTHOME]?.let { bthome(it, a.address, key) }
            ?: a.service[ATC]?.let { atc(it) } ?: a.service[XIAOMI]?.let { xiaomi(it, a.address, key) } ?: emptyList()
    } catch (e: RuntimeException) {   // shorter than promised
        emptyList()
    }

    // --------------------------------------------------------------- Ruuvi

    fun ruuvi(b: ByteArray): List<Reading> = when (Bytes.u8(b, 0)) {
        3 -> ruuvi3(b)
        5 -> ruuvi5(b)
        else -> emptyList()
    }

    private fun ruuvi3(b: ByteArray): List<Reading> {
        val degrees = (Bytes.u8(b, 2) and 0x7F) + Bytes.u8(b, 3) / 100.0
        return listOf(
            Reading("temperature", if (Bytes.u8(b, 2) and 0x80 != 0) -degrees else degrees, "°C"),
            Reading("humidity", Bytes.u8(b, 1) * 0.5, "%"),
            Reading("pressure", (Bytes.be(b, 4, 2) + 50_000) / 100.0, "hPa"),
            Reading("acceleration_x", Bytes.be(b, 6, 2, true) / 1000.0, "g"),
            Reading("acceleration_y", Bytes.be(b, 8, 2, true) / 1000.0, "g"),
            Reading("acceleration_z", Bytes.be(b, 10, 2, true) / 1000.0, "g"),
            Reading("battery_voltage", Bytes.be(b, 12, 2) / 1000.0, "V"),
        )
    }

    private fun ruuvi5(b: ByteArray): List<Reading> {
        val list = mutableListOf<Reading>()
        fun signed(at: Int, name: String, factor: Double, unit: String) {
            val x = Bytes.be(b, at, 2, true)
            if (x != -32768L) list += Reading(name, x * factor, unit)
        }
        signed(1, "temperature", 0.005, "°C")
        Bytes.be(b, 3, 2).let { if (it != 65535L) list += Reading("humidity", it * 0.0025, "%") }
        Bytes.be(b, 5, 2).let { if (it != 65535L) list += Reading("pressure", (it + 50_000) / 100.0, "hPa") }
        signed(7, "acceleration_x", 0.001, "g")
        signed(9, "acceleration_y", 0.001, "g")
        signed(11, "acceleration_z", 0.001, "g")
        val power = Bytes.be(b, 13, 2).toInt()
        if (power shr 5 != 2047) list += Reading("battery_voltage", 1.6 + (power shr 5) / 1000.0, "V")
        if (power and 31 != 31) list += Reading("tx_power", -40.0 + 2 * (power and 31), "dBm")
        Bytes.u8(b, 15).let { if (it != 255) list += Reading("movement_counter", it.toDouble()) }
        Bytes.be(b, 16, 2).let { if (it != 65535L) list += Reading("measurement_sequence", it.toDouble()) }
        return list
    }

    // -------------------------------------------- free firmware for Xiaomi

    /** "atc1441" (13 bytes, highest byte first) and "custom" (15 bytes, lowest first). */
    fun atc(b: ByteArray): List<Reading> = when {
        b.size == 13 -> listOf(
            Reading("temperature", Bytes.be(b, 6, 2, true) / 10.0, "°C"),
            Reading("humidity", Bytes.u8(b, 8).toDouble(), "%"),
            Reading("battery", Bytes.u8(b, 9).toDouble(), "%"),
            Reading("battery_voltage", Bytes.be(b, 10, 2) / 1000.0, "V"),
        )
        b.size >= 15 -> listOf(
            Reading("temperature", Bytes.le(b, 6, 2, true) / 100.0, "°C"),
            Reading("humidity", Bytes.le(b, 8, 2) / 100.0, "%"),
            Reading("battery", Bytes.u8(b, 12).toDouble(), "%"),
            Reading("battery_voltage", Bytes.le(b, 10, 2) / 1000.0, "V"),
        )
        else -> emptyList()
    }

    // -------------------------------------------------------------- Xiaomi

    /** MiBeacon. Encrypted ones need the key of the device ("bind key"). */
    fun xiaomi(b: ByteArray, address: String, key: ByteArray?): List<Reading> {
        val control = Bytes.le(b, 0, 2).toInt()
        if (control and 0x40 == 0) return emptyList()   // no values in it
        var at = 5
        var mac = Bytes.hex(address)?.reversedArray() ?: ByteArray(6)   // lowest byte first
        if (control and 0x10 != 0) {
            mac = b.copyOfRange(at, at + 6)
            at += 6
        }
        if (control and 0x20 != 0) {
            val capability = Bytes.u8(b, at)
            at += if (capability and 0x20 != 0) 3 else 1   // with the two bytes "I/O capability"
        }
        if (control and 0x08 == 0) return xiaomiObjects(b.copyOfRange(at, b.size))
        if (key == null || key.size != 16) return emptyList()
        val end = b.size - 7   // counter (3), tag (4)
        val nonce = mac + b.copyOfRange(2, 5) + b.copyOfRange(end, end + 3)
        val plain = AesCcm.decrypt(key, nonce, b.copyOfRange(at, end), b.copyOfRange(end + 3, b.size), byteArrayOf(0x11))
        return if (plain == null) emptyList() else xiaomiObjects(plain)
    }

    private fun xiaomiObjects(b: ByteArray): List<Reading> {
        val list = mutableListOf<Reading>()
        var at = 0
        while (at + 3 <= b.size) {
            val id = Bytes.le(b, at, 2).toInt()
            val size = Bytes.u8(b, at + 2)
            at += 3
            if (at + size > b.size) break
            fun u(n: Int = size, from: Int = 0) = Bytes.le(b, at + from, n).toDouble()
            fun s(n: Int = size, from: Int = 0) = Bytes.le(b, at + from, n, true).toDouble()
            if (size in 1..4) when (id) {
                0x1004 -> list += Reading("temperature", s() / 10, "°C")
                0x1006 -> list += Reading("humidity", u() / 10, "%")
                0x1007 -> list += Reading("illuminance", u(), "lx")
                0x1008 -> list += Reading("moisture", u(), "%")
                0x1009 -> list += Reading("conductivity", u(), "µS/cm")
                0x100A -> list += Reading("battery", u(1), "%")
                0x100D -> if (size == 4) {
                    list += Reading("temperature", s(2) / 10, "°C")
                    list += Reading("humidity", u(2, 2) / 10, "%")
                }
                0x1010 -> list += Reading("formaldehyde", u() / 100, "mg/m³")
                0x1012 -> list += Reading("switch", u(1))
                0x000F -> {
                    list += Reading("motion", 1.0)
                    if (size == 3) list += Reading("illuminance", u(), "lx")
                }
                0x1017 -> list += Reading("no_motion", u(), "s")
                0x1018 -> list += Reading("light", u(1))
                0x1019 -> list += Reading("door", u(1))
            }
            at += size
        }
        return list
    }

    // -------------------------------------------------------------- BTHome

    private class Kind(val name: String, val unit: String, val size: Int, val factor: Double, val signed: Boolean = false)

    private val KINDS: Map<Int, Kind> = HashMap<Int, Kind>().apply {
        fun u(id: Int, size: Int, factor: Double, name: String, unit: String = "") { put(id, Kind(name, unit, size, factor)) }
        fun s(id: Int, size: Int, factor: Double, name: String, unit: String = "") { put(id, Kind(name, unit, size, factor, true)) }
        u(0x00, 1, 1.0, "packet_id")
        u(0x01, 1, 1.0, "battery", "%")
        s(0x02, 2, 0.01, "temperature", "°C"); s(0x45, 2, 0.1, "temperature", "°C")
        s(0x57, 1, 1.0, "temperature", "°C"); s(0x58, 1, 0.35, "temperature", "°C")
        u(0x03, 2, 0.01, "humidity", "%"); u(0x2E, 1, 1.0, "humidity", "%")
        u(0x04, 3, 0.01, "pressure", "hPa")
        u(0x05, 3, 0.01, "illuminance", "lx")
        u(0x06, 2, 0.01, "mass", "kg"); u(0x07, 2, 0.01, "mass", "lb")
        s(0x08, 2, 0.01, "dewpoint", "°C")
        u(0x09, 1, 1.0, "count"); u(0x3D, 2, 1.0, "count"); u(0x3E, 4, 1.0, "count")
        s(0x59, 1, 1.0, "count"); s(0x5A, 2, 1.0, "count"); s(0x5B, 4, 1.0, "count")
        u(0x0A, 3, 0.001, "energy", "kWh"); u(0x4D, 4, 0.001, "energy", "kWh")
        u(0x0B, 3, 0.01, "power", "W"); s(0x5C, 4, 0.01, "power", "W")
        u(0x0C, 2, 0.001, "voltage", "V"); u(0x4A, 2, 0.1, "voltage", "V")
        u(0x0D, 2, 1.0, "pm2_5", "µg/m³"); u(0x0E, 2, 1.0, "pm10", "µg/m³")
        u(0x12, 2, 1.0, "co2", "ppm"); u(0x13, 2, 1.0, "tvoc", "µg/m³")
        u(0x14, 2, 0.01, "moisture", "%"); u(0x2F, 1, 1.0, "moisture", "%")
        s(0x3F, 2, 0.1, "rotation", "°")
        u(0x40, 2, 1.0, "distance", "mm"); u(0x41, 2, 0.1, "distance", "m")
        u(0x42, 3, 0.001, "duration", "s")
        u(0x43, 2, 0.001, "current", "A"); s(0x5D, 2, 0.001, "current", "A")
        u(0x44, 2, 0.01, "speed", "m/s"); s(0x62, 4, 1e-6, "speed", "m/s")
        u(0x46, 1, 0.1, "uv_index")
        u(0x47, 2, 0.1, "volume", "L"); u(0x48, 2, 1.0, "volume", "mL"); u(0x4E, 4, 0.001, "volume", "L")
        u(0x55, 4, 0.001, "volume_storage", "L")
        u(0x49, 2, 0.001, "volume_flow_rate", "m³/h")
        u(0x4B, 3, 0.001, "gas", "m³"); u(0x4C, 4, 0.001, "gas", "m³")
        u(0x4F, 4, 0.001, "water", "L")
        u(0x50, 4, 1.0, "timestamp", "s")
        u(0x51, 2, 0.001, "acceleration", "m/s²"); s(0x63, 4, 1e-6, "acceleration", "m/s²")
        u(0x52, 2, 0.001, "gyroscope", "°/s")
        u(0x56, 2, 1.0, "conductivity", "µS/cm")
        u(0x5E, 2, 0.01, "direction", "°")
        u(0x5F, 2, 0.1, "precipitation", "mm")
        u(0x60, 1, 1.0, "channel")
        u(0x61, 2, 1.0, "rotational_speed", "rpm")
        u(0x64, 1, 1.0, "light_level"); u(0x65, 1, 1.0, "settling"); u(0x67, 1, 1.0, "progress", "%")
        u(0x66, 2, 0.01, "frequency", "Hz")
        u(0xF0, 2, 1.0, "device_type"); u(0xF1, 4, 1.0, "firmware"); u(0xF2, 3, 1.0, "firmware")
        val yesNo = mapOf(
            0x0F to "generic", 0x10 to "power_on", 0x11 to "opening", 0x15 to "battery_low", 0x16 to "battery_charging",
            0x17 to "carbon_monoxide", 0x18 to "cold", 0x19 to "connectivity", 0x1A to "door", 0x1B to "garage_door",
            0x1C to "gas_detected", 0x1D to "heat", 0x1E to "light_detected", 0x1F to "lock", 0x20 to "moisture_detected",
            0x21 to "motion", 0x22 to "moving", 0x23 to "occupancy", 0x24 to "plug", 0x25 to "presence", 0x26 to "problem",
            0x27 to "running", 0x28 to "safety", 0x29 to "smoke", 0x2A to "sound", 0x2B to "tamper", 0x2C to "vibration",
            0x2D to "window",
        )
        for ((id, name) in yesNo) u(id, 1, 1.0, name)
        u(0x3A, 1, 1.0, "button"); u(0x3C, 2, 1.0, "dimmer")
    }

    /** Nothing that was measured. */
    private val NOT_LOGGED = setOf("packet_id", "device_type", "firmware")

    fun bthome(b: ByteArray, address: String, key: ByteArray?): List<Reading> {
        val info = Bytes.u8(b, 0)
        if (info shr 5 != 2) return emptyList()   // other version
        if (info and 1 == 0) return bthomeObjects(b.copyOfRange(1, b.size))
        val mac = Bytes.hex(address)
        if (key == null || key.size != 16 || mac == null || mac.size != 6) return emptyList()
        val end = b.size - 8   // counter (4), tag (4)
        val nonce = mac + byteArrayOf(0xD2.toByte(), 0xFC.toByte(), b[0]) + b.copyOfRange(end, end + 4)
        val plain = AesCcm.decrypt(key, nonce, b.copyOfRange(1, end), b.copyOfRange(end + 4, b.size))
        return if (plain == null) emptyList() else bthomeObjects(plain)
    }

    private fun bthomeObjects(b: ByteArray): List<Reading> {
        val list = mutableListOf<Reading>()
        val seen = HashMap<String, Int>()
        var at = 0
        while (at < b.size) {
            val id = Bytes.u8(b, at++)
            if (id == 0x53 || id == 0x54) {   // text, raw: not numbers
                if (at >= b.size) break
                at += 1 + Bytes.u8(b, at)
                continue
            }
            if (id == 0x3B) {   // command: length in the low 5 bits
                if (at >= b.size) break
                at += 1 + (Bytes.u8(b, at) and 31)
                continue
            }
            val kind = KINDS[id] ?: break   // unknown, so its length is unknown too
            if (at + kind.size > b.size) break
            val value = Bytes.le(b, at, kind.size, kind.signed) * kind.factor
            at += kind.size
            if (kind.name in NOT_LOGGED) continue
            val n = (seen[kind.name] ?: 0) + 1   // e.g. two temperatures
            seen[kind.name] = n
            list += Reading(if (n == 1) kind.name else "${kind.name}_$n", value, kind.unit)
        }
        return list
    }
}

/**
 * Notifications of heart rate belts, cycling sensors and power meters (standard services).
 * [nowMs] = a clock in ms for "how long without a new revolution".
 */
class GattParser(private val wheelMm: Double, private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    /** The last revolution event: counter, its time (1/1024 or 1/2048 s) and when it arrived ([atMs]). */
    private class Turns(val count: Long, val time: Long, val atMs: Long)

    /** By service and counter: speed/cadence sensors and power meters count the wheel time in different units. */
    private val last = HashMap<String, Turns>()

    /** [characteristic] = its 16-bit number. */
    fun parse(characteristic: Int, b: ByteArray): List<Reading> = try {
        when (characteristic) {
            HEART_RATE -> heartRate(b)
            CSC -> cycling(b)
            POWER -> power(b)
            else -> emptyList()
        }
    } catch (e: IndexOutOfBoundsException) {
        emptyList()
    }

    private fun heartRate(b: ByteArray): List<Reading> {
        val flags = Bytes.u8(b, 0)
        val wide = flags and 1 != 0
        val list = mutableListOf(Reading("heart_rate", if (wide) Bytes.le(b, 1, 2).toDouble() else Bytes.u8(b, 1).toDouble(), "bpm"))
        var at = if (wide) 3 else 2
        if (flags and 8 != 0) {
            list += Reading("energy", Bytes.le(b, at, 2).toDouble(), "kJ")
            at += 2
        }
        if (flags and 16 != 0) while (at + 2 <= b.size) {
            list += Reading("rr_interval", Bytes.le(b, at, 2) / 1.024, "ms")
            at += 2
        }
        return list
    }

    private fun cycling(b: ByteArray): List<Reading> {
        val flags = Bytes.u8(b, 0)
        val list = mutableListOf<Reading>()
        var at = 1
        if (flags and 1 != 0) {
            wheel(list, "csc_wheel", Bytes.le(b, at, 4), Bytes.le(b, at + 4, 2), 1024.0)
            at += 6
        }
        if (flags and 2 != 0) rpm("csc_crank", Bytes.le(b, at, 2), 16, Bytes.le(b, at + 2, 2), 1024.0)?.let { list += Reading("cadence", it, "rpm") }
        return list
    }

    private fun power(b: ByteArray): List<Reading> {
        val flags = Bytes.le(b, 0, 2).toInt()
        val list = mutableListOf(Reading("power", Bytes.le(b, 2, 2, true).toDouble(), "W"))
        var at = 4
        if (flags and 1 != 0) at += 1    // pedal balance
        if (flags and 4 != 0) at += 2    // torque
        if (flags and 16 != 0) {
            wheel(list, "power_wheel", Bytes.le(b, at, 4), Bytes.le(b, at + 4, 2), 2048.0)
            at += 6
        }
        if (flags and 32 != 0) rpm("power_crank", Bytes.le(b, at, 2), 16, Bytes.le(b, at + 2, 2), 1024.0)?.let { list += Reading("cadence", it, "rpm") }
        return list
    }

    private fun wheel(list: MutableList<Reading>, name: String, count: Long, time: Long, ticks: Double) {
        val rpm = rpm(name, count, 32, time, ticks) ?: return
        list += Reading("wheel_rpm", rpm, "rpm")
        list += Reading("speed", rpm / 60 * wheelMm / 1000, "m/s")
    }

    /**
     * From two counters that begin again at 0 after their largest value. Null = nothing to say yet.
     *
     * Sensors send about once per second, also when no revolution was completed since the last
     * message (below 60 rpm): then count and time are the same as before, which means "no news", not
     * "stopped". Only after [STOPPED_MS] without a new revolution is it 0.
     */
    private fun rpm(name: String, count: Long, bits: Int, time: Long, ticks: Double): Double? {
        val now = nowMs()
        val old = last[name]
        if (old != null && count == old.count && time == old.time)
            return if (now - old.atMs >= STOPPED_MS) 0.0 else null
        last[name] = Turns(count, time, now)
        // The time counter goes round every 64 s (32 s in 1/2048 s): after a longer stop the time in between is unknown.
        if (old == null || now - old.atMs >= (1L shl 16) * 900 / ticks) return null
        val turns = Math.floorMod(count - old.count, 1L shl bits)
        val dt = Math.floorMod(time - old.time, 1L shl 16)
        return if (dt == 0L) null else turns * 60 * ticks / dt
    }

    companion object {
        private const val STOPPED_MS = 3000L
        const val HEART_RATE = 0x2A37
        const val CSC = 0x2A5B
        const val POWER = 0x2A63
        /** service -> characteristic */
        val SERVICES = mapOf(0x180D to HEART_RATE, 0x1816 to CSC, 0x1818 to POWER)
    }
}
