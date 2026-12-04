package io.github.crackster.slgr

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.IOException
import kotlin.math.abs

/** Photo file and its time in seconds since START. */
/** [rotation] = degrees to turn the picture clockwise to see it upright, from photos.csv. */
class PhotoTime(val seconds: Float, val file: File, val rotation: Int = 0)

/** Which place in the video and in the sound belongs to which time. Plain arithmetic, can be tested. */
class MediaTimes(private val times: LongArray, private val positionsMs: LongArray) {

    /** Place in the file, in ms. Null if nothing was recorded at that time. */
    fun position(t: Long): Long? {
        if (times.isEmpty() || t < times[0] || t > times.last() + MAX_AFTER_NS) return null
        val i = index(times, t)
        val inside = if (i + 1 < times.size) minOf((t - times[i]) / 1_000_000, positionsMs[i + 1] - positionsMs[i]) else (t - times[i]) / 1_000_000
        return positionsMs[i] + inside.coerceAtLeast(0)
    }

    /** The closest place that was recorded, for showing a picture while the playback stands still. */
    fun nearest(t: Long): Long? = when {
        times.isEmpty() -> null
        t < times[0] -> positionsMs[0]
        else -> position(minOf(t, times.last()))
    }

    fun time(positionMs: Long): Long? {
        if (times.isEmpty()) return null
        val i = index(positionsMs, positionMs)
        return times[i] + (positionMs - positionsMs[i]).coerceAtLeast(0) * 1_000_000
    }

    /** The last entry that is not larger than [x]. */
    private fun index(list: LongArray, x: Long): Int {
        val i = list.binarySearch(x)
        return (if (i >= 0) i else -i - 2).coerceIn(0, list.size - 1)
    }

    companion object {
        private const val MAX_AFTER_NS = 500_000_000L

        /**
         * Video: the file has no gaps, so a pause counts as one frame (see VideoRecorder.writeFrame).
         * [pauses] = begin and end of each pause.
         */
        fun video(frames: LongArray, pauses: List<Pair<Long, Long>>, fps: Double): MediaTimes {
            val frameNs = if (fps > 0) (1e9 / fps).toLong() else 33_333_333L
            val positions = LongArray(frames.size)
            var ns = 0L
            for (i in 1 until frames.size) {
                val paused = pauses.any { (begin, end) -> begin < frames[i] && end > frames[i - 1] }
                ns += if (paused) frameNs else frames[i] - frames[i - 1]
                positions[i] = ns / 1_000_000
            }
            return MediaTimes(frames, positions)
        }

        /** Sound: each row of "loudness" says which sample was captured when. */
        fun sound(times: LongArray, firstSamples: LongArray, rate: Int) =
            MediaTimes(times, LongArray(times.size) { firstSamples[it] * 1000 / rate })
    }
}

/**
 * Plays video and sound of a recording together. The video leads if there is one, then the sound,
 * else a plain clock. Main thread.
 */
class SessionPlayer(
    private val startNs: Long, private val endNs: Long,
    private val video: Pair<File, MediaTimes>?, private val sound: Pair<File, MediaTimes>?,
    private val onTime: (Float) -> Unit, private val onEnd: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var videoPlayer: MediaPlayer? = null
    private var soundPlayer: MediaPlayer? = null
    var isPlaying = false
        private set
    private var now = startNs            // the time that is shown
    private var clockNow = 0L            // "now" when the plain clock was started
    private var clockMs = 0L

    /** Call when the surface for the pictures is there. */
    fun setSurface(surface: Surface) {
        val (file, _) = video ?: return
        videoPlayer?.release()
        videoPlayer = prepare(file)?.apply { setSurface(surface) }
        seek(seconds())
    }

    fun surfaceGone() {
        videoPlayer?.release()
        videoPlayer = null
    }

    init {
        sound?.let { soundPlayer = prepare(it.first) }
    }

    private fun prepare(file: File): MediaPlayer? {
        val player = MediaPlayer()
        return try {
            player.setDataSource(file.path)
            player.prepare()
            player
        } catch (e: IOException) {
            Log.w("SLGR", "cannot play ${file.name}", e)
            player.release()
            null
        }
    }

    private fun seconds() = ((now - startNs) / 1e9).toFloat()

    fun seek(seconds: Float) {
        now = (startNs + (seconds * 1e9).toLong()).coerceIn(startNs, endNs)
        for ((player, times) in listOf(videoPlayer to video?.second, soundPlayer to sound?.second)) {
            if (player == null || times == null) continue
            // While playing, a time without video (before its first frame, after it ended early) stops
            // the player; else it would play on from its edge and pull the time back there.
            // tick() starts it again when the time reaches it. Standing still: show the closest picture.
            if (isPlaying && times.position(now) == null) {
                if (player.isPlaying) player.pause()
            } else times.nearest(now)?.let { player.seekTo(it, MediaPlayer.SEEK_CLOSEST) }
        }
        clockNow = now
        clockMs = SystemClock.elapsedRealtime()
        onTime(seconds())
    }

    fun play() {
        if (isPlaying) return
        if (now >= endNs) seek(0f)
        isPlaying = true
        clockNow = now
        clockMs = SystemClock.elapsedRealtime()
        tick()
    }

    fun pause() {
        isPlaying = false
        handler.removeCallbacks(tickLater)
        videoPlayer?.let { if (it.isPlaying) it.pause() }
        soundPlayer?.let { if (it.isPlaying) it.pause() }
    }

    fun release() {
        pause()
        videoPlayer?.release()
        soundPlayer?.release()
        videoPlayer = null
        soundPlayer = null
    }

    private val tickLater = Runnable { tick() }

    private fun tick() {
        if (!isPlaying) return
        val clock = clockNow + (SystemClock.elapsedRealtime() - clockMs) * 1_000_000
        val leader = follow(videoPlayer, video?.second) ?: follow(soundPlayer, sound?.second)
        now = leader ?: clock
        if (leader != null) {   // the clock takes over where the film ends
            clockNow = leader
            clockMs = SystemClock.elapsedRealtime()
        }
        // The sound follows the video.
        val s = soundPlayer
        val wanted = sound?.second?.position(now)
        if (s != null && videoPlayer != null && leader != null && wanted != null && abs(s.currentPosition - wanted) > MAX_DRIFT_MS)
            s.seekTo(wanted, MediaPlayer.SEEK_CLOSEST)
        for ((player, times) in listOf(videoPlayer to video?.second, soundPlayer to sound?.second)) {
            if (player == null || times == null) continue
            val position = times.position(now)
            if (position == null && player.isPlaying) player.pause()
            if (position != null && !player.isPlaying && position < player.duration - 100) {
                player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                player.start()
            }
        }
        if (now >= endNs) {
            now = endNs
            pause()
            onTime(seconds())
            onEnd()
            return
        }
        onTime(seconds())
        handler.postDelayed(tickLater, 50)
    }

    /** The time the player is at; null if it does not lead at the moment. */
    private fun follow(player: MediaPlayer?, times: MediaTimes?): Long? =
        if (player == null || times == null || !player.isPlaying) null else times.time(player.currentPosition.toLong())

    private companion object {
        const val MAX_DRIFT_MS = 150
    }
}
