package io.github.crackster.slgr

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** One reading on its way to the screen, the rules and the streams. [t] = elapsedRealtimeNanos. */
class Sample(val name: String, val t: Long, val keys: List<String>, val values: DoubleArray, val text: String = "")

/** The newest readings of one sensor. */
class LiveChannel(val keys: List<String>) {
    private val rows = ArrayDeque<DoubleArray>()
    @Volatile var count = 0L
        private set
    @Volatile var last: DoubleArray = DoubleArray(0)
        private set
    @Volatile var lastNs = 0L
        private set

    @Synchronized
    fun add(t: Long, values: DoubleArray) {
        if (rows.size == LENGTH) rows.removeFirst()
        rows.addLast(values)
        last = values
        lastNs = t
        count++
    }

    /** The last [LENGTH] readings, oldest first. */
    @Synchronized
    fun snapshot(): List<DoubleArray> = rows.toList()

    companion object {
        const val LENGTH = 100
    }
}

/**
 * Every reading passes through here: the cards on the screen look at [channels]; rules and streams
 * subscribe. Subscribers must be quick and must never throw.
 */
object LiveHub {
    val channels = ConcurrentHashMap<String, LiveChannel>()
    private val subscribers = CopyOnWriteArrayList<(Sample) -> Unit>()
    private val pausedSubscribers = CopyOnWriteArrayList<(Sample) -> Unit>()

    /** [whilePaused]: also gets the readings of a pause (see [publishPaused]), e.g. for a rule that resumes. */
    fun subscribe(subscriber: (Sample) -> Unit, whilePaused: Boolean = false) {
        subscribers += subscriber
        if (whilePaused) pausedSubscribers += subscriber
    }

    fun unsubscribe(subscriber: (Sample) -> Unit) {
        subscribers -= subscriber
        pausedSubscribers -= subscriber
    }

    /** Does anybody want the readings of a pause? If not, the sources need not make them. */
    val wantsPaused get() = pausedSubscribers.isNotEmpty()

    /** A reading taken during a pause: not recorded, streamed or shown, only checked by the rules. */
    fun publishPaused(sample: Sample) {
        for (s in pausedSubscribers) s(sample)
    }

    /** A reading that belongs to a recording. */
    fun publish(sample: Sample) {
        show(sample)
        for (s in subscribers) s(sample)
    }

    fun publish(name: String, t: Long, keys: List<String>, vararg values: Double) = publish(Sample(name, t, keys, values))

    /** Only for the screen: before START, or from another phone. */
    fun show(sample: Sample) {
        if (sample.values.isEmpty()) return
        var channel = channels[sample.name]
        if (channel == null || channel.keys.size != sample.keys.size) {
            channel = LiveChannel(sample.keys)
            channels[sample.name] = channel
        }
        channel.add(sample.t, sample.values)
    }

    /** Samples since the last [clear]. */
    fun count(): Long = channels.values.sumOf { it.count }

    fun clear() = channels.clear()
}
