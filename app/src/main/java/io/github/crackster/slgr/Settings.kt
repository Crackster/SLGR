package io.github.crackster.slgr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * A number the user may type instead of choosing one of the values: from [min] to [max], with at
 * most [decimals] digits after the point, stored with [unit] ("0.5 s"). [question] heads the dialog.
 */
class Custom(val min: Double, val max: Double, val decimals: Int, val unit: String, val question: String) {
    /** The value as it is stored, or null if [text] is no number in the range. "0,5" -> "0.5 s" */
    fun parse(text: String): String? {
        val x = text.trim().removeSuffix(unit).trim().replace(',', '.').toDoubleOrNull() ?: return null
        if (!x.isFinite()) return null
        val rounded = BigDecimal.valueOf(x).setScale(decimals, RoundingMode.HALF_UP).stripTrailingZeros()
        if (rounded.toDouble() !in min..max) return null
        val number = rounded.toPlainString()
        return if (unit.isEmpty()) number else "$number $unit"
    }

    /** "0.5 s" -> "0.5", for the field the user types into */
    fun number(value: String): String = value.removeSuffix(unit).trim()

    /** "0.2 to 3600" */
    val range get() = "${BigDecimal.valueOf(min).stripTrailingZeros().toPlainString()} to ${BigDecimal.valueOf(max).stripTrailingZeros().toPlainString()}"
}

/** One setting, stored permanently. An empty list of values means: free text. [custom]: a typed number is allowed too. */
class Option(
    val key: String,
    val title: String,
    val values: List<String>,
    val default: String,
    val hint: String = "",
    val isSecret: Boolean = false,   // a password: never shown, never in session.json
    val lines: Int = 1,              // of a text
    val custom: Custom? = null,
) {
    val isText = values.isEmpty()

    /** Can this setting have this value? */
    fun accepts(value: String): Boolean = isText || value in values || custom?.parse(value) == value

    /** Only Off and On: shown as a switch. */
    val isSwitch get() = values == listOf("Off", "On")

    fun get(context: Context): String {
        val saved = context.getSharedPreferences("slgr", Context.MODE_PRIVATE).getString("opt_$key", null)
        return if (saved != null && accepts(saved)) saved else default
    }

    fun set(context: Context, value: String) =
        context.getSharedPreferences("slgr", Context.MODE_PRIVATE).edit().putString("opt_$key", value).apply()

    fun isOn(context: Context): Boolean = get(context) == "On"

    fun isDefault(context: Context): Boolean = get(context) == default
}

/** All settings. The menu and session.json are made from these lists. */
object Settings {
    private val OFF_ON = listOf("Off", "On")

    // Camera
    val cameraMode = Option("camera_mode", "Record", listOf("Video", "Photos", "Nothing"), "Video")
    val videoSize = Option("video_size", "Picture size", listOf("480p", "720p", "1080p", "Largest"), "1080p",
        "smaller if the phone cannot do it")
    val videoFps = Option("video_fps", "Frames per second", listOf("15", "24", "30", "60"), "30",
        "the real rate is in the session file",
        custom = Custom(1.0, 60.0, 0, "", "From 1 to 60. If the camera is faster, frames are left out; the gaps stay even if its rate is a multiple, e.g. 10 of 30."))
    val videoQuality = Option("video_quality", "Picture quality", listOf("Low", "Normal", "High"), "Normal",
        "High doubles the size of a video")
    val photoInterval = Option("photo_interval", "Photo every",
        listOf("0.5 s", "1 s", "2 s", "5 s", "10 s", "30 s", "60 s", "Marker"), "5 s", "only if Record = Photos",
        custom = Custom(0.2, 3600.0, 2, "s", "Seconds from one photo to the next, 0.2 to 3600. 0.5 = 2 photos per second."))
    val zoom = Option("zoom", "Zoom", listOf("0.5x", "1x", "2x", "3x", "5x"), "1x", "as far as the phone can")
    val torch = Option("torch", "Torch", OFF_ON, "Off")
    val exposure = Option("exposure", "Exposure", listOf("-2", "-1", "0", "+1", "+2"), "0", "darker or brighter, in EV")
    val focus = Option("focus", "Focus", listOf("Continuous", "Infinity"), "Continuous")
    val stabilization = Option("stabilization", "Stabilization", OFF_ON, "Off",
        "keep Off for training data: it hides the motion")

    // Location
    val gps = Option("gps", "GPS", OFF_ON, "On")
    val gpsInterval = Option("gps_interval", "Update interval", listOf("1 s", "2 s", "5 s", "10 s", "30 s"), "1 s")
    val otherLocation = Option("other_location", "Network and fused location too", OFF_ON, "Off")
    val gpsCloak = Option("gps_cloak", "Privacy", listOf("Exact", "About 100 m", "About 10 km", "No coordinates"), "Exact",
        "the video can still show the place")

