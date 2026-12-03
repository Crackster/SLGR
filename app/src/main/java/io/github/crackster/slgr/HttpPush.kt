package io.github.crackster.slgr

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Sends the live data in batches to the user's own web server (HTTP POST). What cannot be sent waits
 * on disk and is sent later, in the right order.
 */
class HttpPush(
    context: Context, private val clock: SessionClock, private val sessionId: String,
    private val url: String, private val headers: List<Pair<String, String>>, private val rhythm: Rhythm,
) : (Sample) -> Unit {

    /** Every so many milliseconds, or every so many samples (then at least every 10 s). */
    class Rhythm(val ms: Long, val samples: Int) {
        companion object {
            /** "500 ms", "5 s" or "100 samples" */
            fun of(text: String): Rhythm {
                val n = Settings.number(text)
                return when {
                    text.endsWith("samples") -> Rhythm(10_000, n)
                    text.endsWith("ms") -> Rhythm(n.toLong(), Int.MAX_VALUE)
                    else -> Rhythm(n * 1000L, Int.MAX_VALUE)
                }
            }
        }
    }

    private val deviceId = Settings.deviceId(context)
    private val queue = RetryQueue(context)
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private var waiting = ArrayList<Sample>()
    private var lost = 0L             // samples or messages, because memory or disk was full
    private var running = true
    private var messageId = 0L
    private var sent = 0L
    private var pauseMs = 0L          // after a failure
    private var nextTryMs = 0L
    private val thread = Thread(::loop, "http push")

    fun start() = thread.start()

    /** Any thread; only stores the sample. */
    override fun invoke(sample: Sample) = lock.withLock {
        if (waiting.size >= MAX_WAITING) lost++ else waiting.add(sample)
        if (waiting.size >= rhythm.samples) wake.signal()
    }

    /** Sends the rest; what does not work stays on disk. Blocks for a few seconds at most. */
    fun stop() {
        lock.withLock {
            running = false
            wake.signal()
        }
        thread.join(8_000)   // after that it goes on alone
    }

    private fun loop() {
        while (true) {
            val batch: List<Sample>
            val last: Boolean
            lock.withLock {
                val end = System.nanoTime() + rhythm.ms * 1_000_000
                while (running && waiting.size < rhythm.samples) {
                    val left = end - System.nanoTime()
                    if (left <= 0) break
                    wake.awaitNanos(left)
                }
                batch = waiting
                waiting = ArrayList()
                last = !running
            }
            if (last && pauseMs > 0) nextTryMs = Long.MAX_VALUE   // the server is away: straight to the disk
            for (part in batch.chunked(MAX_PER_MESSAGE)) {
                val items = part.mapNotNull { Payload.item(it, clock) }
                if (items.isEmpty()) continue
                send(Payload.body(items, ++messageId, sessionId, deviceId))
            }
            sendQueue(if (last) 5_000 else 2_000)
            report()
            if (last) break
        }
        queue.close()
    }

    private fun send(body: String) {
        // Something older waits: keep the order.
        if (queue.count(url) > 0 || SystemClock.elapsedRealtime() < nextTryMs || !post(body)) lost += queue.add(url, body)
    }

    private fun sendQueue(budgetMs: Long) {
        val end = SystemClock.elapsedRealtime() + budgetMs
        while (SystemClock.elapsedRealtime() < end && SystemClock.elapsedRealtime() >= nextTryMs) {
            val entry = queue.first(url) ?: return
            if (!post(entry.body)) return
            queue.remove(entry)
        }
    }

    private fun post(body: String): Boolean {
        val error = attempt(url, headers, body)
        if (error == null) {
            sent++
            pauseMs = 0
            nextTryMs = 0
            return true
        }
        pauseMs = (pauseMs * 2).coerceIn(1_000, 30_000)
        nextTryMs = SystemClock.elapsedRealtime() + pauseMs
        Streams.status["HTTP"] = error
        return false
    }

    private fun report() {
        val n = queue.count(url)
        val problem = if (n > 0) Streams.status["HTTP"]?.substringBefore(" · ").takeIf { pauseMs > 0 } else null
        Streams.status["HTTP"] = listOfNotNull(
            problem, "$sent messages sent", if (n > 0) "$n waiting" else null, if (lost > 0) "$lost lost" else null,
        ).joinToString(" · ")
    }

    companion object {
        private const val MAX_WAITING = 100_000
        private const val MAX_PER_MESSAGE = 5_000

        /** Null if it worked. Background thread. */
        fun attempt(url: String, headers: List<Pair<String, String>>, body: String): String? = try {
            val code = Net.post(url, headers, body)
            if (code in 200..299) null else "The server answered $code"
        } catch (e: Exception) {   // also: not an address at all
            e.message ?: e.toString()
        }

        /** Background thread. */
        fun test(context: Context, url: String, headers: List<Pair<String, String>>): String? {
            val now = System.currentTimeMillis() * 1_000_000
            val item = JSONObject().put("name", "test").put("time", now).put("values", JSONObject().put("ok", 1))
            return attempt(url, headers, Payload.body(listOf(item), 0, "test", Settings.deviceId(context)))
        }

        /** Sends what is left from earlier recordings. Returns an error or null. Background thread. */
        fun sendRest(context: Context, url: String, headers: List<Pair<String, String>>): String? = RetryQueue(context).use { queue ->
            while (true) {
                val entry = queue.first(url) ?: break
                val error = attempt(url, headers, entry.body)
                if (error != null) return@use error
                queue.remove(entry)
            }
            null
        }
    }
}
