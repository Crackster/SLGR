package io.github.crackster.slgr

import org.json.JSONArray
import org.json.JSONObject

/**
 * The messages that go to the user's own server or broker. Same form and names as those of the
 * app Sensor Logger, so its receivers understand them:
 *
 *   {"messageId": 1, "sessionId": "...", "deviceId": "...",
 *    "payload": [{"name": "gyroscope", "time": 1769000000000000000, "values": {"x": 0.1, "y": 0.2, "z": 0.3}}]}
 *
 * time = UTC in nanoseconds. What Sensor Logger does not know keeps the name it has in SLGR.
 */
object Payload {
    private val NAMES = mapOf(
        "accel" to "totalacceleration", "linear_accel" to "accelerometer", "gyro" to "gyroscope",
        "magnetic_field" to "magnetometer", "accelerometer_uncalibrated" to "accelerometeruncalibrated",
        "gyroscope_uncalibrated" to "gyroscopeuncalibrated", "magnetic_field_uncalibrated" to "magnetometeruncalibrated",
        "attitude" to "orientation", "pressure" to "barometer", "relative_altitude" to "barometer",
        "step_counter" to "pedometer",
    )
    private val LOCATION = mapOf(
        "lat" to "latitude", "lon" to "longitude", "alt" to "altitude", "speed_mps" to "speed", "acc_m" to "horizontalAccuracy",
    )

    fun nameOf(sample: Sample) = NAMES[sample.name] ?: sample.name

    /** One entry of "payload"; null if there is nothing to tell. */
    fun item(s: Sample, clock: SessionClock): JSONObject? {
        val values = JSONObject()
        fun put(key: String, value: Double) { if (value.isFinite()) values.put(key, value) }
        when (s.name) {
            "annotation" -> values.put("text", s.text).put("millisecond_press_duration", 0)
            "battery" -> {
                put("batteryLevel", s.values[0] / 100)
                val full = s.values[0] >= 100
                values.put("batteryState", if (s.values[1] > 0) (if (full) "full" else "charging") else "unplugged")
            }
            "microphone" -> put("dBFS", s.values[0])
            "relative_altitude" -> put("relativeAltitude", s.values[0])
            "location" -> s.keys.forEachIndexed { i, k -> put(LOCATION[k] ?: k, s.values[i]) }
            "attitude" -> s.keys.forEachIndexed { i, k ->
                val angle = k == "yaw" || k == "pitch" || k == "roll"
                put(k, if (angle) Math.toRadians(s.values[i]) else s.values[i])
            }
            else -> s.keys.forEachIndexed { i, k -> if (!k.startsWith("bias_")) put(k, s.values[i]) }
        }
        if (values.length() == 0) return null
        return JSONObject().put("name", nameOf(s)).put("time", clock.timeNs(s.t)).put("values", values)
    }

    fun body(items: List<JSONObject>, messageId: Long, sessionId: String, deviceId: String): String {
        val array = JSONArray()
        for (i in items) array.put(i)
        return JSONObject().put("messageId", messageId).put("sessionId", sessionId).put("deviceId", deviceId)
            .put("payload", array).toString()
    }
}