    // Sound
    val microphone = Option("microphone", "Microphone",
        listOf("Off", "Loudness only", "Compressed", "Compressed (M4A)", "16 kHz WAV", "48 kHz WAV"), "Off",
        "ask people before you record them")

    // Other data
    val wifi = Option("wifi", "WiFi networks nearby", OFF_ON, "Off", "a scan every 30 s")
    val bluetooth = Option("bluetooth", "Bluetooth devices nearby", OFF_ON, "Off", "only while the screen is on")
    val bluetoothMin = Option("bluetooth_min", "Weakest Bluetooth signal",
        listOf("All", "-90 dBm", "-80 dBm", "-70 dBm", "-60 dBm"), "All")
    val device = Option("device", "Battery, brightness, network", OFF_ON, "Off", "every 10 s")
    val body = Option("body", "Step and heart sensors", OFF_ON, "Off", "then tick them in the Sensors menu")

    // Recording
    val name = Option("name", "Name of new recordings", emptyList(), "", "may contain {date} {time} {phone}")
    val countdown = Option("countdown", "Countdown before start", listOf("Off", "3 s", "5 s", "10 s", "30 s"), "Off")
    val autoStop = Option("auto_stop", "Stop by itself after",
        listOf("Off", "1 min", "5 min", "10 min", "30 min", "60 min", "120 min"), "Off")
    val split = Option("split", "New recording every", listOf("Off", "1 min", "10 min", "30 min", "60 min"), "Off",
        "a gap of a few seconds between two")
    val confirmStop = Option("confirm_stop", "Ask before stopping", OFF_ON, "Off")
    val keepAwake = Option("keep_awake", "Keep screen on while recording", listOf("Off", "On", "On, dimmed"), "Off")
    val proximityLock = Option("proximity_lock", "Screen off in the pocket", OFF_ON, "Off", "uses the proximity sensor")
    val sounds = Option("sounds", "Beep", listOf("Off", "Start and stop", "Every 10 s too", "Every 60 s too"), "Off")
    val remote = Option("remote", "Remote control", OFF_ON, "Off",
        "other apps and slgr:// links may start, stop and mark")

    // Markers
    val markerLabel = Option("marker_label", "Label of the volume key", emptyList(), "pothole")
    val presets = Option("presets", "Labels to choose from", emptyList(), "pothole, speed bump, manhole, rough road",
        "separated by commas")
    val markerVibrate = Option("marker_vibrate", "Vibrate", OFF_ON, "On")

    // File formats
    val videoFormat = Option("video_format", "Video", VideoFormat.ALL.map { it.title }, VideoFormat.ALL[0].title,
        "H.264 if the phone cannot do it")
    val photoFormat = Option("photo_format", "Photos", PhotoFormat.ALL.map { it.title }, PhotoFormat.JPEG.title,
        "WebP about half the size of JPEG; PNG 5 times larger and slow")
    val dataFormat = Option("data_format", "Sensors, GPS, markers ...", DataFile.CHOICES, "CSV",
        "JSON Lines takes about twice the space")
    val infoFormat = Option("info_format", "Session and notes", listOf("JSON", "CSV"), "JSON")
    val liveSqlite = Option("live_sqlite", "Also write session.sqlite", OFF_ON, "Off", "while recording; doubles the space")

    // Export
    val exportInterval = Option("export_interval", "Combined CSV: one row per",
        listOf("5 ms", "10 ms", "20 ms", "50 ms", "100 ms", "200 ms", "1000 ms"), "100 ms", "10 ms = 100 Hz")
    val exportMany = Option("export_many", "Combined CSV: several values in a row",
        listOf("Average", "Maximum", "Minimum", "Median", Exporter.INTERPOLATE), "Average")
    val exportNone = Option("export_none", "Combined CSV: no value in a row", listOf("Empty", "Repeat last"), "Empty")
    val exportTime = Option("export_time", "Readable time column", listOf("Off", "UTC", "Local"), "Off",
        "not in KML and the zip")

    // Appearance
    val theme = Option("theme", "Theme", listOf("Dark", "Light", "Like the phone"), "Dark")

    // Set on the Profiles page
    val ntpServer = Option("ntp_server", "Time server (NTP)", emptyList(), "", "only asked when you tap Measure now")

