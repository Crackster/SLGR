package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Other phones with SLGR in the same WiFi: each one shows the newest values of all. Nothing is
 * recorded from them.
 *
 * They find each other by DNS-SD (or an address typed in). One JSON text per line. A phone only
 * tells its values to one that knows the common code; the code itself is never sent:
 *
 *   server -> client   {"slgr": 1, "nonce": "..."}
 *   client -> server   {"proof": "HMAC-SHA256(code, nonce)"}
 *   server -> client   {"name": "Phone 1", "values": {"accel": {"k": ["x", "y", "z"], "v": [0.1, 0.2, 9.8]}}}   10 x per second
 */
@SuppressLint("StaticFieldLeak")   // the application's context
object Peers {
    private const val TYPE = "_slgr._tcp."
    private const val PORT = 8765
    private const val TRIES = 10           // ports
    private const val TIMEOUT_MS = 10_000
    private const val PERIOD_MS = 100L
    private const val MAX_LINE = 100_000

    private lateinit var app: Context
    private val reasons = HashSet<String>()        // "screen", "recording"
    @Volatile private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var registration = Registration()
    private var discovery = Discovery()
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var code = ""
    private val links = ConcurrentHashMap<String, Link>()   // by name or address
    private val toResolve = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    val isRunning get() = server != null

    /** Name of the phone -> what it is doing. */
    val state = ConcurrentHashMap<String, String>()

    /** Runs as long as there is a reason to. Main thread. */
    @Synchronized
    fun want(context: Context, reason: String, on: Boolean) {
        app = context.applicationContext
        if (on && Settings.peers.isOn(app) && Settings.peerCode.get(app).length >= 6) reasons += reason else reasons -= reason
        if (reasons.isEmpty()) stop() else if (server == null) start()
    }

    /** The settings changed (on the screen, so it is open). A running recording still wants it too. */
    @Synchronized
    fun restart(context: Context) {
        val wanted = reasons + "screen"
        reasons.clear()
        stop()
        for (reason in wanted) want(context, reason, true)
    }

    private fun start() {
        code = Settings.peerCode.get(app)
        val s = ServerSocket()
        for (port in PORT until PORT + TRIES) try {
            s.bind(InetSocketAddress(port))
            break
        } catch (e: IOException) {   // used by another app
            continue
        }
        if (!s.isBound) {
            s.close()
            return
        }
        server = s
        Thread({ acceptLoop(s) }, "peers").start()
        multicast = app.getSystemService(WifiManager::class.java)?.createMulticastLock("SLGR:peers")?.apply { acquire() }
        val manager = app.getSystemService(NsdManager::class.java)
        nsd = manager
        val info = NsdServiceInfo().apply {
            serviceName = "SLGR ${Settings.deviceId(app)}"
            serviceType = TYPE
            port = s.localPort
        }
        registration = Registration()   // Android does not take the old ones again
        discovery = Discovery()
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
            manager.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (e: RuntimeException) {   // some phones have no DNS-SD; the typed address still works
            Log.w("SLGR", "no DNS-SD", e)
        }
        for (address in Settings.peerAddress.get(app).split(',', ' ').filter { it.isNotBlank() }) {
            val port = address.substringAfterLast(':', "").toIntOrNull() ?: PORT
            connect(address, port) { Net.resolve(address.substringBeforeLast(':')) }
        }
    }

    private fun stop() {
        val s = server ?: return
        server = null
        s.close()
        for (c in serving) c.close()   // also those that knew the old code
        serving.clear()
        for (l in links.values) l.close()
        links.clear()
        state.clear()
        LiveHub.channels.keys.removeAll { '/' in it }
        for (stopIt in listOf<() -> Unit>({ nsd?.unregisterService(registration) }, { nsd?.stopServiceDiscovery(discovery) })) try {
            stopIt()
        } catch (e: IllegalArgumentException) {   // was not running
            Log.w("SLGR", "DNS-SD", e)
        }
        toResolve.clear()
        resolving = false
        multicast?.let { if (it.isHeld) it.release() }
        multicast = null
    }

    // ------------------------------------------------------------- finding

