package io.github.crackster.slgr

import android.content.Context
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * Asks a time server (NTP) how wrong the phone's clock is. Only when the user taps the button, and
 * only the server the user entered. The answer is kept until the next reboot.
 */
object NtpClock {
    private const val TRIES = 5
    private const val TIMEOUT_MS = 2000
    private const val SECONDS_1900_TO_1970 = 2_208_988_800L

    /** [toUtcNs]: add to t_ns to get UTC. [phoneErrorNs] = NTP time minus phone time at that moment. */
    class Result(val server: String, val toUtcNs: Long, val phoneErrorNs: Long, val roundTripNs: Long, val measuredNs: Long)

    /** Background thread. Takes the fastest of several answers, because it is the most exact one. */
    fun measure(server: String): Result {
        var best: Result? = null
        var error: IOException? = null
        val address = InetAddress.getByName(server)
        DatagramSocket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            repeat(TRIES) {
                try {
                    val result = ask(socket, address, server)
                    if (best.let { b -> b == null || result.roundTripNs < b.roundTripNs }) best = result
                } catch (e: IOException) {
                    error = e
                }
            }
        }
        return best ?: throw error ?: IOException("no answer")
    }

    private fun ask(socket: DatagramSocket, address: InetAddress, server: String): Result {
        val request = ByteArray(48)
        request[0] = 0x23   // version 4, client
        val mark = System.nanoTime()
        ByteBuffer.wrap(request).putLong(40, mark)   // the server repeats it, so we know the answer is ours
        val sent = SystemClock.elapsedRealtimeNanos()
        socket.send(DatagramPacket(request, request.size, address, 123))
        val packet = DatagramPacket(ByteArray(48), 48)
        socket.receive(packet)
        val received = SystemClock.elapsedRealtimeNanos()
        val phoneUtcNs = System.currentTimeMillis() * 1_000_000L
        val answer = ByteBuffer.wrap(packet.data)
        val kind = packet.data[0].toInt() and 7
        val stratum = packet.data[1].toInt() and 0xFF
        if (packet.length < 48 || kind != 4 || stratum !in 1..15 || answer.getLong(24) != mark) throw IOException("not a valid answer")
        val arrived = toUtcNs(answer.getLong(32))   // at the server
        val left = toUtcNs(answer.getLong(40))
        val roundTrip = (received - sent) - (left - arrived)
        // Assume both directions took equally long.
        val toUtc = (arrived + left) / 2 - (sent + received) / 2
        return Result(server, toUtc, received + toUtc - phoneUtcNs, roundTrip, received)
    }

    /** NTP counts seconds since 1900 (upper 32 bits) and fractions of 2^-32 s (lower 32 bits). */
    fun toUtcNs(ntp: Long): Long {
        var seconds = ntp ushr 32
        if (seconds < SECONDS_1900_TO_1970) seconds += 1L shl 32   // after the year 2036
        return (seconds - SECONDS_1900_TO_1970) * 1_000_000_000L + (((ntp and 0xFFFFFFFFL) * 1_000_000_000L) ushr 32)
    }

    // --------------------------------------------------------------- stored

    private fun prefs(context: Context) = context.getSharedPreferences("slgr", Context.MODE_PRIVATE)

    private fun bootCount(context: Context) =
        AndroidSettings.Global.getInt(context.contentResolver, AndroidSettings.Global.BOOT_COUNT, -1)

    fun save(context: Context, r: Result) {
        val json = JSONObject()
            .put("server", r.server)
            .put("elapsed_to_utc_offset_ns", r.toUtcNs)
            .put("phone_clock_error_ns", r.phoneErrorNs)
            .put("round_trip_ns", r.roundTripNs)
            .put("measured_elapsed_ns", r.measuredNs)
        prefs(context).edit().putString("ntp", json.toString()).putInt("ntp_boot", bootCount(context)).apply()
    }

    fun clear(context: Context) = prefs(context).edit().remove("ntp").apply()

    /** The last measurement for session.json, or null if there is none since the phone was switched on. */
    fun load(context: Context): JSONObject? {
        val text = prefs(context).getString("ntp", null) ?: return null
        if (prefs(context).getInt("ntp_boot", -2) != bootCount(context)) return null   // t_ns began again at 0
        return JSONObject(text)
    }
}
