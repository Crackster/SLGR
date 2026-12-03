package io.github.crackster.slgr

/**
 * Puts irregular samples of one value onto a regular time grid. Add samples in time order.
 *
 * Values that may be mixed (accelerations, pressure ...) are interpolated linearly. All others
 * (angles, states, counters) keep the last known value. Gaps longer than [maxGapNs] stay empty.
 */
class Interpolator(
    private val numbers: DoubleArray, private val startNs: Long, private val stepNs: Long,
    private val linear: Boolean, private val maxGapNs: Long,
) {
    private var lastT = Long.MIN_VALUE
    private var lastValue = Double.NaN

    fun add(t: Long, value: Double) {
        if (lastT != Long.MIN_VALUE && t >= lastT && t - lastT <= maxGapNs) fill(lastT, t, value)
        val row = Math.floorDiv(t - startNs, stepNs)
        if (Math.floorMod(t - startNs, stepNs) == 0L && row in numbers.indices) numbers[row.toInt()] = value   // exactly on the grid
        lastT = t
        lastValue = value
    }

    /** All grid points after [from] and up to [to]. */
    private fun fill(from: Long, to: Long, value: Double) {
        val first = (Math.floorDiv(from - startNs, stepNs) + 1).coerceAtLeast(0)
        val last = Math.floorDiv(to - startNs, stepNs).coerceAtMost(numbers.size - 1L)
        for (r in first..last) {
            val t = startNs + r * stepNs
            numbers[r.toInt()] =
                if (linear && to > from) lastValue + (value - lastValue) * (t - from).toDouble() / (to - from)
                else if (t == to) value
                else lastValue
        }
    }
}
