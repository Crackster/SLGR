package io.github.crackster.slgr

import org.json.JSONException
import org.json.JSONObject
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.RhinoException
import org.mozilla.javascript.ScriptableObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.mozilla.javascript.Context as JsContext

/**
 * The user's own decoder for a BLE device. Either JSON:
 *
 *   {"service": "181a", "values": [{"name": "temperature", "offset": 6, "type": "int16be", "scale": 0.1, "unit": "°C"}]}
 *
 * ("manufacturer": "0499" instead of "service" also works), or JavaScript:
 *
 *   function decode(data) { return {temperature: data.service["181a"][7] / 10}; }
 */
abstract class BleDecoder {
    /** Background thread. Empty if the advertisement does not fit. */
    abstract fun decode(a: Advert): List<Reading>

    companion object {
        /** Throws IllegalArgumentException with a reason the user can understand. */
        fun of(text: String): BleDecoder = if (text.trimStart().startsWith("{")) JsonDecoder(text) else JsDecoder(text)
    }
}

private class JsonDecoder(text: String) : BleDecoder() {
    private class Value(val name: String, val offset: Int, val type: String, val scale: Double, val add: Double, val unit: String)

    private val service: Int?
    private val manufacturer: Int?
    private val values: List<Value>

    init {
        try {
            val json = Json.parse(text)
            service = number(json.optString("service"))
            manufacturer = number(json.optString("manufacturer"))
            require((service == null) != (manufacturer == null)) { "\"service\" or \"manufacturer\" (hex) is needed" }
            val array = json.getJSONArray("values")
            values = List(array.length()) { i ->
                val v = array.getJSONObject(i)
                val value = Value(
                    Schema.fileName(v.getString("name")), v.getInt("offset"), v.getString("type").lowercase(),
                    v.optDouble("scale", 1.0), v.optDouble("add", 0.0), v.optString("unit"),
                )
                require(value.offset >= 0) { "offset must not be negative" }
                require(value.type in TYPES) { "unknown type ${value.type}; known: ${TYPES.keys.joinToString(", ")}" }
                value
            }
        } catch (e: JSONException) {
            throw IllegalArgumentException(e.message)
        }
    }

    private fun number(hex: String): Int? = if (hex.isEmpty()) null else
        hex.removePrefix("0x").toIntOrNull(16) ?: throw IllegalArgumentException("\"$hex\" is not a hex number")

    override fun decode(a: Advert): List<Reading> {
        val b = (if (service != null) a.service[service] else a.manufacturer[manufacturer]) ?: return emptyList()
        return values.mapNotNull { v ->
            val size = TYPES.getValue(v.type)
            if (v.offset > b.size - size) return@mapNotNull null
            val x = when {
                v.type.startsWith("float32") -> ByteBuffer.wrap(b, v.offset, 4)
                    .order(if (v.type.endsWith("be")) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN).float.toDouble()
                v.type.endsWith("be") -> Bytes.be(b, v.offset, size, v.type.startsWith("int")).toDouble()
                else -> Bytes.le(b, v.offset, size, v.type.startsWith("int")).toDouble()
            }
            if (x.isFinite()) Reading(v.name, x * v.scale + v.add, v.unit) else null
        }
    }

    private companion object {
        val TYPES: Map<String, Int> = LinkedHashMap<String, Int>().apply {
            put("uint8", 1)
            put("int8", 1)
            for (end in listOf("le", "be")) {
                for ((bits, size) in listOf(16 to 2, 24 to 3, 32 to 4)) {
                    put("uint$bits$end", size)
                    put("int$bits$end", size)
                }
                put("float32$end", 4)
            }
        }
    }
}

/** JavaScript in a box: it sees the bytes and nothing else, and is stopped if it takes too long. */
private class JsDecoder(text: String) : BleDecoder() {
    private val factory = object : ContextFactory() {
        override fun makeContext(): JsContext = super.makeContext().apply {
            optimizationLevel = -1                  // interpret: Android cannot load generated Java classes
            instructionObserverThreshold = STEP
            maximumInterpreterStackDepth = 200
            setClassShutter { false }               // no Java classes
        }

        override fun observeInstructionCount(cx: JsContext, count: Int) {
            val used = (cx.getThreadLocal(USED) as? Int ?: 0) + count
            cx.putThreadLocal(USED, used)
            if (used > MAX_INSTRUCTIONS) throw TooLong()
        }
    }

    private class TooLong : Error("takes too long")

    private val scope: ScriptableObject
    private val function: Function

    init {
        try {
            val cx = factory.enterContext()
            try {
                scope = cx.initSafeStandardObjects()
                cx.evaluateString(scope, text, "decoder", 1, null)
                function = ScriptableObject.getProperty(scope, "decode") as? Function
                    ?: throw IllegalArgumentException("there is no function decode(data)")
            } finally {
                JsContext.exit()
            }
        } catch (e: RhinoException) {
            throw IllegalArgumentException(e.message)
        } catch (e: TooLong) {
            throw IllegalArgumentException("the script takes too long")
        } catch (e: StackOverflowError) {
            throw IllegalArgumentException("the script is nested too deeply")
        } catch (e: OutOfMemoryError) {
            throw IllegalArgumentException("the script needs too much memory")
        }
    }

    @Synchronized
    override fun decode(a: Advert): List<Reading> {
        val cx = factory.enterContext()
        try {
            val data = cx.newObject(scope)
            fun put(name: String, parts: Map<Int, ByteArray>) {
                val all = cx.newObject(scope)
                for ((number, bytes) in parts) {
                    val list = cx.newArray(scope, Array<Any>(bytes.size) { Bytes.u8(bytes, it).toDouble() })
                    val key = "%04x".format(number)
                    val index = key.toIntOrNull()
                    // JavaScript takes the name "1234" for the number 1234, but not "0499".
                    if (index != null && index.toString() == key) ScriptableObject.putProperty(all, index, list)
                    else ScriptableObject.putProperty(all, key, list)
                }
                ScriptableObject.putProperty(data, name, all)
            }
            put("service", a.service)
            put("manufacturer", a.manufacturer)
            val result = function.call(cx, scope, scope, arrayOf(data)) as? ScriptableObject ?: return emptyList()
            return result.ids.take(MAX_VALUES).mapNotNull { id ->
                val value = if (id is Int) ScriptableObject.getProperty(result, id) else ScriptableObject.getProperty(result, id.toString())
                val x = (value as? Number)?.toDouble()
                if (x == null || !x.isFinite()) null else Reading(Schema.fileName(id.toString()), x)
            }
        } catch (e: RhinoException) {
            return emptyList()
        } catch (e: TooLong) {
            return emptyList()
        } catch (e: StackOverflowError) {
            return emptyList()
        } catch (e: OutOfMemoryError) {
            return emptyList()
        } finally {
            JsContext.exit()
        }
    }

    private companion object {
        const val USED = "used"
        const val STEP = 1000
        const val MAX_INSTRUCTIONS = 200_000
        const val MAX_VALUES = 50
    }
}
