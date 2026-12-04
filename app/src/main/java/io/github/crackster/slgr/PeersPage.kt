package io.github.crackster.slgr

import android.app.Activity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** The newest values of this phone and the others, sensor by sensor. */
class PeersPage(activity: Activity) : Page(activity) {
    private class Line(val channel: String, val values: TextView, val curve: Sparkline) {
        var count = -1L
    }

    private val lines = mutableListOf<Line>()
    private var shown = emptyList<String>()
    private var states: TextView? = null

    /** "gyro" -> "gyro" of this phone, "Phone 2/gyro", ... */
    private fun channels(): Map<String, List<String>> =
        LiveHub.channels.keys.sorted().groupBy { it.substringAfterLast('/') }.toSortedMap()

    override fun fill() {
        title("Side by side")
        states = text(stateText())
        lines.clear()
        val all = channels()
        shown = all.values.flatten()
        for ((sensor, names) in all) {
            heading(SensorKind.titleWithUnit(sensor))
            for (name in names) {
                text(if ('/' in name) name.substringBeforeLast('/') else Settings.peerName(activity) + " (this phone)")
                val values = text("")
                values.setTextColor(activity.getColor(R.color.text))
                val curve = Sparkline(activity)
                add(curve, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (44 * dp).toInt()))
                lines += Line(name, values, curve)
            }
        }
        if (all.isEmpty()) text("No values yet.")
    }

    private fun stateText(): String = when {
        !Peers.isRunning -> "Switch on \"Show other phones\" and enter a code of at least 6 characters first."
        Peers.state.isEmpty() -> "Looking for other phones. They need the same WiFi and the same code."
        else -> Peers.state.entries.joinToString("\n") { "${it.key}: ${it.value}" }
    }

    override fun update() {
        if (channels().values.flatten() != shown) {
            refresh()
            return
        }
        states?.let { if (it.text.toString() != stateText()) it.text = stateText() }
        for (line in lines) {
            val live = LiveHub.channels[line.channel] ?: continue
            if (live.count == line.count) continue
            line.count = live.count
            val last = live.last
            line.values.text = last.indices.take(4).joinToString("   ") { i ->
                // The name comes from another phone: never part of the format, a % in it would crash.
                (live.keys.getOrElse(i) { "" } + " " + "%.2f".format(Locale.US, last[i])).trim()
            }
            line.curve.rows = live.snapshot()
            line.curve.invalidate()
        }
    }
}
