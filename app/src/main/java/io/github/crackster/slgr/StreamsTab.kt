package io.github.crackster.slgr

import android.app.Activity
import android.app.AlertDialog
import android.text.format.Formatter
import android.widget.TextView

/** Where the user wants live data to go, and the rules. */
class StreamsTab(activity: Activity, private val openPage: (Page) -> Unit, private val onChange: (Option) -> Unit) : Page(activity) {
    private val states = LinkedHashMap<String, TextView>()
    private var busy = ""   // what is being tested
    private var waiting = 0L
    private var waitingBytes = 0L
    private var shownState = Status.state

    override fun fill() {
        states.clear()
        shownState = Status.state
        title("Streams & rules")
        text("Nothing is sent unless you switch it on here and enter an address of your own.")
        for ((name, options) in Settings.streamGroups) {
            heading(name)
            for (o in options) option(o) { onChange(o) }
            extras(name)
        }
        heading("Rules")
        val rules = Rules.load(activity)
        row(Row("If ..., then ...", if (rules.isEmpty()) "None" else "${rules.size} active", R.drawable.ic_rules, marked = rules.isNotEmpty())) {
            if (!locked()) RulesMenu(activity, ::refresh).show()
        }
        update()
        countWaiting()
    }

    private fun extras(name: String) {
        when (name) {
            "Web server (HTTP)" -> {
                row(Row("Send a test message", if (busy == "HTTP") "Sending ..." else "", R.drawable.ic_share)) { testHttp() }
                if (waiting > 0 && Status.state == Status.State.IDLE) row(Row("$waiting messages wait on this phone", Formatter.formatFileSize(activity, waitingBytes), R.drawable.ic_recordings, marked = true)) { showWaiting() }
                state("HTTP")   // below the card, which it would split
            }
            "MQTT broker" -> {
                row(Row("Send a test message", if (busy == "MQTT") "Sending ..." else "", R.drawable.ic_share)) { testMqtt() }
                state("MQTT")
                if (Settings.mqttCommands.isOn(activity)) text("Commands: send mark, mark some text, pause, resume or stop to " + Streams.commandTopic(MqttTarget.load(activity)))
            }
            "Bluetooth sensors" -> {
                val n = BleDevice.load(activity).size
                row(Row("Sensors", if (n == 0) "None chosen" else "$n chosen", R.drawable.ic_bluetooth, marked = n > 0)) {
                    if (!locked()) BleMenu(activity, ::refresh).show()
                }
                for (d in BleDevice.load(activity)) state(d.name)
            }
            "Meshtastic radio" -> {
                row(Row("Look for a radio", "First pair it in Android's Bluetooth settings", R.drawable.ic_bluetooth)) {
                    if (!locked()) BleMenu(activity, ::refresh).find("Looking for Meshtastic radios ...", Meshtastic.SERVICE) {
                        Settings.meshAddress.set(activity, it.address)
                        refresh()
                        onChange(Settings.meshAddress)
                    }
                }
                state("Meshtastic")
            }
            "Other phones" -> row(Row("Side by side", "Live values of all phones", R.drawable.ic_plot)) { openPage(PeersPage(activity)) }
        }
    }

    /** A line with the state of a connection, kept up to date by [update]. */
    private fun state(key: String) {
        states[key] = text("")
    }

    override fun update() {
        if (Status.state != shownState) {
            refresh()
            return
        }
        for ((key, view) in states) {
            val text = Streams.status[key]?.let { if (key in SHORT) it else "$key: $it" } ?: ""
            if (view.text.toString() != text) view.text = text
            val visibility = if (text.isEmpty()) TextView.GONE else TextView.VISIBLE
            if (view.visibility != visibility) view.visibility = visibility
        }
    }

    // ---------------------------------------------------------------- test

    private fun test(what: String, work: () -> String?) {
        if (busy.isNotEmpty()) return
        busy = what
        refresh()
        Thread {
            val error = work()
            activity.runOnUiThread {
                busy = ""
                if (Status.state == Status.State.IDLE) Streams.status.remove(what)   // what it said before is over
                if (activity.isDestroyed) return@runOnUiThread
                refresh()
                Ui.message(activity, if (error == null) "$what: it works." else "$what: $error")
            }
        }.start()
    }

    private fun testHttp() {
        val app = activity.applicationContext
        val url = Settings.httpUrl.get(app)
        if (url.isEmpty()) {
            Ui.message(activity, "First enter the address of your server.")
            return
        }
        test("HTTP") {
            try {
                HttpPush.test(app, url, Net.headers(Settings.httpHeaders.get(app)))
            } catch (e: IllegalArgumentException) {
                e.message
            }
        }
    }

    private fun testMqtt() {
        val app = activity.applicationContext
        if (Settings.mqttUrl.get(app).isEmpty()) Ui.message(activity, "First enter the address of your broker.")
        else test("MQTT") { MqttTarget.test(app) }
    }

    // ------------------------------------------------------------- waiting

    private fun countWaiting() {
        val app = activity.applicationContext
        Thread {
            val (n, bytes) = RetryQueue(app).use { it.count() to it.bytes() }
            activity.runOnUiThread {
                if (activity.isDestroyed || n == waiting) return@runOnUiThread
                waiting = n
                waitingBytes = bytes
                refresh()
            }
        }.start()
    }

    private fun showWaiting() {
        AlertDialog.Builder(activity)
            .setTitle("$waiting messages wait")
            .setMessage("They could not be sent during a recording. They only go to the address they were made for. The recording itself is complete without them.")
            .setPositiveButton("Send now") { _, _ ->
                if (Status.state != Status.State.IDLE) return@setPositiveButton   // the recording does it
                val app = activity.applicationContext
                test("HTTP") { Streams.sendRest(app) }
            }
            .setNeutralButton("Delete") { _, _ ->
                val app = activity.applicationContext
                Thread {
                    RetryQueue(app).use { it.clear() }
                    if (Status.state == Status.State.IDLE) Streams.status.remove("HTTP")   // it says how many wait
                    activity.runOnUiThread { if (!activity.isDestroyed) refresh() }
                }.start()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private companion object {
        val SHORT = setOf("HTTP", "MQTT", "Meshtastic")
    }
}