    // Streams (on the page "Streams & rules"). Not in session.json: addresses and passwords are private.
    private val EVERY = listOf("200 ms", "500 ms", "1 s", "2 s", "5 s", "10 s", "30 s")
    private const val SENSORS_HINT = "e.g. accel, gyro, location; empty = all"
    val http = Option("http", "Send while recording", OFF_ON, "Off")
    val httpUrl = Option("http_url", "Address of my server", emptyList(), "", "e.g. http://192.168.1.10:8000/data")
    val httpHeaders = Option("http_headers", "Headers", emptyList(), "", "one per line, e.g. Authorization: Bearer ...", isSecret = true, lines = 5)
    val httpEvery = Option("http_every", "A message every", EVERY + listOf("100 samples", "1000 samples"), "1 s")
    val httpSensors = Option("http_sensors", "Only these sensors", emptyList(), "", SENSORS_HINT)
    val mqtt = Option("mqtt", "Send while recording", OFF_ON, "Off")
    val mqttUrl = Option("mqtt_url", "Address of my broker", emptyList(), "", "tcp://, ssl://, ws:// or wss://, e.g. tcp://192.168.1.10:1883")
    val mqttUser = Option("mqtt_user", "User name", emptyList(), "")
    val mqttPassword = Option("mqtt_password", "Password", emptyList(), "", isSecret = true)
    val mqttTopic = Option("mqtt_topic", "Topic", emptyList(), "slgr/{device_id}/{sensor}", "must contain {sensor}")
    val mqttEvery = Option("mqtt_every", "Messages every", listOf("Every sample") + EVERY, "1 s")
    val mqttSensors = Option("mqtt_sensors", "Only these sensors", emptyList(), "", SENSORS_HINT)
    val mqttCommands = Option("mqtt_commands", "Obey commands", OFF_ON, "Off", "mark, pause, resume and stop")
    val ble = Option("ble", "Record Bluetooth sensors", OFF_ON, "Off")
    val bleAll = Option("ble_all", "All known sensors nearby", OFF_ON, "Off", "Ruuvi, Xiaomi and BTHome, without choosing them")
    val wheel = Option("wheel", "Wheel circumference in mm", emptyList(), "2105", "for the speed of cycling sensors")
    val mesh = Option("mesh", "Send over my radio while recording", OFF_ON, "Off", "other people on the channel can read it")
    val meshAddress = Option("mesh_address", "Bluetooth address of the radio", emptyList(), "", "e.g. AA:BB:CC:DD:EE:FF")
    val meshChannel = Option("mesh_channel", "Channel", List(8) { "$it" }, "0")
    val meshEvery = Option("mesh_every", "Send every", listOf("30 s", "60 s", "120 s", "300 s", "600 s"), "120 s", "radio time is scarce")
    val meshWhat = Option("mesh_what", "What", listOf("Position and summary", "Position", "Summary", "Nothing"), "Position and summary")
    val meshNotes = Option("mesh_notes", "Markers and notes too", OFF_ON, "Off")
    val peers = Option("peers", "Show other phones", OFF_ON, "Off", "only in the same WiFi, while SLGR is open or recording")
    val peerCode = Option("peer_code", "Common code", emptyList(), "", "the same on all phones, at least 6 characters", isSecret = true)
    val peerName = Option("peer_name", "Name of this phone", emptyList(), "", "empty = its model")
    val peerAddress = Option("peer_address", "Addresses", emptyList(), "", "only if they are not found, e.g. 192.168.1.20")

    val streamGroups = listOf(
        "Web server (HTTP)" to listOf(http, httpUrl, httpHeaders, httpEvery, httpSensors),
        "MQTT broker" to listOf(mqtt, mqttUrl, mqttUser, mqttPassword, mqttTopic, mqttEvery, mqttSensors, mqttCommands),
        "Bluetooth sensors" to listOf(ble, bleAll, wheel),
        "Meshtastic radio" to listOf(mesh, meshAddress, meshChannel, meshEvery, meshWhat, meshNotes),
        "Other phones" to listOf(peers, peerCode, peerName, peerAddress),
    )
    val peerOptions = streamGroups.last().second

    /** Set in the recordings menu, not in the settings menu. */
    val sortBy = Option("sort", "Sort by", listOf("Newest", "Oldest", "Longest", "Shortest", "Name"), "Newest")

    val groups = listOf(
        "Camera" to listOf(cameraMode, videoSize, videoFps, videoQuality, photoInterval, zoom, torch, exposure, focus, stabilization),
        "Location" to listOf(gps, gpsInterval, otherLocation, gpsCloak),
        "Sound" to listOf(microphone),
        "Other data" to listOf(wifi, bluetooth, bluetoothMin, device, body),
        "Recording" to listOf(name, countdown, autoStop, split, confirmStop, keepAwake, proximityLock, sounds, remote),
        "Markers" to listOf(markerLabel, presets, markerVibrate),
        "File formats" to listOf(videoFormat, photoFormat, dataFormat, infoFormat, liveSqlite),
        "Export" to listOf(exportInterval, exportMany, exportNone, exportTime),
        "Appearance" to listOf(theme),
    )

    /** Only these change the picture on the screen. */
    val cameraOptions = groups[0].second

