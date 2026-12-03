package io.github.crackster.slgr

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException

/** Connections to the addresses the user entered, and to nothing else. */
object Net {
    private const val TIMEOUT_MS = 8000
    private const val MDNS_PORT = 5353
    private const val MDNS_TRIES = 3

    /** Background thread. The status the server answered with; throws IOException if it did not. */
    fun post(url: String, headers: List<Pair<String, String>>, body: String): Int {
        val address = URI(url.trim())
        val host = address.host ?: throw IOException("not a complete address")
        // Only http: a certificate belongs to the name, not to the number.
        val target = if (address.scheme == "http" && host.endsWith(".local", ignoreCase = true)) withHost(url.trim(), host, resolve(host)) else url.trim()
        val c = URL(target).openConnection() as? HttpURLConnection ?: throw IOException("the address must begin with http:// or https://")
        try {
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false   // never to another place than the user's
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", "SLGR")
            // Simple servers close after each answer although Android wants to use the connection again.
            if (address.scheme == "http") c.setRequestProperty("Connection", "close")
            if (target != url.trim()) c.setRequestProperty("Host", if (address.port > 0) "$host:${address.port}" else host)
            for ((name, value) in headers) c.setRequestProperty(name, value)
            val bytes = body.toByteArray()
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            return c.responseCode
        } finally {
            c.disconnect()
        }
    }

    /** "Name: value" per line; throws IllegalArgumentException if a line is something else. */
    fun headers(text: String): List<Pair<String, String>> = text.lines().filter { it.isNotBlank() }.map { line ->
        val name = line.substringBefore(':', "").trim()
        require(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it in "-_" }) { "Headers look like this: Name: value" }
        name to line.substringAfter(':').trim()
    }

    fun withHost(url: String, host: String, address: InetAddress): String {
        val text = address.hostAddress ?: return url
        // An IPv6 address needs brackets in a URL: http://[fe80::1]:8080/
        return url.replaceFirst(host, if (address is Inet6Address) "[$text]" else text)
    }

    /** Also finds names like raspberrypi.local, which Android only knows since version 13. */
    fun resolve(host: String): InetAddress {
        try {
            return InetAddress.getByName(host)
        } catch (e: UnknownHostException) {
            if (!host.endsWith(".local", ignoreCase = true)) throw e
        }
        return askMdns(host) ?: throw UnknownHostException("$host was not found in this network")
    }

    /** Asks all devices of the local network (multicast DNS); they answer us directly. */
    private fun askMdns(host: String): InetAddress? = DatagramSocket().use { socket ->
        socket.soTimeout = 1000
        val query = mdnsQuery(host)
        repeat(MDNS_TRIES) {
            socket.send(DatagramPacket(query, query.size, InetAddress.getByName("224.0.0.251"), MDNS_PORT))
            try {
                val packet = DatagramPacket(ByteArray(1500), 1500)
                socket.receive(packet)
                mdnsAddress(packet.data.copyOf(packet.length), host)?.let { return it }
            } catch (e: SocketTimeoutException) {
                // ask again
            }
        }
        null
    }

    fun mdnsQuery(host: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))   // one question
        for (part in host.trimEnd('.').split('.')) {
            val bytes = part.toByteArray()
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(byteArrayOf(0, 0, 1, 0x80.toByte(), 1))   // type A, "please answer me directly"
        return out.toByteArray()
    }

    /** The IPv4 address in an answer; null if there is none for [host]. */
    fun mdnsAddress(b: ByteArray, host: String): InetAddress? = try {
        var at = 12
        fun name(start: Int): Pair<String, Int> {   // the text and the place behind it
            val parts = mutableListOf<String>()
            var p = start
            var end = -1
            var jumps = 0
            while (true) {
                val n = Bytes.u8(b, p)
                if (n == 0) return parts.joinToString(".") to (if (end < 0) p + 1 else end)
                if (n and 0xC0 == 0xC0) {   // the rest is elsewhere
                    if (end < 0) end = p + 2
                    if (++jumps > 20) throw IndexOutOfBoundsException()
                    p = Bytes.be(b, p, 2).toInt() and 0x3FFF
                } else {
                    parts += String(b, p + 1, n)
                    p += n + 1
                }
            }
        }
        repeat(Bytes.be(b, 4, 2).toInt()) { at = name(at).second + 4 }
        var found: InetAddress? = null
        val answers = Bytes.be(b, 6, 2).toInt() + Bytes.be(b, 8, 2).toInt() + Bytes.be(b, 10, 2).toInt()
        for (i in 0 until answers) {
            val (text, next) = name(at)
            val type = Bytes.be(b, next, 2).toInt()
            val size = Bytes.be(b, next + 8, 2).toInt()
            at = next + 10 + size
            if (type == 1 && size == 4 && text.equals(host.trimEnd('.'), ignoreCase = true))
                found = InetAddress.getByAddress(b.copyOfRange(next + 10, next + 14))
        }
        found
    } catch (e: IndexOutOfBoundsException) {   // damaged
        null
    }
}
