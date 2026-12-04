package io.github.crackster.slgr

import android.content.Context
import android.os.SystemClock
import org.eclipse.paho.client.mqttv3.MqttTopic
import org.json.JSONArray
import org.json.JSONObject

/**
 * "If condition value, then actions". Three kinds of conditions:
 *   - one of Rules.CONDITIONS, checked once per second,
 *   - a live value like "accel.z >", checked at every sample,
 *   - "mqtt some/topic": a message that contains [text] ("" = any message) arrives.
 *
 * [cooldownS]: after it fired, the rule waits that long. [text] also is what the actions say.
 */
class Rule(
    val condition: String, val value: Double, val actions: List<String>, val text: String = "", val cooldownS: Double = 0.0,
) {
    /** Result of the previous check; null = not checked yet. */
    var wasTrue: Boolean? = null
    private var lastFiredNs = 0L

    val isMqtt get() = condition.startsWith(Rules.MQTT)
    val topic get() = condition.removePrefix(Rules.MQTT)
    val isLive get() = !isMqtt && condition !in Rules.CONDITIONS
    /** "accel" of "accel.z >" */
    val channel get() = condition.substringBeforeLast('.')
    /** "z" of "accel.z >" */
    val key get() = condition.substringAfterLast('.').substringBefore(' ')

    /** "speed (km/h) > 25" */
    val what = if (isMqtt) "MQTT $topic" + (if (text.isEmpty()) "" else " has \"$text\"")
    else "$condition ${value.toString().removeSuffix(".0")}"

    /** What a marker or message of this rule says. */
    val label get() = if (!isMqtt && text.isNotEmpty()) text else "rule: $what"

    override fun toString() = "If $what: ${actions.joinToString(", ")}"

    /** A rule that is true from the start waits until it was false once. */
    fun fires(x: Double, now: Long): Boolean {
        val isTrue = if (condition.endsWith(">")) x > value else x < value
        val fires = isTrue && wasTrue == false
        wasTrue = isTrue
        return fires && ready(now)
    }

    fun ready(now: Long): Boolean {
        if (lastFiredNs != 0L && now - lastFiredNs < cooldownS * 1e9) return false
        lastFiredNs = now
        return true
    }
}

object Rules {
    const val TIME = "recording time (s) >"
    const val SPEED_OVER = "speed (km/h) >"
    const val SPEED_UNDER = "speed (km/h) <"
    const val ACCELERATION = "acceleration (m/s²) >"
    const val LOUDNESS = "loudness (dBFS) >"
    const val BATTERY = "battery (%) <"
    const val FAR = "distance from start (m) >"
    const val NEAR = "distance from start (m) <"
    val CONDITIONS = listOf(TIME, SPEED_OVER, SPEED_UNDER, ACCELERATION, LOUDNESS, BATTERY, FAR, NEAR)
    const val MQTT = "mqtt "

    const val MARK = "set a marker"
    const val PAUSE = "pause"
    const val RESUME = "resume"
    const val STOP = "stop"
    const val ALERT = "beep and vibrate"
    const val PUBLISH = "publish to MQTT"
    const val MESH = "send to Meshtastic"
    val ACTIONS = listOf(MARK, PAUSE, RESUME, STOP, ALERT, PUBLISH, MESH)

    const val MAX = 20
    private val LIVE = Regex("""[A-Za-z0-9_/ ]+\.[A-Za-z0-9_]+ [<>]""")

    fun load(context: Context): List<Rule> =
        fromJson(JSONArray(context.getSharedPreferences("slgr", Context.MODE_PRIVATE).getString("rules", "[]")))

    fun save(context: Context, rules: List<Rule>) =
        context.getSharedPreferences("slgr", Context.MODE_PRIVATE).edit().putString("rules", toJson(rules).toString()).apply()

    /** Also reads the rules of older versions, which had one action ("then") and nothing else. */
    fun fromJson(array: JSONArray): List<Rule> = List(array.length()) { i ->
        val o = array.getJSONObject(i)
        val more = o.optJSONArray("also")
        val actions = listOf(o.getString("then")) + List(more?.length() ?: 0) { more!!.getString(it) }
        Rule(o.getString("if"), o.getDouble("value"), actions, o.optString("text"), o.optDouble("cooldown_s", 0.0))
    }

    /** Is this something SLGR can check and do? For rules from a profile. */
    fun isValid(rule: Rule): Boolean =
        rule.actions.isNotEmpty() && rule.actions.all { it in ACTIONS } && rule.value.isFinite() &&
            (rule.condition in CONDITIONS || rule.isMqtt && isTopicFilter(rule.topic) || LIVE.matches(rule.condition))

    /** MQTT allows + and # only as whole levels and # only at the end: "a/+/b" and "a/#", not "a+" or "a/#/b". */
    fun isTopicFilter(topic: String): Boolean = topic.isNotBlank() && try {
        MqttTopic.validate(topic, true)
        true
    } catch (e: IllegalArgumentException) {
        false
    }

    fun toJson(rules: List<Rule>): JSONArray {
        val array = JSONArray()
        for (r in rules) {
            val o = JSONObject().put("if", r.condition).put("value", r.value).put("then", r.actions[0])
            if (r.actions.size > 1) o.put("also", JSONArray(r.actions.drop(1)))
            if (r.text.isNotEmpty()) o.put("text", r.text)
            if (r.cooldownS > 0) o.put("cooldown_s", r.cooldownS)
            array.put(o)
        }
        return array
    }

    /** "2.5g" = 24.5 m/s², "0,5" = 0.5; null if it is not a number. */
    fun number(text: String): Double? {
        val t = text.trim().replace(',', '.')
        val g = t.endsWith("g", ignoreCase = true)
        val x = (if (g) t.dropLast(1).trim() else t).toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return if (g) Math.round(x * 9.80665 * 1000) / 1000.0 else x
    }

    /**
     * Once per second: returns the rules that became true right now. [measure] gives the current
     * value, or null if it is not known.
     */
    fun check(rules: List<Rule>, now: Long = SystemClock.elapsedRealtimeNanos(), measure: (String) -> Double?): List<Rule> =
        rules.filter { rule -> rule.condition in CONDITIONS && measure(rule.condition)?.let { rule.fires(it, now) } == true }
}

/** Checks the rules about live values, at every sample. [onFire] must be quick. */
class LiveRules(rules: List<Rule>, private val onFire: (Rule, Long) -> Unit) : (Sample) -> Unit {
    private val byChannel = rules.filter { it.isLive }.groupBy { it.channel }
    val isEmpty = byChannel.isEmpty()

    override fun invoke(sample: Sample) {
        val rules = byChannel[sample.name] ?: return
        for (rule in rules) {
            val i = sample.keys.indexOf(rule.key)
            if (i < 0) continue
            val fires = synchronized(rule) { rule.fires(sample.values[i], sample.t) }
            if (fires) onFire(rule, sample.t)
        }
    }
}
