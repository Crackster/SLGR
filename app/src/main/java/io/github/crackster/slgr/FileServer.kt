package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A small web server that shows the recordings to a browser in the same WiFi. Only reads, only
 * with the code shown on the phone, only while the user switched it on.
 */
@SuppressLint("StaticFieldLeak")
object FileServer {
    private const val FIRST_PORT = 8080
    private const val TRIES = 10              // ports
    private const val MAX_WRONG_CODES = 10
    private const val TIMEOUT_MS = 20_000

    @Volatile private var socket: ServerSocket? = null
    @Volatile private var code = ""
    private var token = ""                    // in the cookie of a browser that knew the code
    private var wrongCodes = 0
    private var pool = Executors.newCachedThreadPool()
    private val exportLock = Any()
    private lateinit var app: Context         // of the application, so it may stay

    val isRunning get() = socket != null

    /** http://192.168.1.5:8080 */
    @Volatile var address = ""
        private set
    val shownCode get() = code

    /** With the code, for the QR code. */
    val link get() = "$address/?code=$code"

    /** Returns an error, or null if it runs. Background thread (opens a socket). */
    @Synchronized
    fun start(context: Context): String? {
        if (isRunning) return null
        app = context.applicationContext
        val ip = localAddress(app) ?: return "No WiFi. Connect to a WiFi network or open a hotspot first."
        val random = SecureRandom()
        code = String.format(Locale.US, "%06d", random.nextInt(1_000_000))   // ASCII digits, also on a Persian phone
        token = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        wrongCodes = 0
        exportDir().deleteRecursively()   // left over if the app was stopped during an export
        for (port in FIRST_PORT until FIRST_PORT + TRIES) {
            val s = ServerSocket()
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(ip, port))
            } catch (e: IOException) {   // used by another app
                s.close()
                continue
            }
            socket = s
            address = "http://${ip.hostAddress}:$port"
            pool = Executors.newFixedThreadPool(4)
            Thread({ acceptLoop(s) }, "file server").start()
            return null
        }
        return "No free port"
    }

    @Synchronized
    fun stop() {
        val s = socket ?: return
        socket = null
        s.close()
        pool.shutdownNow()
        exportDir().deleteRecursively()
    }

    /** The phone's own address in the WiFi, or of its hotspot. Never the mobile network. */
    fun localAddress(context: Context): InetAddress? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")   // the new way only works with a callback
        for (network in manager.allNetworks) {
            val c = manager.getNetworkCapabilities(network) ?: continue
            if (!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            // A VPN reports the transport below it, but its address cannot be reached from the WiFi.
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val link = manager.getLinkProperties(network) ?: continue
            link.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.let { return it }
        }
        // A hotspot is not in that list.
        return NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .filter { it.isUp && (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }

    // ------------------------------------------------------------ requests

    private fun acceptLoop(server: ServerSocket) {
        while (socket === server) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                break   // closed
            }
            try {
                pool.execute { client.use(::handle) }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                client.close()
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = TIMEOUT_MS
            val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val first = readLine(reader)?.split(' ') ?: return
            var cookie = ""
            for (i in 0 until 100) {   // headers; more is not a browser
                val line = readLine(reader) ?: return
                if (line.isEmpty()) break
                if (line.startsWith("Cookie:", ignoreCase = true)) cookie = line.substringAfter(':')
            }
            val out = client.getOutputStream().buffered(64 * 1024)
            if (first.size < 2 || first[0] != "GET") answer(out, "405 Method Not Allowed", "Only reading is possible.")
            else respond(out, first[1], cookie)
            out.flush()
        } catch (e: IOException) {   // the browser went away
            Log.w("SLGR", "file server: ${e.message}")
        } catch (e: Exception) {
            Log.e("SLGR", "file server", e)
        }
    }

    private fun readLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return null
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            if (line.length > 4000) throw IOException("line too long")
            line.append(c.toChar())
        }
    }

    private fun respond(out: OutputStream, target: String, cookie: String) {
        val path = URLDecoder.decode(target.substringBefore('?'), "UTF-8")
        val query = target.substringAfter('?', "")
        val knows = cookie.split(';').any { it.trim() == "slgr=$token" }
        if (!knows) {
            val given = query.split('&').firstOrNull { it.startsWith("code=") }?.removePrefix("code=")?.let {
                try {
                    URLDecoder.decode(it, "UTF-8")
                } catch (e: IllegalArgumentException) {   // a broken %-sequence
                    it
                }
            }
            login(out, given)
            return
        }
        val parts = path.split('/').filter { it.isNotEmpty() }
        val session = parts.firstOrNull()?.let { name -> SessionShare.sessions(app).firstOrNull { it.name == name } }
        when {
            parts.isEmpty() -> answer(out, "200 OK", listPage())
            session == null -> answer(out, "404 Not Found", page("Not found"))
            parts.size == 1 -> answer(out, "200 OK", sessionPage(session))
            parts[1] == "export" && parts.size == 3 -> export(out, session, parts[2])
            parts[1] == "files" -> sendFile(out, session, parts.drop(2).joinToString("/"))
            else -> answer(out, "404 Not Found", page("Not found"))
        }
    }

    @Synchronized
    private fun login(out: OutputStream, given: String?) {
        if (wrongCodes >= MAX_WRONG_CODES) {
            answer(out, "403 Forbidden", page("Too many wrong codes. Switch the server off and on again in SLGR."))
        } else if (given == code) {
            out.write("HTTP/1.1 303 See Other\r\nLocation: /\r\nSet-Cookie: slgr=$token; HttpOnly; SameSite=Strict; Path=/\r\n".toByteArray())
            out.write("Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        } else {
            if (given != null) wrongCodes++
            val hint = if (given == null) "" else "<p>That was not the right code.</p>"
            answer(out, "200 OK", page("SLGR", "$hint<form><p>Code shown on the phone: " +
                "<input name=code inputmode=numeric autocomplete=off autofocus> <button>Open</button></p></form>"))
        }
    }

    // --------------------------------------------------------------- pages

    private fun html(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun url(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    private fun page(title: String, body: String = "") =
        "<!DOCTYPE html><html><head><meta charset=utf-8><meta name=viewport content=\"width=device-width\">" +
            "<title>${html(title)}</title><style>body{font:16px sans-serif;max-width:50em;margin:2em auto;padding:0 1em}" +
            "li{margin:.4em 0}small{color:#666}@media(prefers-color-scheme:dark){body{background:#101518;color:#f4f7f8}" +
            "a{color:#66d19e}small{color:#a9b8bf}}</style></head><body><h1>${html(title)}</h1>$body</body></html>"

    private fun listPage(): String {
        val items = RecordingIndex.load(app)
        if (items.isEmpty()) return page("Recordings", "<p>There are none yet.</p>")
        return page("Recordings", items.joinToString("", "<ul>", "</ul>") {
            val facts = listOf(it.date, duration(it.seconds), megabytes(it.size), it.place, it.notes.tags).filter { f -> f.isNotEmpty() }
            "<li><a href=\"/${url(it.session.name)}\">${html(it.title)}</a><br><small>${html(facts.joinToString(" · "))}</small></li>"
        })
    }

    private fun duration(s: Long) = if (s < 0) "not finished" else "${s / 60} min ${s % 60} s"
    private fun megabytes(bytes: Long) = "%.1f MB".format(java.util.Locale.US, bytes / 1e6)

    private fun sessionPage(session: File): String {
        val name = url(session.name)
        val formats = listOf(SessionShare.ZIP) + Exporter.FORMATS.keys
        val exports = formats.mapIndexed { i, f -> "<li><a href=\"/$name/export/$i\">${html(f)}</a></li>" }.joinToString("")
        val files = session.walkTopDown().filter { it.isFile }.map { it.relativeTo(session).invariantSeparatorsPath to it.length() }
            .sortedBy { it.first }.joinToString("") { (path, size) ->
                val link = path.split('/').joinToString("/") { url(it) }
                "<li><a href=\"/$name/files/$link\">${html(path)}</a> <small>${megabytes(size)}</small></li>"
            }
        return page(session.name, "<p><a href=\"/\">All recordings</a></p><h2>Export</h2><ul>$exports</ul><h2>Files</h2><ul>$files</ul>")
    }

    private fun answer(out: OutputStream, status: String, text: String) {
        val bytes = text.toByteArray()
        out.write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(bytes)
    }

    private fun startDownload(out: OutputStream, name: String, size: Long?) {
        val length = if (size == null) "" else "Content-Length: $size\r\n"
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n$length" +
            "Content-Disposition: attachment; filename=\"${name.replace("\"", "")}\"\r\nCache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray())
    }

    private fun sendFile(out: OutputStream, session: File, path: String) {
        val file = File(session, path)
        // No way out of the session folder with ../
        val inside = file.canonicalPath.startsWith(session.canonicalPath + File.separator)
        if (!inside || !file.isFile) {
            answer(out, "404 Not Found", page("Not found"))
            return
        }
        startDownload(out, file.name, file.length())
        file.inputStream().use { it.copyTo(out, 256 * 1024) }
    }

    private fun exportDir() = File(app.externalCacheDir ?: app.cacheDir, "server")

    private fun export(out: OutputStream, session: File, number: String) {
        val formats = listOf(SessionShare.ZIP) + Exporter.FORMATS.keys
        val format = number.toIntOrNull()?.let { formats.getOrNull(it) }
        when {
            format == null -> answer(out, "404 Not Found", page("Not found"))
            Status.state != Status.State.IDLE -> answer(out, "503 Service Unavailable", page("Not while SLGR is recording"))
            format == SessionShare.ZIP -> {
                startDownload(out, "${session.name}.zip", null)   // made while it is sent
                val zip = ZipOutputStream(out)
                zip.setLevel(Deflater.BEST_SPEED)
                for (f in session.walkTopDown().filter { it.isFile }) {
                    zip.putNextEntry(ZipEntry("${session.name}/${f.relativeTo(session).invariantSeparatorsPath}"))
                    f.inputStream().use { it.copyTo(zip, 256 * 1024) }
                    zip.closeEntry()
                }
                zip.finish()
            }
            else -> synchronized(exportLock) {   // one at a time: it needs storage
                val needed = SessionShare.neededBytes(listOf(session), format)
                val dir = exportDir()
                dir.mkdirs()
                if (dir.usableSpace < needed + Status.STOP_FREE_BYTES) {
                    answer(out, "507 Insufficient Storage", page("Not enough free storage on the phone"))
                    return
                }
                val file = File(dir, session.name + Exporter.FORMATS.getValue(format))
                file.delete()   // a SQLite file would be added to, not replaced
                try {
                    Exporter(app, session) { if (!isRunning) throw IOException("stopped") }.write(format, file)
                } catch (e: Exception) {   // IOException, but also e.g. SQLiteException from a damaged recording
                    file.delete()
                    answer(out, "500 Internal Server Error", page("Could not export", "<p>${html(e.message ?: e.toString())}</p>"))
                    return
                } catch (e: OutOfMemoryError) {
                    file.delete()
                    answer(out, "500 Internal Server Error", page("Not enough memory, choose a longer step in Settings > Export"))
                    return
                }
                try {
                    startDownload(out, file.name, file.length())
                    file.inputStream().use { it.copyTo(out, 256 * 1024) }
                } finally {
                    file.delete()
                }
            }
        }
    }
}
