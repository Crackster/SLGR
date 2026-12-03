package io.github.crackster.slgr

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONException
import org.json.JSONObject

/**
 * Settings for a repeatable experiment, as one JSON text:
 *
 *   {"slgr_profile": 1, "name": "Bumps", "settings": {"gps_interval": "1 s"}, "sensors": {"accel": "100 Hz", "gyro": "Off"},
 *    "rules": [...], "ble_devices": [...]}
 *
 * Only what differs from the defaults is in it. While a profile is in use, the settings are locked
 * and the user's own settings wait in a safe place.
 */
object Profiles {
    private const val BACKUP = "profile_backup"
    private const val LOCKED = "profile_locked"
    private const val NAME = "profile_name"
    private const val MAX_SIZE = 200_000
    private const val MAX_TEXT = 2000

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences("slgr", Context.MODE_PRIVATE)

    /** While a profile is in use, the settings cannot be changed. */
    fun isLocked(context: Context): Boolean = prefs(context).getBoolean(LOCKED, false)

    fun name(context: Context): String = prefs(context).getString(NAME, "") ?: ""

    /** The theme is a matter of taste, not of the experiment. */
    private fun options(): List<Option> =
        Settings.groups.filter { it.first != "Appearance" }.flatMap { it.second } + Settings.ntpServer + Settings.streamGroups.flatMap { it.second }

    // -------------------------------------------------------------- export

    fun export(context: Context, name: String, withSecrets: Boolean): String {
        val settings = JSONObject()
        for (o in options()) if (!o.isDefault(context) && (withSecrets || !o.isSecret)) settings.put(o.key, o.get(context))
        val sensors = JSONObject()
        for (kind in SensorKind.allOnPhone(context)) {
            if (kind.isEnabled(context)) sensors.put(kind.csvName, if (kind.continuous) kind.rate.get(context) else "On")
            else if (kind.onByDefault) sensors.put(kind.csvName, "Off")
        }
        val json = JSONObject().put("slgr_profile", 1).put("name", name).put("settings", settings).put("sensors", sensors)
        val rules = Rules.load(context)
        if (rules.isNotEmpty()) json.put("rules", Rules.toJson(rules))
        val devices = BleDevice.load(context)
        if (devices.isNotEmpty()) json.put("ble_devices", BleDevice.toJson(devices, withSecrets))
        return json.toString()
    }

    // -------------------------------------------------------------- import

    /** A profile that was read and checked, but is not in use yet. */
    class Import(
        val name: String, val settings: Map<Option, String>, val sensors: Map<String, String>,
        val rules: List<Rule>, val devices: List<BleDevice>,
    ) {
        /** Everything it does, the delicate things first. A profile from a stranger could send data to the stranger. */
        fun description(): String {
            val lines = mutableListOf<String>()
            fun value(o: Option) = settings[o] ?: o.default
            fun on(o: Option) = if (value(o) == "On") "" else " (off)"
            if (value(Settings.httpUrl).isNotEmpty()) lines += "SENDS your data to the web server ${value(Settings.httpUrl)}${on(Settings.http)}"
            if (value(Settings.mqttUrl).isNotEmpty()) lines += "SENDS your data to the MQTT broker ${value(Settings.mqttUrl)}${on(Settings.mqtt)}"
            if (value(Settings.mqttCommands) == "On") lines += "The broker may set markers, pause and stop recordings."
            if (value(Settings.mesh) == "On") lines += "SENDS over the Meshtastic radio ${value(Settings.meshAddress)}"
            if (value(Settings.peers) == "On") lines += "SHOWS your live values to other phones in the WiFi that know the code."
            if (value(Settings.remote) == "On") lines += "Other apps and links may start and stop recordings."
            if (value(Settings.ntpServer).isNotEmpty()) lines += "Time server: ${value(Settings.ntpServer)} (only when you tap Measure now)"
            for (d in devices) if (d.decoder.isNotEmpty()) lines += "Own decoder for the Bluetooth sensor ${d.name}:\n${d.decoder.take(500)}"
            val shown = setOf(Settings.httpUrl, Settings.mqttUrl, Settings.ntpServer, Settings.remote, Settings.mqttCommands)
            val more = settings.filterKeys { it !in shown }.map { (o, v) -> "${o.title}: ${if (o.isSecret) "set" else v}" }
            if (more.isNotEmpty()) lines += "\nSettings:\n" + more.joinToString("\n")
            if (sensors.isNotEmpty()) lines += "\nSensors:\n" + sensors.entries.joinToString("\n") { "${it.key}: ${it.value}" }
            if (rules.isNotEmpty()) lines += "\nRules:\n" + rules.joinToString("\n")
            if (devices.isNotEmpty()) lines += "\nBluetooth sensors:\n" + devices.joinToString("\n") { "${it.name} (${it.kind})" }
            return lines.joinToString("\n")
        }
    }

