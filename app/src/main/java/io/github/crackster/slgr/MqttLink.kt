package io.github.crackster.slgr

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Where the broker is and how to log in. */
class MqttTarget(val url: String, val user: String, val password: String, val topicTemplate: String, val deviceId: String) {

    /**
     * slgr/{device_id}/{sensor} -> slgr/ab12cd34/accel. + and # are only for listening: the library
     * refuses to publish to them (IllegalArgumentException), so they become _, also in the template.
     */
    fun topic(sensor: String): String =
        topicTemplate.replace("{device_id}", deviceId).replace("{sensor}", sensor).replace('#', '_').replace('+', '_')

    /** Connects and stays connected. Background thread. */
    fun connect(callback: MqttCallbackExtended?, reconnect: Boolean): MqttAsyncClient {
        val uri = URI(url.trim())
        val host = uri.host ?: throw IllegalArgumentException("The address looks like this: tcp://192.168.1.10:1883")
        val plain = uri.scheme == "tcp" || uri.scheme == "ws"
        // With TLS the certificate belongs to the name, so the name must stay.
        val target = if (plain && host.endsWith(".local", ignoreCase = true)) Net.withHost(url.trim(), host, Net.resolve(host)) else url.trim()
        val client = MqttAsyncClient(target, "slgr-$deviceId" + if (reconnect) "" else "-test", MemoryPersistence())
        if (callback != null) client.setCallback(callback)
        val options = MqttConnectOptions()
        options.isAutomaticReconnect = reconnect
        options.isCleanSession = true
        options.connectionTimeout = 10
        options.maxInflight = 1000
        options.maxReconnectDelay = 30_000
        if (user.isNotEmpty()) options.userName = user
        if (password.isNotEmpty()) options.password = password.toCharArray()
        try {
            client.connect(options).waitForCompletion(15_000)
        } catch (e: MqttException) {
            try {
                client.disconnectForcibly(0, 500, false)
                client.close(true)
            } catch (again: MqttException) {
                Log.w("SLGR", "mqtt", again)
            }
            throw e
        }
        return client
    }

    companion object {
        fun load(context: Context) = MqttTarget(
            Settings.mqttUrl.get(context), Settings.mqttUser.get(context), Settings.mqttPassword.get(context),
            Settings.mqttTopic.get(context).ifEmpty { Settings.mqttTopic.default }, Settings.deviceId(context),
        )

        /** Null if a message could be published. Background thread. */
        fun test(context: Context): String? {
            val target = load(context)
            return try {
                val client = target.connect(null, reconnect = false)
                client.publish(target.topic("test"), "{\"test\":1}".toByteArray(), 0, false).waitForCompletion(5000)
                client.disconnect().waitForCompletion(3000)
                client.close()
                null
            } catch (e: Exception) {
                describe(e)
            }
        }

        fun describe(e: Exception): String = e.cause?.message ?: e.message ?: e.toString()
    }
}

/**
 * Publishes the live data to the user's own MQTT broker, and listens to its commands (if wanted) and
 * to the messages that rules wait for. Callbacks come on a thread of the library.
 */
