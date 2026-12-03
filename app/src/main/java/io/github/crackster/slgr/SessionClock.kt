package io.github.crackster.slgr

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Turns t_ns (since boot) into the times of exports and streams. Uses the NTP time if it was
 * measured, else the phone's clock.
 *
 * [textZone] null = no readable time column.
 */
class SessionClock(val startNs: Long, private val toUtcNs: Long, textZone: ZoneId? = null) {
    private val format =
        textZone?.let { DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).withZone(it) }
    val hasText = format != null

    /** UTC, ns since 1970 */
    fun timeNs(t: Long): Long = t + toUtcNs

    fun seconds(t: Long): Double = (t - startNs) / 1e9

    fun text(t: Long): String {
        val utc = timeNs(t)
        return format?.format(Instant.ofEpochSecond(Math.floorDiv(utc, 1_000_000_000L), Math.floorMod(utc, 1_000_000_000L))) ?: ""
    }

    /** The columns that exports put in front of each row. */
    val header: List<String> = listOf("time") + (if (hasText) listOf("time_text") else emptyList()) + "seconds_elapsed"

    fun cells(t: Long): List<String> {
        val seconds = "%.9f".format(Locale.US, seconds(t))
        return if (hasText) listOf(timeNs(t).toString(), text(t), seconds) else listOf(timeNs(t).toString(), seconds)
    }

    companion object {
        /** [info] = session.json */
        fun of(info: JSONObject, textZone: ZoneId? = null): SessionClock {
            val phone = info.optLong("elapsed_to_utc_offset_ns")
            val ntp = info.optJSONObject("ntp")?.optLong("elapsed_to_utc_offset_ns") ?: 0L
            return SessionClock(info.optLong("start_elapsed_ns"), if (ntp != 0L) ntp else phone, textZone)
        }
    }
}