    /** Throws IllegalArgumentException with a reason the user can understand. Changes nothing. */
    fun read(text: String): Import = try {
        require(text.length <= MAX_SIZE) { "It is too large." }
        val json = JSONObject(text)
        require(json.optInt("slgr_profile") == 1) { "This is not a profile of SLGR." }
        val known = options().associateBy { it.key }
        val settings = LinkedHashMap<Option, String>()
        val s = json.optJSONObject("settings") ?: JSONObject()
        for (key in s.keys()) {
            val option = known[key] ?: continue   // of a newer version
            val value = s.getString(key)
            require(value.length <= MAX_TEXT && option.accepts(value)) { "\"${option.title}\" cannot be \"${value.take(50)}\"." }
            settings[option] = value
        }
        val sensors = LinkedHashMap<String, String>()
        val n = json.optJSONObject("sensors") ?: JSONObject()
        for (key in n.keys()) sensors[key.take(100)] = n.getString(key).take(20)
        val rules = json.optJSONArray("rules")?.let { Rules.fromJson(it) } ?: emptyList()
        require(rules.size <= Rules.MAX && rules.all { Rules.isValid(it) }) { "It has rules that SLGR does not understand." }
        val devices = json.optJSONArray("ble_devices")?.let { BleDevice.fromJson(it) } ?: emptyList()
        require(devices.size <= BleDevice.MAX && devices.all { BleDevice.isAddress(it.address) && it.kind in BleDevice.KINDS }) {
            "It has Bluetooth sensors that SLGR does not understand."
        }
        Import(json.optString("name").take(60).ifBlank { "Profile" }, settings, sensors, rules, devices)
    } catch (e: JSONException) {
        throw IllegalArgumentException("This is not a profile of SLGR.")
    }

    // ----------------------------------------------------------------- use

    private fun belongsToProfile(key: String) =
        (key.startsWith("opt_") && key != "opt_theme" && key != "opt_sort") || key.startsWith("sensor_") || key == "rules" || key == "ble_devices"

    /** Nothing of the user's own settings stays active: a profile must not send the user's password somewhere else. */
    fun use(context: Context, import: Import) {
        if (isLocked(context)) return
        val own = JSONObject()
        val p = prefs(context)
        for ((key, value) in p.all) if (belongsToProfile(key)) own.put(key, value)
        val edit = p.edit().putString(BACKUP, own.toString())
        for (key in own.keys()) edit.remove(key)
        for ((o, value) in import.settings) edit.putString("opt_${o.key}", value)
        for (kind in SensorKind.allOnPhone(context)) {
            val value = import.sensors[kind.csvName]
            edit.putBoolean("sensor_${kind.csvName}", value != null && value != "Off")
            if (value != null && kind.continuous && value in kind.rate.values) edit.putString("opt_${kind.rate.key}", value)
        }
        edit.putString("rules", Rules.toJson(import.rules).toString())
            .putString("ble_devices", BleDevice.toJson(import.devices, withKeys = true).toString())
            .putString(NAME, import.name).putBoolean(LOCKED, true).apply()
    }

    /** The user's own settings again. */
    fun leave(context: Context) {
        val p = prefs(context)
        val own = JSONObject(p.getString(BACKUP, "{}") ?: "{}")
        val edit = p.edit()
        for (key in p.all.keys) if (belongsToProfile(key)) edit.remove(key)
        for (key in own.keys()) when (val value = own.get(key)) {
            is Boolean -> edit.putBoolean(key, value)
            else -> edit.putString(key, value.toString())
        }
        edit.remove(BACKUP).remove(NAME).putBoolean(LOCKED, false).apply()
    }

    /** Names of sensors that are wanted but not in this phone. */
    fun missingSensors(context: Context, import: Import): List<String> {
        val here = SensorKind.allOnPhone(context).map { it.csvName }.toSet()
        return import.sensors.filter { it.value != "Off" && it.key !in here }.keys.toList()
    }
}
