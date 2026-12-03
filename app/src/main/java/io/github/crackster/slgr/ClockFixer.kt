package io.github.crackster.slgr

import android.os.SystemClock

/**
 * Converts hardware timestamps to the one clock used in every CSV:
 * SystemClock.elapsedRealtimeNanos() (Linux CLOCK_BOOTTIME).
 *
 * Why this is needed: Android has two "time since boot" clocks.
 *   - System.nanoTime()        = CLOCK_MONOTONIC, stops while the CPU is suspended
 *   - elapsedRealtimeNanos()   = CLOCK_BOOTTIME,  keeps counting during suspend
 * After a night in your pocket they can differ by hours. Sensors should report
 * BOOTTIME, but video frames that go into an encoder normally arrive in MONOTONIC.
 *
 * How: at the first timestamp we compute how old it would be on each clock. A
 * timestamp cannot come from the future, so:
 *   - not in the future on MONOTONIC -> it is MONOTONIC (the smaller clock)
 *   - otherwise                      -> it is BOOTTIME
 * The difference between the clocks is constant while recording, because our
 * wake lock prevents CPU suspend. So we measure it once and then just add it.
 *
 * Use one ClockFixer per data source, always from the same thread.
 */
class ClockFixer {
    /** Which clock the source uses; written to session.json. */
    @Volatile var base = "no_data"
        private set

    /** What we add to the raw timestamps; written to session.json. */
    @Volatile var offsetNs = 0L
        private set

    fun toElapsed(rawNs: Long): Long {
        if (base == "no_data") detect(rawNs)
        return rawNs + offsetNs
    }

    private fun detect(rawNs: Long) {
        // Read one clock before and after the other, so the average matches the middle one.
        val before = SystemClock.elapsedRealtimeNanos()
        val monotonic = System.nanoTime()
        val boottime = (before + SystemClock.elapsedRealtimeNanos()) / 2
        val ageOnMonotonic = monotonic - rawNs
        val ageOnBoottime = boottime - rawNs

        if (boottime - monotonic < SAME_NS && ageOnBoottime in -SLACK_NS..MAX_AGE_NS) {
            base = "both_equal"   // phone has not slept since boot, nothing to correct
        } else if (ageOnMonotonic in -SLACK_NS..MAX_AGE_NS) {
            base = "monotonic"
            offsetNs = boottime - monotonic
        } else if (ageOnBoottime in -SLACK_NS..MAX_AGE_NS) {
            base = "elapsedRealtime"
            offsetNs = 0
        } else {
            // Neither clock fits (broken driver). Align to arrival time: spacing between
            // samples stays right but there is a constant delay of some milliseconds.
            base = "unknown_aligned_to_arrival"
            offsetNs = boottime - rawNs
        }
    }

    private companion object {
        const val SAME_NS = 1_000_000L         // clocks closer than 1 ms count as equal
        const val SLACK_NS = 5_000_000L        // tolerate 5 ms "in the future" (driver rounding)
        const val MAX_AGE_NS = 10_000_000_000L // older than 10 s = wrong clock
    }
}
