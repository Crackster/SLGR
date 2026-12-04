package io.github.crackster.slgr

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Everything that leaves the phone during a recording: HTTP, MQTT and Meshtastic. All off by default. */
class Streams(
    private val context: Context, private val clock: SessionClock, sessionId: String, rules: List<Rule>,
    private val onCommand: (name: String, text: String) -> Unit, private val onRule: (Rule) -> Unit,
) {
    private val http: HttpPush?
    private val mqtt: MqttLink?
    private var mesh: Meshtastic? = null
    private var meshThread: HandlerThread? = null
    private val meshWhat = Settings.meshWhat.get(context)
    private val meshNotes = Settings.meshNotes.isOn(context)
    private val subscribers = mutableListOf<(Sample) -> Unit>()
    private var wifiLock: WifiManager.WifiLock? = null

    init {
        val url = Settings.httpUrl.get(context)
        http = if (!Settings.http.isOn(context) || url.isEmpty()) null else try {
            HttpPush(
                context, clock, sessionId, url, Net.headers(Settings.httpHeaders.get(context)),
                HttpPush.Rhythm.of(Settings.httpEvery.get(context)),
            )
        } catch (e: IllegalArgumentException) {
            status["HTTP"] = e.message ?: ""
            null
        }
        val mqttRules = rules.filter { it.isMqtt }
        mqtt = if (!Settings.mqtt.isOn(context) || Settings.mqttUrl.get(context).isEmpty()) null else {
            val target = MqttTarget.load(context)
            MqttLink(
                target, clock, sessionId, HttpPush.Rhythm.of(Settings.mqttEvery.get(context)).ms,
                mqttRules.map { it.topic }.distinct(), if (Settings.mqttCommands.isOn(context)) commandTopic(target) else null,
                { topic, text -> for (r in mqttRules) if (matches(r.topic, topic) && r.text in text) onRule(r) },
                { text -> command(text)?.let { (name, label) -> onCommand(name, label) } },
            )
        }
    }

    fun start() {
        http?.start()
        mqtt?.start()
        if (http != null) subscribers += filtered(Settings.httpSensors.get(context), http)
        if (mqtt != null) subscribers += filtered(Settings.mqttSensors.get(context), mqtt)
        val address = Settings.meshAddress.get(context)
        if (Settings.mesh.isOn(context) && address.isNotEmpty()) {
            val thread = HandlerThread("meshtastic").apply { start() }
            meshThread = thread
            mesh = Meshtastic(context, address, Handler(thread.looper), Settings.number(Settings.meshChannel.get(context))) {
                status["Meshtastic"] = it
            }.also { it.open() }
            subscribers += { s -> if (s.name == "annotation" && meshNotes) mesh?.sendText(s.text) }
        }
        for (s in subscribers) LiveHub.subscribe(s)
        if (http != null || mqtt != null) {   // the WiFi must not sleep while the screen is off
            @Suppress("DEPRECATION")   // the new one only works while the screen is on
            wifiLock = context.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SLGR:streams")?.apply { acquire() }
        }
    }

    /** Only the sensors the user wants; empty = all. Markers always go. */
    private fun filtered(list: String, to: (Sample) -> Unit): (Sample) -> Unit {
        val names = list.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return if (names.isEmpty()) to else { s -> if (s.name in names || s.name == "annotation") to(s) }
    }

    /** Blocks until the rest is sent (a few seconds at most). */
    fun stop() {
        for (s in subscribers) LiveHub.unsubscribe(s)
        http?.stop()
        mqtt?.stop()
        mesh?.close()
        meshThread?.quitSafely()
        wifiLock?.let { if (it.isHeld) it.release() }
    }

    /** Called once per second. */
    fun tick(second: Int) {
        val radio = mesh ?: return
        if (second % Settings.number(Settings.meshEvery.get(context)) != 0 || Status.paused) return
        // "Nothing" sends neither; markers and notes still go out (see publishRule and the notes).
        val position = meshWhat == "Position and summary" || meshWhat == "Position"
        val summary = meshWhat == "Position and summary" || meshWhat == "Summary"
        if (position) LiveHub.channels["location"]?.let { c ->
            val lat = c.keys.indexOf("lat")
            val lon = c.keys.indexOf("lon")
            val alt = c.keys.indexOf("alt")
            val v = c.last
            if (lat in v.indices && lon in v.indices && v[lat].isFinite() && v[lon].isFinite()) radio.sendPosition(v[lat], v[lon], v.getOrNull(alt)?.takeIf { it.isFinite() }, clock.timeNs(c.lastNs) / 1_000_000_000)
        }
        if (summary) radio.sendText(summary())
    }

    /** The strongest and the newest values, short enough for a radio message. */
    private fun summary(): String {
        val parts = mutableListOf("SLGR ${Status.recordedNs(android.os.SystemClock.elapsedRealtimeNanos()) / 1_000_000_000}s")
        for ((name, short) in SUMMARY) {
            val c = LiveHub.channels[name] ?: continue
            parts += short + " " + c.last.take(3).joinToString("/") { "%.1f".format(java.util.Locale.US, it) }
        }
        for ((name, c) in LiveHub.channels) if (name.startsWith("ble_") && parts.size < 10)
            parts += name.removePrefix("ble_") + " " + "%.1f".format(java.util.Locale.US, c.last[0])
        return parts.joinToString(", ")
    }

    /** What a rule wants to tell. Any thread. */
    fun publishRule(rule: Rule, t: Long) {
        if (Rules.PUBLISH in rule.actions) mqtt?.publish(
            MqttTarget.load(context).topic("rule"),
            JSONObject().put("rule", rule.what).put("text", rule.label).put("time", clock.timeNs(t)).toString(),
        )
        if (Rules.MESH in rule.actions) mesh?.sendText(rule.label)
    }

    companion object {
        /** What each connection is doing, for the screen. */
        val status = ConcurrentHashMap<String, String>()

        private val SUMMARY = listOf("accel" to "acc", "pressure" to "hPa", "light" to "lx", "microphone" to "dBFS", "battery" to "bat")

        fun commandTopic(target: MqttTarget) = target.topic("command")

        /** Something to do in the background that needs Android's permission for it. */
        fun anyOn(context: Context) =
            Settings.http.isOn(context) || Settings.mqtt.isOn(context) || Settings.mesh.isOn(context) || Settings.ble.isOn(context)

        /** "mark pothole" or {"command": "mark", "text": "pothole"}; null if it is nothing we know. */
        fun command(message: String): Pair<String, String>? {
            val text = message.trim()
            val (name, label) = if (text.startsWith("{")) try {
                val json = Json.parse(text)
                json.optString("command") to json.optString("text")
            } catch (e: JSONException) {
                return null
            } else text.substringBefore(' ') to text.substringAfter(' ', "")
            return if (name in COMMANDS) name to label.take(200) else null
        }

        private val COMMANDS = listOf("mark", "pause", "resume", "stop")

        /** MQTT wildcards: + = one level, # = the rest. */
        fun matches(filter: String, topic: String): Boolean {
            val f = filter.split('/')
            val t = topic.split('/')
            for (i in f.indices) {
                if (f[i] == "#") return true
                if (i >= t.size || f[i] != "+" && f[i] != t[i]) return false
            }
            return f.size == t.size
        }

        /** Sends what is left from earlier recordings. Returns an error or null. Background thread. */
        fun sendRest(context: Context): String? = try {
            HttpPush.sendRest(context, Settings.httpUrl.get(context), Net.headers(Settings.httpHeaders.get(context)))
        } catch (e: IllegalArgumentException) {
            e.message
        }
    }
}
