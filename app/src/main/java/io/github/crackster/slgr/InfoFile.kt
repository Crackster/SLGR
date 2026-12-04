package io.github.crackster.slgr

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * session and notes: as JSON, or as a CSV table with the columns key and value. In the table, text
 * is always in quotes and numbers never, so nothing gets lost:
 *
 *   sensors.accel.samples,14337
 *   device_model,"Phone 1"
 */
object InfoFile {
    val NAMES = listOf("session", "notes")

    /** Which of the two formats this recording uses. */
    fun isCsv(session: File): Boolean = File(session, "session.csv").exists()

    fun write(session: File, name: String, json: JSONObject, asCsv: Boolean) {
        if (asCsv) {
            val text = StringBuilder("key,value\n")
            flatten("", json, text)
            replace(File(session, "$name.csv"), text.toString())
        } else {
            replace(File(session, "$name.json"), json.toString(2))
        }
    }

    /**
     * Writes a new file beside the old one and only then puts it in its place. If writing fails (full
     * storage, the app is stopped), the old file stays as it was: the one from START keeps the clock.
     */
    private fun replace(file: File, text: String) {
        val temp = File(file.path + ".tmp")
        try {
            FileOutputStream(temp).use {
                it.write(text.toByteArray())
                it.fd.sync()   // on the disk before the name points to it
            }
            if (!temp.renameTo(file)) throw IOException("cannot replace ${file.name}")
        } finally {
            temp.delete()   // only still there if something failed
        }
    }

    /** Empty if the file is missing or damaged. */
    fun read(session: File, name: String): JSONObject = try {
        val csv = File(session, "$name.csv")
        if (csv.exists()) unflatten(csv.readLines().drop(1)) else JSONObject(File(session, "$name.json").readText())
    } catch (e: IOException) {
        JSONObject()
    } catch (e: JSONException) {
        JSONObject()
    }

    private fun flatten(key: String, value: Any, out: StringBuilder) {
        fun path(part: Any) = if (key.isEmpty()) "$part" else "$key.$part"
        // A key with a comma or a quote (e.g. the name of a Bluetooth sensor) is in quotes too.
        val cell = if (',' in key || '"' in key) "\"" + key.replace("\"", "\"\"") + "\"" else key
        when (value) {
            is JSONObject -> for (k in value.keys()) flatten(path(k), value.get(k), out)
            is JSONArray -> for (i in 0 until value.length()) flatten(path(i), value.get(i), out)
            is String -> {
                val text = value.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ')
                out.append("$cell,\"$text\"\n")
            }
            else -> out.append("$cell,$value\n")   // number, true or false
        }
    }

    /** The opposite of [flatten], but lists become objects: nothing in the app needs them. */
    private fun unflatten(lines: List<String>): JSONObject {
        val root = JSONObject()
        for (line in lines) {
            val comma = keyEnd(line)
            if (comma < 0) continue   // half a row, after a crash
            val key = line.substring(0, comma)
            val path = (if (key.startsWith('"')) DataFile.split(key)[0] else key).split('.')
            var json = root
            for (part in path.dropLast(1)) json = json.optJSONObject(part) ?: JSONObject().also { json.put(part, it) }
            json.put(path.last(), value(line.substring(comma + 1)))
        }
        return root
    }

    /** Where the comma after the key is; the key may be in quotes. -1 = none. */
    private fun keyEnd(line: String): Int {
        if (!line.startsWith('"')) return line.indexOf(',')
        var i = 1
        while (i < line.length) {
            if (line[i] != '"') i++
            else if (line.getOrNull(i + 1) == '"') i += 2   // "" = a quote in the text
            else return if (line.getOrNull(i + 1) == ',') i + 1 else -1
        }
        return -1
    }

    private fun value(text: String): Any = when {
        text.startsWith('"') -> DataFile.split(text)[0]
        text == "true" || text == "false" -> text.toBoolean()
        else -> text.toLongOrNull() ?: text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: text
    }
}
