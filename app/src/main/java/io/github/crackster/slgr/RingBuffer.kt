package io.github.crackster.slgr

import java.util.concurrent.atomic.AtomicLong

/**
 * Hands samples from the sensor thread to the writer thread without locks, waiting or new
 * objects, so a slow disk or network can never delay a sensor. One thread may push, one may drain.
 *
 * [width] = most values per sample; longer ones are cut. If the writer falls behind by more than
 * [capacity] samples, new ones are thrown away and counted in [dropped].
 */
class RingBuffer(private val capacity: Int, private val width: Int) {
    private val channels = IntArray(capacity)
    private val times = LongArray(capacity)
    private val sizes = IntArray(capacity)
    private val values = FloatArray(capacity * width)
    private val written = AtomicLong()   // samples pushed so far; only the pushing thread changes it
    private val read = AtomicLong()      // samples drained so far; only the draining thread changes it
    private val copy = FloatArray(width)

    @Volatile var dropped = 0L
        private set

    fun push(channel: Int, t: Long, v: FloatArray, size: Int = v.size): Boolean {
        val w = written.get()
        if (w - read.get() >= capacity) {
            dropped++
            return false
        }
        val slot = (w % capacity).toInt()
        val n = minOf(size, width)
        channels[slot] = channel
        times[slot] = t
        sizes[slot] = n
        System.arraycopy(v, 0, values, slot * width, n)
        written.set(w + 1)   // only now can the other thread see the sample
        return true
    }

    /**
     * Calls [onSample] with channel, time, values and their number, oldest first. The array is used
     * again for the next sample. Returns how many there were.
     */
    fun drain(onSample: (Int, Long, FloatArray, Int) -> Unit): Int {
        var r = read.get()
        val end = written.get()
        val count = (end - r).toInt()
        while (r < end) {
            val slot = (r % capacity).toInt()
            val n = sizes[slot]
            System.arraycopy(values, slot * width, copy, 0, n)
            val channel = channels[slot]
            val t = times[slot]
            read.set(++r)   // the slot may be used again
            onSample(channel, t, copy, n)
        }
        return count
    }
}