    private class Registration : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {}
        override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { Log.w("SLGR", "DNS-SD registration failed: $error") }
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
    }

    private class Discovery : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, error: Int) { Log.w("SLGR", "DNS-SD discovery failed: $error") }
        override fun onStopDiscoveryFailed(type: String, error: Int) {}
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onServiceFound(info: NsdServiceInfo) = found(info)
    }

    @Synchronized
    private fun found(info: NsdServiceInfo) {
        if (info.serviceName.startsWith("SLGR ${Settings.deviceId(app)}") || links.containsKey(info.serviceName)) return
        toResolve.addLast(info)
        resolveNext()
    }

    /** Android can only resolve one at a time. */
    private fun resolveNext() {
        if (resolving || server == null) return
        val info = toResolve.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")   // the new way does not exist on older phones
        nsd?.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) = done(null)
            override fun onServiceResolved(info: NsdServiceInfo) = done(info)

            private fun done(found: NsdServiceInfo?) = synchronized(this@Peers) {
                resolving = false
                @Suppress("DEPRECATION")
                val host = found?.host
                if (found != null && host != null && server != null) connect(found.serviceName, found.port) { host }
                resolveNext()
            }
        })
    }

    private fun connect(name: String, port: Int, address: () -> InetAddress) {
        if (links.containsKey(name)) return
        val link = Link(name, port, address)
        links[name] = link
        Thread(link, "peer").start()
    }

    // ------------------------------------------------------------- talking

    private fun proof(nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
        return mac.doFinal(nonce.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun line(reader: BufferedReader): String {
        val text = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) throw IOException("closed")
            if (c == '\n'.code) return text.toString()
            if (text.length > MAX_LINE) throw IOException("line too long")
            text.append(c.toChar())
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (server === s) {
            val socket = try {
                s.accept()
            } catch (e: IOException) {
                break   // closed
            }
            if (clients.get() >= MAX_CLIENTS || !cameOverWifi(socket)) socket.close()
            else Thread({ socket.use { serve(it, s) } }, "peer server").start()
        }
    }

    /**
     * The server listens on all addresses, so it keeps working when the WiFi gives the phone a new
     * one. But only phones in the WiFi (or the hotspot) may talk to it: not the internet over the
     * mobile network, nor a VPN.
     */
    private fun cameOverWifi(socket: Socket): Boolean {
        val local = plain(socket.localAddress ?: return false)
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return true
        @Suppress("DEPRECATION")   // the new way only works with a callback
        for (network in manager.allNetworks) {
            val c = manager.getNetworkCapabilities(network) ?: continue
            if (!c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val link = manager.getLinkProperties(network) ?: continue
            if (link.linkAddresses.any { plain(it.address).contentEquals(local) }) return false
        }
        return true
    }

    /** The bytes of an address; an IPv4 address written as IPv6 (::ffff:a.b.c.d) as plain IPv4. */
    private fun plain(address: InetAddress): ByteArray {
        val b = address.address
        val mapped = b.size == 16 && (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte()
        return if (mapped) b.copyOfRange(12, 16) else b
    }

    /** [s] = the server that took the connection; when it is stopped (e.g. a new code), this one ends too. */
    private fun serve(socket: Socket, s: ServerSocket) {
        clients.incrementAndGet()
        serving += socket
        try {
            socket.soTimeout = TIMEOUT_MS
            val out = socket.getOutputStream()
            val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            out.write(JSONObject().put("slgr", 1).put("nonce", nonce).toString().plus("\n").toByteArray())
            val answer = Json.parse(line(socket.getInputStream().bufferedReader()))
            if (answer.optString("proof") != proof(nonce)) {
                Thread.sleep(1000)   // guessing must be slow
                return
            }
            val name = Settings.peerName(app)
            while (server === s) {
                out.write((JSONObject().put("name", name).put("values", values()).toString() + "\n").toByteArray())
                Thread.sleep(PERIOD_MS)
            }
        } catch (e: IOException) {   // the other one left
        } catch (e: JSONException) {
        } finally {
            serving -= socket
            clients.decrementAndGet()
        }
    }

    /** The newest values, but not those of other phones. */
    private fun values(): JSONObject {
        val json = JSONObject()
        for ((name, channel) in LiveHub.channels) {
            if ('/' in name || SystemClock.elapsedRealtimeNanos() - channel.lastNs > 60_000_000_000L) continue
            val v = JSONArray()
            for (x in channel.last) v.put(if (x.isFinite()) Math.round(x * 1e6) / 1e6 else JSONObject.NULL)
            json.put(name, JSONObject().put("k", JSONArray(channel.keys)).put("v", v))
        }
        return json
    }

    /** Keeps a connection to one other phone. */
    private class Link(private val name: String, private val port: Int, private val address: () -> InetAddress) : Runnable {
        @Volatile private var socket: Socket? = null
        @Volatile private var closed = false

        fun close() {
            closed = true
            socket?.close()
        }

        override fun run() {
            while (!closed) {
                if (state[name] == null) state[name] = "Connecting ..."
                try {
                    Socket().use { s ->
                        socket = s
                        s.connect(InetSocketAddress(address(), port), TIMEOUT_MS)
                        s.soTimeout = TIMEOUT_MS
                        talk(s)
                    }
                } catch (e: IOException) {
                    if (!closed) state[name] = e.message ?: "No connection"
                } catch (e: JSONException) {
                    if (!closed) state[name] = "Not SLGR"
                } catch (e: IllegalArgumentException) {   // not a port
                    if (!closed) state[name] = "Not an address"
                }
                if (!closed) Thread.sleep(5000)
            }
        }

        private fun talk(s: Socket) {
            val reader = s.getInputStream().bufferedReader()
            val hello = Json.parse(line(reader))
            if (hello.optInt("slgr") != 1) throw IOException("Not SLGR")
            s.getOutputStream().write((JSONObject().put("proof", proof(hello.getString("nonce"))).toString() + "\n").toByteArray())
            var known = false
            while (!closed) {
                val message = try {
                    Json.parse(line(reader))
                } catch (e: IOException) {
                    throw if (known) e else IOException("Refused: is the code the same?")
                }
                known = true
                val peer = message.getString("name").replace('/', '_').take(40)
                state[name] = "Connected: $peer"
                val values = message.getJSONObject("values")
                val now = SystemClock.elapsedRealtimeNanos()
                for (channel in values.keys().asSequence().take(MAX_CHANNELS)) {
                    val o = values.getJSONObject(channel)
                    val k = o.getJSONArray("k")
                    val v = o.getJSONArray("v")
                    if (v.length() == 0 || v.length() > 32 || k.length() != v.length()) continue
                    LiveHub.show(Sample("$peer/$channel", now, List(k.length()) { k.getString(it) }, DoubleArray(v.length()) { v.optDouble(it) }))
                }
            }
        }
    }

    private const val MAX_CHANNELS = 100
    private const val MAX_CLIENTS = 10
    private val clients = AtomicInteger()
    private val serving: MutableSet<Socket> = ConcurrentHashMap.newKeySet()   // connections the server took
}