    /** Only these can need another permission. */
    val permissionOptions = listOf(cameraMode, gps, otherLocation, microphone, wifi, bluetooth, body, ble, mesh)

    /** "10 min" -> 10, "Off" -> 0 */
    fun number(text: String): Int = text.takeWhile { it.isDigit() }.toIntOrNull() ?: 0

    /** "0.5 s" -> 0.5, "Marker" -> 0 */
    fun seconds(text: String): Double = text.substringBefore(' ').toDoubleOrNull() ?: 0.0

    fun cameraOn(context: Context) = cameraMode.get(context) != "Nothing"
    fun microphoneOn(context: Context) = microphone.get(context) != "Off"

    /** Is there anything to record? */
    fun canRecord(context: Context) = cameraOn(context) || locationOn(context) || microphoneOn(context) ||
        device.isOn(context) || SensorKind.allOnPhone(context).any { it.isEnabled(context) }

    /** Is the location permission needed? Android wants it for WiFi and Bluetooth scans too. */
    fun locationOn(context: Context) = listOf(gps, otherLocation, wifi, bluetooth, ble).any { it.isOn(context) }

    /** A random number, made once. Not the number of the phone, and it changes when SLGR is installed again. */
    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("slgr", Context.MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return it }
        val id = "%08x".format(java.security.SecureRandom().nextInt())
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    fun peerName(context: Context): String = peerName.get(context).ifEmpty { Build.MODEL }

    /** Permission -> why it is needed, for what is switched on. All of them are needed for START. */
    fun permissions(context: Context): Map<String, String> {
        fun has(feature: String) = context.packageManager.hasSystemFeature(feature)
        val list = LinkedHashMap<String, String>()
        if (cameraOn(context)) list[Manifest.permission.CAMERA] = "Camera: needed to record video or photos."
        if (locationOn(context)) list[Manifest.permission.ACCESS_FINE_LOCATION] =
            "Location (choose \"Precise\" and \"While using the app\"): needed for GPS, and by Android for " +
                "WiFi and Bluetooth scans."
        if (microphoneOn(context)) list[Manifest.permission.RECORD_AUDIO] = "Microphone: needed to record sound."
        if (Build.VERSION.SDK_INT >= 31) {
            if (bluetooth.isOn(context) || ble.isOn(context))
                list[Manifest.permission.BLUETOOTH_SCAN] = "Nearby devices: needed to find Bluetooth devices."
            if (ble.isOn(context) || mesh.isOn(context))
                list[Manifest.permission.BLUETOOTH_CONNECT] = "Nearby devices: needed to connect to Bluetooth sensors and radios."
        }
        if (body.isOn(context)) {
            if (has(PackageManager.FEATURE_SENSOR_STEP_COUNTER) || has(PackageManager.FEATURE_SENSOR_STEP_DETECTOR))
                list[Manifest.permission.ACTIVITY_RECOGNITION] = "Physical activity: needed by the step sensors."
            // Android 16 replaced this permission; there the heart sensor is not offered.
            if (has(PackageManager.FEATURE_SENSOR_HEART_RATE) && Build.VERSION.SDK_INT < 36)
                list[Manifest.permission.BODY_SENSORS] = "Body sensors: needed by the heart rate sensor."
        }
        return list
    }

    /** What the next START records, in one line. */
    fun summary(context: Context): String {
        val parts = mutableListOf<String>()
        when (cameraMode.get(context)) {
            "Video" -> parts += "Video ${videoSize.get(context).lowercase()} ${videoFps.get(context)} fps"
            "Photos" -> parts += if (photoInterval.get(context) == "Marker") "Photos at markers"
            else "Photos every ${photoInterval.get(context)}"
        }
        val sensors = SensorKind.allOnPhone(context).count { it.isEnabled(context) }
        parts += if (sensors == 1) "1 sensor" else "$sensors sensors"
        if (gps.isOn(context)) parts += "GPS"
        when (microphone.get(context)) {
            "Off" -> {}
            "Loudness only" -> parts += "loudness"
            else -> parts += "sound"
        }
        if (wifi.isOn(context)) parts += "WiFi"
        if (bluetooth.isOn(context)) parts += "Bluetooth"
        if (ble.isOn(context)) parts += "BLE sensors"
        val streams = listOfNotNull(
            if (http.isOn(context)) "HTTP" else null, if (mqtt.isOn(context)) "MQTT" else null,
            if (mesh.isOn(context)) "Meshtastic" else null,
        )
        if (streams.isNotEmpty()) parts += "sends by " + streams.joinToString(", ")
        return parts.joinToString(" · ")
    }

    /** Export and theme do not belong to a recording, so they are left out. */
    fun toJson(context: Context): JSONObject {
        val json = JSONObject()
        for ((title, options) in groups)
            if (title != "Export" && title != "Appearance") for (o in options) json.put(o.key, o.get(context))
        return json
    }
}