class MqttLink(
    private val target: MqttTarget, private val clock: SessionClock, private val sessionId: String,
    private val everyMs: Long, private val topics: List<String>, private val commandTopic: String?,
    private val onMessage: (topic: String, text: String) -> Unit, private val onCommand: (String) -> Unit,
) : (Sample) -> Unit {

    private class Text(val topic: String, val text: String)

    /** Sample or Text. Waits here while there is no connection; when it is full, the oldest go. */
    private val waiting = LinkedBlockingQueue<Any>(MAX_WAITING)
    @Volatile private var client: MqttAsyncClient? = null
    private val stopping = CountDownLatch(1)
    private val running get() = stopping.count > 0
    private val messageIds = HashMap<String, Long>()
    private var sent = 0L
    @Volatile private var lost = 0L
    private val thread = Thread(::loop, "mqtt")

    fun start() = thread.start()

    override fun invoke(sample: Sample) {
        while (!waiting.offer(sample)) if (waiting.poll() != null) lost++
    }

    /** Any thread. At once if there is a connection, else later. */
    fun publish(topic: String, text: String) {
        try {
            val c = client
            if (c != null && c.isConnected) {
                c.publish(topic, text.toByteArray(), 0, false)
                return
            }
        } catch (e: MqttException) {
            Log.w("SLGR", "mqtt", e)
        } catch (e: IllegalArgumentException) {   // not a topic one can publish to; the queue would not help
            Log.w("SLGR", "mqtt", e)
            return
        }
        waiting.offer(Text(topic, text))
    }

    /** Blocks for a moment; without a connection the rest is not sent (it is in the recording, of course). */
    fun stop() {
        stopping.countDown()
        thread.join(5_000)
    }

    private val callback = object : MqttCallbackExtended {
        override fun connectComplete(again: Boolean, uri: String) {
            Streams.status["MQTT"] = "Connected"
            val all = topics + listOfNotNull(commandTopic)
            if (all.isEmpty()) return
            try {
                client?.subscribe(all.toTypedArray(), IntArray(all.size))
            } catch (e: MqttException) {
                Log.w("SLGR", "mqtt", e)
            } catch (e: IllegalArgumentException) {   // a topic of a rule that is not a valid filter, e.g. a/#/b
                Log.w("SLGR", "mqtt", e)
                Streams.status["MQTT"] = "Connected, but cannot listen: ${e.message}"
            }
        }

        override fun connectionLost(e: Throwable?) {
            Streams.status["MQTT"] = "Connection lost, trying again"
        }

        override fun messageArrived(topic: String, message: MqttMessage) {
            if (message.payload.size > MAX_MESSAGE) return
            val text = message.payload.toString(Charsets.UTF_8)
            if (topic == commandTopic) {
                if (!message.isRetained) onCommand(text)   // an old one must not act again
            } else onMessage(topic, text)
        }

        override fun deliveryComplete(token: IMqttDeliveryToken?) {}
    }

    private fun loop() {
        var nextTry = 0L
        while (running || waiting.isNotEmpty()) {
            var c = client
            if (c == null && running && SystemClock.elapsedRealtime() >= nextTry) {
                try {
                    Streams.status["MQTT"] = "Connecting ..."
                    c = target.connect(callback, reconnect = true)
                    client = c
                    callback.connectComplete(false, "")   // the first time, client was not set yet
                } catch (e: Exception) {
                    Streams.status["MQTT"] = MqttTarget.describe(e)
                    nextTry = SystemClock.elapsedRealtime() + 10_000
                }
            }
            if (c == null || !c.isConnected) {
                if (!running) break
                stopping.await(200, TimeUnit.MILLISECONDS)
                continue
            }
            if (everyMs > 0) stopping.await(everyMs, TimeUnit.MILLISECONDS)   // returns at once when stopping
            val batch = ArrayList<Any>()
            waiting.poll(200, TimeUnit.MILLISECONDS)?.let { batch += it }
            waiting.drainTo(batch, MAX_BATCH)
            try {
                publish(c, batch)
            } catch (e: MqttException) {   // the connection broke
                lost += batch.size
            } catch (e: IllegalArgumentException) {   // refused by the library; must not end this thread (and the app)
                lost += batch.size
                Streams.status["MQTT"] = MqttTarget.describe(e)
            }
        }
        val c = client ?: return
        try {
            if (c.isConnected) c.disconnect(1000).waitForCompletion(3000)
            c.close(true)
        } catch (e: MqttException) {
            Log.w("SLGR", "mqtt", e)
        }
    }

    private fun publish(c: MqttAsyncClient, batch: List<Any>) {
        var last: IMqttDeliveryToken? = null
        for (t in batch.filterIsInstance<Text>()) c.publish(t.topic, t.text.toByteArray(), 0, false)
        for ((name, list) in batch.filterIsInstance<Sample>().groupBy { it.name }) {
            for (part in if (everyMs > 0) list.chunked(1000) else list.map { listOf(it) }) {
                val items = part.mapNotNull { Payload.item(it, clock) }
                if (items.isEmpty()) continue
                val id = (messageIds[name] ?: 0L) + 1
                messageIds[name] = id
                val topic = target.topic(Payload.nameOf(part[0]))
                last = c.publish(topic, Payload.body(items, id, sessionId, target.deviceId).toByteArray(), 0, false)
                sent++
            }
        }
        last?.waitForCompletion(10_000)   // a slow network must not fill the memory
        if (c.isConnected) Streams.status["MQTT"] = "$sent messages sent" + if (lost > 0) " · $lost samples lost" else ""
    }

    private companion object {
        const val MAX_WAITING = 50_000
        const val MAX_BATCH = 5_000
        const val MAX_MESSAGE = 10_000
    }
}
