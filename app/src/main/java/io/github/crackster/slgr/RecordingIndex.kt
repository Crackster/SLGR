package io.github.crackster.slgr

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File

/** What the list needs to know about a recording. [seconds] -1 = not finished (crash). */
class RecordingItem(
    val session: File, val notes: Notes, val seconds: Long, val size: Long, val startMs: Long,
    val sensors: List<String>, val place: String,
) {
    /** session_20260102_153000 -> 2026-01-02 15:30:00 */
    val date: String get() = Regex("session_(....)(..)(..)_(..)(..)(..)").replace(session.name, "$1-$2-$3 $4:$5:$6")
    val title: String get() = notes.name.ifEmpty { date }

    fun matches(query: String): Boolean {
        val all = listOf(title, date, notes.tags, notes.note, place, session.name, sensors.joinToString(" ") { SensorKind.titleOf(it) + " " + it })
            .joinToString(" ").lowercase()
        return query.lowercase().split(' ').all { it in all }
    }
}

/**
 * Remembers the facts about each recording in a small database, so that the list opens fast. The
 * files stay the truth: if one changed, its entry is made again.
 */
object RecordingIndex {
    private const val VERSION = 1

    /** Background thread. Newest first. */
    @Synchronized
    fun load(context: Context): List<RecordingItem> {
        val sessions = SessionShare.sessions(context)
        val file = context.getDatabasePath("recordings.sqlite")
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS recordings (name TEXT PRIMARY KEY, signature TEXT, facts TEXT)")
            val known = HashMap<String, Pair<String, String>>()
            db.rawQuery("SELECT name, signature, facts FROM recordings", null).use { c ->
                while (c.moveToNext()) known[c.getString(0)] = c.getString(1) to c.getString(2)
            }
            for (gone in known.keys - sessions.map { it.name }.toSet()) db.delete("recordings", "name = ?", arrayOf(gone))
            return sessions.map { session ->
                val signature = signature(session)
                val old = known[session.name]
                val facts = if (old != null && old.first == signature) JSONObject(old.second) else {
                    facts(context, session).also {
                        val row = ContentValues()
                        row.put("name", session.name)
                        row.put("signature", signature)
                        row.put("facts", it.toString())
                        db.replace("recordings", null, row)
                    }
                }
                RecordingItem(
                    session, Notes(facts.optString("name"), facts.optString("tags"), facts.optString("note")),
                    facts.getLong("seconds"), facts.getLong("size"), facts.getLong("start_ms"),
                    facts.getString("sensors").split('|').filter { it.isNotEmpty() }, facts.getString("place"),
                )
            }
        } finally {
            db.close()
        }
    }

    private fun signature(session: File): String {
        val times = (session.listFiles() ?: emptyArray()).sortedBy { it.name }
            .filter { it.nameWithoutExtension in InfoFile.NAMES }.joinToString("-") { "${it.lastModified()}" }
        return "$VERSION-${session.lastModified()}-$times"
    }

    private fun facts(context: Context, session: File): JSONObject {
        val info = InfoFile.read(session, "session")
        val notes = Notes.load(session)
        val seconds = if (info.optBoolean("finished"))
            (info.optLong("stop_elapsed_ns") - info.optLong("start_elapsed_ns") - info.optLong("paused_ns")) / 1_000_000_000L
        else -1L
        val sensors = mutableListOf<String>()
        val json = info.optJSONObject("sensors") ?: JSONObject()
        for (name in json.keys()) if (json.getJSONObject(name).optLong("samples") > 0) sensors += name
        if (info.optLong("gps_fixes") > 0) sensors += "GPS"
        for (media in listOf("video", "photos", "audio")) if (info.has(media)) sensors += media
        for (table in listOf("wifi", "bluetooth", "ble")) if (DataFile.find(session, table) != null) sensors += table
        return JSONObject()
            .put("name", notes.name).put("tags", notes.tags).put("note", notes.note)
            .put("seconds", seconds)
            .put("size", SessionShare.size(session))
            .put("start_ms", info.optLong("start_utc_ms"))
            .put("sensors", sensors.joinToString("|"))
            .put("place", place(context, session))
    }

    /** From the first position in the file, so a hidden or rounded position stays that way. */
    private fun place(context: Context, session: File): String {
        class Found(val lat: Double, val lon: Double) : RuntimeException()
        val gps = DataFile.find(session, "gps") ?: return ""
        return try {
            DataFile.read(gps) { _, c ->
                val lat = c.getOrNull(2)?.toDoubleOrNull()
                val lon = c.getOrNull(3)?.toDoubleOrNull()
                if (lat != null && lon != null) throw Found(lat, lon)
            }
            ""
        } catch (e: Found) {
            PlaceNames.label(context, e.lat, e.lon)
        } catch (e: java.io.IOException) {
            ""
        }
    }
}
