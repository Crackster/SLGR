package io.github.crackster.slgr

import org.json.JSONObject
import java.io.File

/** What the user writes about a recording: notes.json or notes.csv. Does not exist until something is written. */
class Notes(val name: String = "", val tags: String = "", val note: String = "") {

    /** "road, rain" -> ["road", "rain"] */
    fun tagList(): List<String> = tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun save(session: File, asCsv: Boolean) {
        val json = JSONObject().put("name", name).put("tags", tags).put("note", note)
        InfoFile.write(session, "notes", json, asCsv)
    }

    companion object {
        fun load(session: File): Notes {
            val json = InfoFile.read(session, "notes")
            return Notes(json.optString("name"), json.optString("tags"), json.optString("note"))
        }
    }
}
