package io.github.crackster.slgr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

/** One recording in detail: pictures and sound, plots that can be zoomed, the way, the markers. */
/** [startSeconds]: where to begin, e.g. where it was before the screen was turned. */
class SessionViewer(
    activity: Activity, private val item: RecordingItem, private val menu: RecordingsMenu, private val startSeconds: Float,
    private val onBack: () -> Unit,
) : Page(activity) {

    /** What is read once in the background. */
    private class Loaded(
        val startNs: Long, val endNs: Long, val choices: List<String>,
        val video: Pair<File, MediaTimes>?, val sound: Pair<File, MediaTimes>?, val photos: List<PhotoTime>,
        val track: List<TrackPoint>, val marks: List<TrackMarker>, val map: OfflineMap?, val rotation: Int,
        val turnedByPlayer: Int,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var loaded: Loaded? = null
    private var player: SessionPlayer? = null
    private var slider: SeekBar? = null
    private var timeText: TextView? = null
    private var playButton: Button? = null
    private var photoView: ImageView? = null
    private var shownPhoto: File? = null
    private var trackView: TrackView? = null
    private var plotColumn: LinearLayout? = null
    private val plots = LinkedHashMap<String, PlotView>()
    private val loaders = HashMap<String, PlotLoader>()
    private var rangeFrom = Float.NaN   // visible part of all plots; NaN = everything
    private var rangeTo = Float.NaN
    private var now = 0f
    private var closed = false

    /** For opening it again after a rotation. */
    val sessionName: String get() = item.session.name
    val seconds: Float get() = now

    override fun fill() {
        title(item.title)
        val facts = listOf(
            if (item.notes.name.isEmpty()) "" else item.date, duration(), Formatter.formatFileSize(activity, item.size), item.place,
            item.notes.tags, item.sensors.joinToString(", ") { SensorKind.titleOf(it) },
        )
        text(facts.filter { it.isNotEmpty() }.joinToString(" · "))
        if (item.notes.note.isNotEmpty()) text(item.notes.note)
        button("Share, name or delete", R.drawable.ic_share) { menu.showOne(item) }
        button("Back to the list", R.drawable.ic_recordings) { onBack() }
        val data = loaded
        if (data == null) {
            text("Loading ...")
            load()
        } else show(data)
    }

    private fun duration() = if (item.seconds < 0) "not finished" else "${item.seconds / 60} min ${item.seconds % 60} s"

    private fun load() = worker.execute {
        val result = try {
            read()
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {   // damaged files
            android.util.Log.w("SLGR", "cannot open the recording", e)
            null
        }
        handler.post {
            if (closed) return@post
            if (result == null) text("This recording could not be read.")
            else {
                loaded = result
                refresh()
            }
        }
    }

    // ------------------------------------------------------------- reading

    private fun read(): Loaded {
        val session = item.session
        val info = InfoFile.read(session, "session")
        val startNs = info.optLong("start_elapsed_ns")
        val endNs = info.optLong("stop_elapsed_ns")
        val pauses = mutableListOf<Pair<Long, Long>>()
        val marks = mutableListOf<TrackMarker>()
        var pauseBegin = 0L
        rows(session, "events") { t, c ->
            when (c[1]) {
                "pause" -> pauseBegin = t
                "resume" -> if (pauseBegin != 0L) pauses += pauseBegin to t
                else -> marks += TrackMarker(seconds(t, startNs), c[1])
            }
        }
        val track = mutableListOf<TrackPoint>()
        rows(session, "gps") { t, c ->
            val lat = c[2].toDoubleOrNull()
            val lon = c[3].toDoubleOrNull()
            if (lat != null && lon != null) track += TrackPoint(seconds(t, startNs), lat, lon)
        }
        val photos = mutableListOf<PhotoTime>()
        rows(session, "photos") { t, c ->
            photos += PhotoTime(seconds(t, startNs), File(session, c[1]), c.getOrNull(2)?.toIntOrNull() ?: 0)
        }

        var video: Pair<File, MediaTimes>? = null
        val videoInfo = info.optJSONObject("video")
        val videoFile = videoInfo?.let { File(session, it.optString("file", "video.mp4")) }
        if (videoFile != null && videoFile.exists()) {
            val frames = mutableListOf<Long>()
            rows(session, "frames") { t, _ -> frames += t }
            if (frames.isNotEmpty())
                video = videoFile to MediaTimes.video(frames.toLongArray(), pauses, videoInfo.optDouble("measured_fps", 30.0))
        }
        var sound: Pair<File, MediaTimes>? = null
        val rate = info.optJSONObject("audio")?.optInt("sample_rate") ?: 0
        val soundFile = listOf("audio.wav", "audio.m4a", "audio.aac").map { File(session, it) }.firstOrNull { it.exists() }
        if (soundFile != null && rate > 0) {
            val times = mutableListOf<Long>()
            val samples = mutableListOf<Long>()
            rows(session, "loudness") { t, c ->
                times += t
                samples += c[1].toLong()
            }
            if (times.isNotEmpty()) sound = soundFile to MediaTimes.sound(times.toLongArray(), samples.toLongArray(), rate)
        }
        return Loaded(
            startNs, endNs, PlotLoader(session).choices().filter { it != PlotLoader.TRACK }, video, sound, photos, track, marks,
            OfflineMap.open(OfflineMap.file(activity)), videoInfo?.optInt("rotation_degrees") ?: 0,
            video?.let { turnedByPlayer(it.first, videoInfo?.optInt("rotation_degrees") ?: 0) } ?: 0,
        )
    }

    private fun seconds(t: Long, startNs: Long) = ((t - startNs) / 1e9).toFloat()

    /**
     * How far the player turns the picture by itself: as the file's own note says. An MP4 has one;
     * a WebM has none, and the note of an MKV is not read by every phone.
     */
    private fun turnedByPlayer(file: File, rotation: Int): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: RuntimeException) {
            if (file.extension == "mp4") rotation else 0
        } finally {
            retriever.release()
        }
    }

    private fun rows(session: File, table: String, onRow: (Long, List<String>) -> Unit) {
        val file = DataFile.find(session, table) ?: return
        DataFile.read(file, onBytes = { if (closed) throw IOException("closed") }, onRow = onRow)
    }

    // ------------------------------------------------------------- showing

    private fun show(data: Loaded) {
        if (data.endNs == 0L) {
            text("This recording was not finished (crash or empty battery). Its files are complete up to the last second: share them as a zip.")
            return
        }
        player?.release()
        player = SessionPlayer(data.startNs, data.endNs, data.video, data.sound, ::onTime) { showPlaying() }
        showMedia(data)
        showControls(data)
        showTrack(data)
        showPlots(data)
        showMarkers(data)
        if (startSeconds > 0) player?.seek(startSeconds) else onTime(0f)
    }

    private fun showMedia(data: Loaded) {
        if (data.video != null) {
            val texture = TextureView(activity)
            val frame = FrameLayout(activity)
            frame.addView(texture, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            add(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (240 * dp).toInt()))
            texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                    player?.setSurface(Surface(s))
                    shape(texture, frame, data)
                }
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                    player?.surfaceGone()
                    return true
                }
                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
        }
        if (data.photos.isNotEmpty()) {
            val image = ImageView(activity)
            image.adjustViewBounds = true
            image.contentDescription = "Photo"
            add(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (240 * dp).toInt()))
            photoView = image
        }
    }

    /**
     * Keeps the proportions of the picture and shows it upright. The numbers in session.json are those
     * before rotating; what the player does not turn by itself (a WebM) is turned here.
     */
    private fun shape(texture: TextureView, frame: FrameLayout, data: Loaded) {
        val info = InfoFile.read(item.session, "session").optJSONObject("video") ?: return
        var w = info.optInt("width", 16)
        var h = info.optInt("height", 9)
        if (data.rotation % 180 != 0) w = h.also { h = w }
        val turn = Math.floorMod(data.rotation - data.turnedByPlayer, 360)
        frame.post {
            if (frame.width == 0 || w <= 0 || h <= 0) return@post
            val scale = minOf(frame.width.toFloat() / w, frame.height.toFloat() / h)
            val width = (w * scale).toInt()
            val height = (h * scale).toInt()
            texture.layoutParams = FrameLayout.LayoutParams(width, height, android.view.Gravity.CENTER)
            texture.setTransform(turned(width.toFloat(), height.toFloat(), turn))
        }
    }

    /**
     * The player stretches the unturned picture over the whole [w] x [h] view. This turns it by
     * [degrees] clockwise about the middle; at 90 or 270 it first gets the proportions it has lying.
     */
    private fun turned(w: Float, h: Float, degrees: Int): Matrix? {
        if (degrees == 0) return null
        return Matrix().apply {
            if (degrees % 180 != 0) postScale(h / w, w / h, w / 2, h / 2)
            postRotate(degrees.toFloat(), w / 2, h / 2)
        }
    }

    private fun showControls(data: Loaded) {
        playButton = button(PLAY, R.drawable.ic_resume) {
            val p = player ?: return@button
            if (p.isPlaying) p.pause() else p.play()
            showPlaying()
        }
        timeText = text("")
        slider = add(SeekBar(activity).apply {
            max = ((data.endNs - data.startNs) / 100_000_000L).toInt().coerceAtLeast(1)   // steps of 0.1 s
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) player?.seek(progress / 10f)
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        })
    }

    private fun showTrack(data: Loaded) {
        trackView = null
        if (data.track.isEmpty()) return
        heading("Route")
        text("Two fingers move and zoom, double tap shows everything, a tap jumps to that place.")
        val view = TrackView(activity, data.map)
        view.setBackgroundResource(R.drawable.surface)
        view.clipToOutline = true
        view.onSeek = { player?.seek(it) }
        view.contentDescription = "Route"
        view.show(data.track, data.marks)
        add(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (260 * dp).toInt()))
        trackView = view
    }

    private fun showPlots(data: Loaded) {
        if (data.choices.isEmpty()) return
        heading("Plots")
        text("Two fingers move and zoom, double tap shows everything, one finger reads values.")
        val bar = LinearLayout(activity)
        for (what in data.choices) {
            val b = Button(activity, null, 0, R.style.SmallButton)
            b.text = SensorKind.titleOf(what)
            b.setOnClickListener {
                if (what in plots) removePlot(what) else addPlot(what)
                b.isSelected = what in plots
                b.setTextColor(activity.getColor(if (b.isSelected) R.color.accent else R.color.text))
            }
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (44 * dp).toInt())
            params.marginEnd = (8 * dp).toInt()
            bar.addView(b, params)
        }
        val scroll = HorizontalScrollView(activity)
        scroll.isHorizontalScrollBarEnabled = false
        scroll.addView(bar)
        add(scroll)
        plots.clear()
        plotColumn = add(LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL })
        (bar.getChildAt(0) as Button).performClick()
    }

    private fun addPlot(what: String) {
        val plot = PlotView(activity)
        plot.title = SensorKind.titleWithUnit(what)
        plot.zoomable = true
        plot.setBackgroundResource(R.drawable.surface)
        plot.fromX = rangeFrom
        plot.toX = rangeTo
        plot.cursorX = now
        plot.onSeek = { player?.seek(it) }
        plot.onRange = { from, to -> setRange(from, to) }
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (200 * dp).toInt())
        params.topMargin = (8 * dp).toInt()
        plotColumn?.addView(plot, params)
        plots[what] = plot
        loadPlot(what)
    }

    private fun removePlot(what: String) {
        loaders.remove(what)?.cancelled = true
        plots.remove(what)?.let { plotColumn?.removeView(it) }
    }

    /** All plots show the same time. More detail is read when the fingers are up. */
    private fun setRange(from: Float, to: Float) {
        rangeFrom = from
        rangeTo = to
        for (p in plots.values) {
            p.fromX = from
            p.toX = to
            p.invalidate()
        }
        handler.removeCallbacks(reload)
        handler.postDelayed(reload, 400)
    }

    private val reload = Runnable { for (what in plots.keys) loadPlot(what) }

    private fun loadPlot(what: String) {
        loaders[what]?.cancelled = true
        val loader = PlotLoader(item.session)
        loaders[what] = loader
        val from = rangeFrom
        val to = rangeTo
        worker.execute {
            if (loader.cancelled) return@execute
            val result = try {
                loader.loadSeries(what, from, to)
            } catch (e: Exception) {   // damaged file, or cancelled
                null
            }
            handler.post {
                val plot = plots[what]
                if (closed || plot == null || loader.cancelled || result == null) return@post
                plot.series = result.first
                plot.markers = result.second
                plot.invalidate()
            }
        }
    }

    private fun showMarkers(data: Loaded) {
        if (data.marks.isEmpty()) return
        heading("Annotations (${data.marks.size})")
        for (m in data.marks.take(MAX_MARKERS)) row(Row(m.label, clock(m.seconds), R.drawable.ic_marker)) { player?.seek(m.seconds) }
        if (data.marks.size > MAX_MARKERS) text("and ${data.marks.size - MAX_MARKERS} more")
    }

    private fun clock(seconds: Float) =
        "%d:%02d:%04.1f".format(Locale.US, (seconds / 3600).toInt(), (seconds / 60).toInt() % 60, seconds % 60)

    /** The player moved. */
    private fun onTime(seconds: Float) {
        now = seconds
        timeText?.text = clock(seconds)
        slider?.progress = (seconds * 10).toInt()
        trackView?.setCursor(seconds)
        for (p in plots.values) {
            p.cursorX = seconds
            p.invalidate()
        }
        showPhoto(seconds)
    }

    private fun showPhoto(seconds: Float) {
        val view = photoView ?: return
        val photos = loaded?.photos ?: return
        val photo = photos.lastOrNull { it.seconds <= seconds } ?: photos.firstOrNull() ?: return
        if (photo.file == shownPhoto) return
        shownPhoto = photo.file
        worker.execute {
            val bitmap = decode(photo.file)?.let { upright(it, photo.rotation) }
            handler.post { if (!closed && shownPhoto == photo.file) view.setImageBitmap(bitmap) }
        }
    }

    /** A JPEG keeps its rotation in EXIF, which BitmapFactory ignores. The picture is small here. */
    private fun upright(bitmap: Bitmap, rotation: Int): Bitmap =
        if (rotation % 360 == 0) bitmap
        else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
            Matrix().apply { postRotate(rotation.toFloat()) }, true)

    private fun decode(file: File): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        options.inSampleSize = maxOf(1, minOf(options.outWidth, options.outHeight) / 500)
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(file.path, options)
    }

    /** The app is left: be quiet. */
    override fun onHide() {
        player?.pause()
        showPlaying()
    }

    private fun showPlaying() {
        val playing = player?.isPlaying == true
        playButton?.text = if (playing) "Pause" else PLAY
        playButton?.setCompoundDrawablesRelativeWithIntrinsicBounds(if (playing) R.drawable.ic_pause else R.drawable.ic_resume, 0, 0, 0)
    }

    fun close() {
        closed = true
        handler.removeCallbacks(reload)
        for (l in loaders.values) l.cancelled = true
        player?.release()
        player = null
        val map = loaded?.map
        worker.execute { map?.close() }
        worker.shutdown()
    }

    private companion object {
        const val PLAY = "Play"
        const val MAX_MARKERS = 100
    }
}
