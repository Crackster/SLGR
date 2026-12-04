package io.github.crackster.slgr

import org.json.JSONException
import org.json.JSONObject

/**
 * JSON from outside: a profile, another phone, an MQTT message, a Bluetooth decoder. Android's
 * parser calls itself once per nested { or [, so a text of many thousands of brackets overflows the
 * stack. StackOverflowError is not an Exception and would crash the app; here it is a JSONException
 * like any other text that is not JSON.
 */
object Json {
    fun parse(text: String): JSONObject = try {
        JSONObject(text)
    } catch (e: StackOverflowError) {
        throw JSONException("nested too deeply")
    }
}
