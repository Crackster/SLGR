package io.github.crackster.slgr

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.KeyEvent

/**
 * Writes a row to events.csv when VOLUME DOWN or a Bluetooth media button is pressed, or a
 * label is chosen on the screen.
 *
 * Two ways lead from the keys to mark():
 *   1. App on screen:            MainActivity.dispatchKeyEvent() gets the key.
 *   2. Screen off / other app:   Android gives keys to the active "media session". We pretend
 *      to be a music player with its own volume control, so VOLUME DOWN arrives here.
 *
 * Create and use on the main thread.
 */
class EventMarker(private val context: Context, private val csv: DataFile) {

    @Volatile var count = 0L
        private set
    /** Called after each marker with its time and label. */
    var onMark: (Long, String) -> Unit = { _, _ -> }
    private val keyLabel = Settings.markerLabel.get(context)
    private val vibrate = Settings.markerVibrate.isOn(context)
    private var lastMarkNs = 0L
    private var silence: AudioTrack? = null

    private val session = MediaSession(context, "SLGR")

    // USAGE_ALARM because ordinary vibrations may be blocked while the screen is off.
    private val vibrationUsage = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
    @Suppress("DEPRECATION")   // the new API does not exist on Android 10
    private val vibrator: Vibrator =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java).defaultVibrator
        else context.getSystemService(Vibrator::class.java)

    fun start() {
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(intent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                if (event != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) mark()
                return true
            }
        })
        session.setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
            override fun onAdjustVolume(direction: Int) {   // -1 = down, +1 = up, 0 = released
                if (direction < 0) mark()
            }
        })
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .setActions(PlaybackState.ACTION_PLAY_PAUSE)
                .build()
        )
        session.isActive = true
        playSilence()
    }

    fun stop() {
        session.isActive = false
        session.release()
        silence?.release()
        silence = null
    }

    /** A key was pressed. Ignored while paused: there is no data to mark, and no vibration tells you so. */
    fun mark() {
        if (Status.paused) return
        val now = SystemClock.elapsedRealtimeNanos()
        // Holding the key down repeats it; count that as one press.
        val sinceLast = now - lastMarkNs
        lastMarkNs = now
        if (sinceLast < DEBOUNCE_NS) return

        write(now, keyLabel)
        if (vibrate) vibrate(80)
    }

    /** Any thread. [now] is when it happened, which can be before the label was typed. */
    @Synchronized
    fun write(now: Long, label: String) {
        csv.line("$now,${DataFile.quote(label)}")
        count++
        onMark(now, label)
    }

    /** Pause and resume are in events.csv too, but do not count as markers. */
    fun writeState(now: Long, state: String) = csv.line("$now,$state")

    fun vibrate(ms: Long) {
        @Suppress("DEPRECATION")
        vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE), vibrationUsage)
    }

    /**
     * Android sends Bluetooth media buttons to the app that last played sound. One second of
     * silence makes that us. Nice to have, so a failure here is only logged.
     */
    private fun playSilence() {
        try {
            val samples = ShortArray(8000)   // 1 s at 8 kHz, all zeros
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(8000)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            silence = track
            track.write(samples, 0, samples.size)
            track.play()
        } catch (e: Exception) {
            Log.w("SLGR", "Bluetooth media buttons may not work", e)
        }
    }

    companion object {
        private const val DEBOUNCE_NS = 300_000_000L

        /** Keys that set a marker while the app is on screen. */
        val KEYS = setOf(
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        )
    }
}
