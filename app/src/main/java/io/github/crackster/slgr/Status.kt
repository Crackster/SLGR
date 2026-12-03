package io.github.crackster.slgr

/**
 * What the screen shows. "object" = a single global instance, like a global struct in C.
 * The service writes it, the activity reads it twice per second.
 * @Volatile = other threads always see the newest value.
 */
object Status {
    enum class State { IDLE, RECORDING, SAVING }

    @Volatile var state = State.IDLE
    @Volatile var startElapsedNs = 0L
    @Volatile var paused = false
    @Volatile var pauseStartNs = 0L        // start of the newest pause
    @Volatile var pauseEndNs = 0L          // its end; far in the future while it lasts
    @Volatile var pausedNs = 0L            // total length of the finished pauses
    @Volatile var frames = 0L              // video frames or photos so far
    @Volatile var samples = 0L             // of all sensors
    @Volatile var bytes = 0L               // of the files so far
    @Volatile var accelEnabled = true     // false = not selected or not on this phone
    @Volatile var accelHz = 0.0
    @Volatile var gpsSelected = true      // false = switched off in the settings
    @Volatile var gpsEnabled = true       // false = Location is off in the phone settings
    @Volatile var gpsFixElapsedNs = 0L     // 0 = no fix yet
    @Volatile var gpsAccuracyM = -1f       // -1 = not reported
    @Volatile var gpsSpeedMps = -1f        // -1 = not reported
    @Volatile var message = ""             // warnings and errors, shown in red

    const val WARN_FREE_BYTES = 1_000_000_000L   // below 1 GB: show a warning
    const val STOP_FREE_BYTES = 300_000_000L     // below 300 MB: stop recording

    /** How long has been recorded at time [now], without the pauses. */
    fun recordedNs(now: Long): Long = (if (paused) pauseStartNs else now) - startElapsedNs - pausedNs

    /** Was the recording paused at time [t]? Data arrives late (a video frame up to a second), so its own time decides. */
    fun pausedAt(t: Long): Boolean = t >= pauseStartNs && t < pauseEndNs

    /** Call when a new recording starts. */
    fun reset() {
        startElapsedNs = 0L
        paused = false
        pauseStartNs = 0L
        pauseEndNs = 0L
        pausedNs = 0L
        frames = 0L
        samples = 0L
        bytes = 0L
        accelEnabled = true
        accelHz = 0.0
        gpsSelected = true
        gpsEnabled = true
        gpsFixElapsedNs = 0L
        gpsAccuracyM = -1f
        gpsSpeedMps = -1f
        message = ""
    }
}
