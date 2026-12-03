package io.github.crackster.slgr

import java.io.ByteArrayOutputStream

/** The few parts of "protocol buffers" that Meshtastic radios need. */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun bytes(): ByteArray = out.toByteArray()

    private fun raw(x: Long) {
        var rest = x
        while (rest and 0x7FL.inv() != 0L) {
            out.write((rest and 0x7F or 0x80).toInt())
            rest = rest ushr 7
        }
        out.write(rest.toInt())
    }

    fun varint(field: Int, x: Long) = apply {
        raw((field shl 3).toLong())
        raw(x)
    }

    fun fixed32(field: Int, x: Int) = apply {
        raw((field shl 3 or 5).toLong())
        for (i in 0..3) out.write(x ushr 8 * i and 0xFF)
    }

    fun bytes(field: Int, data: ByteArray) = apply {
        raw((field shl 3 or 2).toLong())
        raw(data.size.toLong())
        out.write(data, 0, data.size)
    }
}

/** One field that was read: [number] for numbers, [data] for texts and messages. */
class ProtoField(val field: Int, val number: Long, val data: ByteArray?)

object Proto {
    /** Stops at the first thing it does not understand. */
    fun read(b: ByteArray): List<ProtoField> {
        val list = mutableListOf<ProtoField>()
        var at = 0
        fun varint(): Long? {
            var x = 0L
            var shift = 0
            while (at < b.size && shift < 64) {
                val c = Bytes.u8(b, at++)
                x = x or ((c and 0x7F).toLong() shl shift)
                if (c and 0x80 == 0) return x
                shift += 7
            }
            return null
        }
        while (at < b.size) {
            val tag = varint() ?: return list
            val field = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> list += ProtoField(field, varint() ?: return list, null)
                1 -> {
                    if (at + 8 > b.size) return list
                    list += ProtoField(field, Bytes.le(b, at, 8), null)
                    at += 8
                }
                2 -> {
                    val size = varint() ?: return list
                    if (size < 0 || size > b.size - at) return list
                    list += ProtoField(field, 0, b.copyOfRange(at, at + size.toInt()))
                    at += size.toInt()
                }
                5 -> {
                    if (at + 4 > b.size) return list
                    list += ProtoField(field, Bytes.le(b, at, 4), null)
                    at += 4
                }
                else -> return list
            }
        }
        return list
    }
}

/** Messages to and from a Meshtastic radio (mesh.proto). */
object MeshCodec {
    private const val BROADCAST = -1          // 0xFFFFFFFF = everybody
    private const val HOPS = 3L               // the usual limit
    private const val TEXT_MESSAGE = 1L
    private const val POSITION = 3L
    const val MAX_TEXT = 200                  // bytes; a packet takes 233 at most

    /** Asks the radio for its state; must be the first message. */
    fun wantConfig(id: Int): ByteArray = ProtoWriter().varint(3, id.toLong() and 0xFFFFFFFFL).bytes()

    fun text(text: String, channel: Int, packetId: Int): ByteArray = packet(TEXT_MESSAGE, cut(text), channel, packetId)

    fun position(lat: Double, lon: Double, altitude: Double?, utcSeconds: Long, channel: Int, packetId: Int): ByteArray {
        val p = ProtoWriter().fixed32(1, Math.round(lat * 1e7).toInt()).fixed32(2, Math.round(lon * 1e7).toInt())
        if (altitude != null) p.varint(3, Math.round(altitude))
        return packet(POSITION, p.fixed32(4, utcSeconds.toInt()).bytes(), channel, packetId)
    }

    private fun packet(port: Long, payload: ByteArray, channel: Int, packetId: Int): ByteArray {
        val data = ProtoWriter().varint(1, port).bytes(2, payload).bytes()
        val packet = ProtoWriter().fixed32(2, BROADCAST)
        if (channel != 0) packet.varint(3, channel.toLong())
        packet.bytes(4, data).fixed32(6, packetId).varint(9, HOPS)
        return ProtoWriter().bytes(1, packet.bytes()).bytes()
    }

    /** At most [MAX_TEXT] bytes, not in the middle of a character. */
    private fun cut(text: String): ByteArray {
        var t = text
        while (t.toByteArray().size > MAX_TEXT) t = t.dropLast(if (t.last().isLowSurrogate()) 2 else 1)
        return t.toByteArray()
    }

    /** The text of a received message, null if it is something else. */
    fun receivedText(fromRadio: ByteArray): String? {
        val packet = Proto.read(fromRadio).firstOrNull { it.field == 2 }?.data ?: return null
        val data = Proto.read(packet).firstOrNull { it.field == 4 }?.data ?: return null
        val fields = Proto.read(data)
        if (fields.firstOrNull { it.field == 1 }?.number != TEXT_MESSAGE) return null
        return fields.firstOrNull { it.field == 2 }?.data?.toString(Charsets.UTF_8)
    }

    /** Has the radio told everything after [wantConfig]? */
    fun isConfigComplete(fromRadio: ByteArray) = Proto.read(fromRadio).any { it.field == 7 }
}
