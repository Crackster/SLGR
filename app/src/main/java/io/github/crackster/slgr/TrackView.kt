package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Log
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/** Web Mercator, the projection of all map tiles: x and y from 0 to 1, y downwards. */
object Mercator {
    fun x(lon: Double) = (lon + 180) / 360
    fun y(lat: Double): Double {
        val a = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1 - ln(tan(a) + 1 / cos(a)) / PI) / 2
    }
    fun lon(x: Double) = x * 360 - 180
    fun lat(y: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
}

/** A map file that the user put on the phone. Pictures only (png, jpg), no vector tiles. */
class OfflineMap private constructor(private val db: SQLiteDatabase) {
    val attribution: String = meta("attribution").replace(Regex("<[^>]*>"), "")
    private val minZoom: Int
    private val maxZoom: Int

    init {
        db.rawQuery("SELECT MIN(zoom_level), MAX(zoom_level) FROM tiles", null).use { c ->
            c.moveToFirst()
            minZoom = c.getInt(0)
            maxZoom = c.getInt(1)
        }
    }

    private fun meta(name: String): String = db.rawQuery("SELECT value FROM metadata WHERE name = ?", arrayOf(name)).use {
        if (it.moveToFirst()) it.getString(0) ?: "" else ""
    }

    fun zoomFor(wanted: Int) = wanted.coerceIn(minZoom, maxZoom)

    fun tile(zoom: Int, x: Int, y: Int): Bitmap? {
        val row = (1 shl zoom) - 1 - y   // MBTiles count the rows from the south
        return db.rawQuery(
            "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?", arrayOf("$zoom", "$x", "$row"),
        ).use { c ->
            if (!c.moveToFirst()) null else c.getBlob(0)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
    }

    fun close() = db.close()

    companion object {
        fun file(context: Context) = File(context.getExternalFilesDir(null), "map.mbtiles")

        /** Null if there is none or it cannot be used; [onError] then says why. */
        fun open(file: File, onError: (String) -> Unit = {}): OfflineMap? {
            if (!file.exists()) return null
            return try {
                val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
                val map = try {
                    OfflineMap(db)
                } catch (e: SQLiteException) {
                    db.close()
                    throw e
                }
                val format = map.meta("format")
                if (format == "pbf") {
                    map.close()
                    onError("This is a vector map. SLGR can only show raster maps (png or jpg).")
                    null
                } else map
            } catch (e: SQLiteException) {
                Log.w("SLGR", "no map", e)
                onError("This is not an MBTiles map.")
                null
            }
        }
    }
}

class TrackPoint(val seconds: Float, val lat: Double, val lon: Double)
class TrackMarker(val seconds: Float, val label: String)

/** The way that was recorded, on a grid or on the user's own offline map. Two fingers move and zoom; a tap seeks. */
@SuppressLint("ViewConstructor")   // only created in code
class TrackView(context: Context, private val map: OfflineMap?) : View(context) {
    private var points = emptyList<TrackPoint>()
    private var markers = emptyList<Pair<TrackMarker, TrackPoint>>()
    private var cursor: TrackPoint? = null
    var onSeek: (Float) -> Unit = {}

    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * dp
        strokeJoin = Paint.Join.ROUND
        color = context.getColor(R.color.plot1)
    }
    private val grid = Paint().apply { color = context.getColor(R.color.outline); strokeWidth = dp }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.text); textSize = 11 * dp }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint().apply { color = context.getColor(R.color.surface); alpha = 200 }
    private val path = Path()
    private val box = RectF()

    private var centerX = 0.5
    private var centerY = 0.5
    private var scale = 0.0   // pixels for the whole world; 0 = not set yet

    private val tiles = LruCache<String, Bitmap>(60)
    private val wanted = HashSet<String>()
    private val missing = HashSet<String>()
    private val loader = Executors.newSingleThreadExecutor()

    fun show(points: List<TrackPoint>, marks: List<TrackMarker>) {
        this.points = points
        markers = if (points.isEmpty()) emptyList() else marks.map { m -> m to nearest(m.seconds) }
        scale = 0.0
        invalidate()
    }

    fun setCursor(seconds: Float) {
        if (points.isEmpty()) return
        cursor = nearest(seconds)
        invalidate()
    }

    private fun nearest(seconds: Float) = points.minByOrNull { abs(it.seconds - seconds) }!!

    /** The whole track with some space around it. */
    private fun fit() {
        val xs = points.map { Mercator.x(it.lon) }
        val ys = points.map { Mercator.y(it.lat) }
        centerX = (xs.min() + xs.max()) / 2
        centerY = (ys.min() + ys.max()) / 2
        val smallest = 2e-7   // about 8 m
        scale = minOf(width * 0.85 / maxOf(xs.max() - xs.min(), smallest), height * 0.8 / maxOf(ys.max() - ys.min(), smallest))
    }

    private fun px(x: Double) = ((x - centerX) * scale + width / 2.0).toFloat()
    private fun py(y: Double) = ((y - centerY) * scale + height / 2.0).toFloat()

    override fun onDraw(canvas: Canvas) {
        if (points.isEmpty() || width == 0) {
            val message = "No positions"
            canvas.drawText(message, (width - text.measureText(message)) / 2, height / 2f, text)
            return
        }
        if (scale == 0.0) fit()
        if (map != null) drawMap(canvas, map)
        drawGrid(canvas, withLines = map == null)
        path.rewind()
        points.forEachIndexed { i, p ->
            val x = px(Mercator.x(p.lon))
            val y = py(Mercator.y(p.lat))
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
        for ((marker, p) in markers) {
            dot.color = context.getColor(R.color.warning)
            val x = px(Mercator.x(p.lon))
            val y = py(Mercator.y(p.lat))
            canvas.drawCircle(x, y, 5 * dp, dot)
            if (markers.size <= 30) drawLabel(canvas, marker.label.take(20), x + 8 * dp, y + 4 * dp)
        }
        cursor?.let {
            dot.color = context.getColor(R.color.stop)
            canvas.drawCircle(px(Mercator.x(it.lon)), py(Mercator.y(it.lat)), 7 * dp, dot)
        }
        val note = map?.attribution ?: return
        if (note.isNotEmpty()) drawLabel(canvas, note, 6 * dp, height - 5 * dp)
    }

    /** On a map the text has its own background, because the map can have any color. */
    private fun drawLabel(canvas: Canvas, label: String, x: Float, y: Float) {
        if (map != null) canvas.drawRect(x - 4 * dp, y - 12 * dp, x + text.measureText(label) + 4 * dp, y + 4 * dp, shadow)
        canvas.drawText(label, x, y, text)
    }

    /** Lines of latitude and longitude at round numbers. */
    private fun drawGrid(canvas: Canvas, withLines: Boolean) {
        val west = Mercator.lon(centerX - width / 2.0 / scale)
        val east = Mercator.lon(centerX + width / 2.0 / scale)
        val north = Mercator.lat(centerY - height / 2.0 / scale)
        val south = Mercator.lat(centerY + height / 2.0 / scale)
        val step = roundStep((east - west) / 4)
        val digits = maxOf(0, -floor(kotlin.math.log10(step)).toInt())
        var lon = kotlin.math.ceil(west / step) * step
        while (lon <= east) {
            val x = px(Mercator.x(lon))
            if (withLines) canvas.drawLine(x, 0f, x, height.toFloat(), grid)
            if (withLines) canvas.drawText("%.${digits}f°".format(Locale.US, lon), x + 3 * dp, height - 4 * dp, text)
            lon += step
        }
        var lat = kotlin.math.ceil(south / step) * step
        while (lat <= north) {
            val y = py(Mercator.y(lat))
            if (withLines) canvas.drawLine(0f, y, width.toFloat(), y, grid)
            if (withLines) canvas.drawText("%.${digits}f°".format(Locale.US, lat), 3 * dp, y - 3 * dp, text)
            lat += step
        }
        // A bar that shows the scale
        val metresPerPixel = 40_075_016.0 * cos(Math.toRadians((north + south) / 2)) / scale
        val metres = roundStep(metresPerPixel * width / 4)
        val length = (metres / metresPerPixel).toFloat()
        if (map != null) canvas.drawRect(6 * dp, 6 * dp, 10 * dp + length, 13 * dp, shadow)
        canvas.drawRect(8 * dp, 8 * dp, 8 * dp + length, 11 * dp, text)
        drawLabel(canvas, if (metres >= 1000) "%.0f km".format(Locale.US, metres / 1000) else "%.0f m".format(Locale.US, metres), 10 * dp, 25 * dp)
    }

    /** 1, 2 or 5 times a power of ten */
    private fun roundStep(x: Double): Double {
        val power = 10.0.pow(floor(kotlin.math.log10(x)))
        return when {
            x / power >= 5 -> 5 * power
            x / power >= 2 -> 2 * power
            else -> power
        }
    }

    private fun drawMap(canvas: Canvas, map: OfflineMap) {
        val zoom = map.zoomFor(kotlin.math.round(log2(scale / (256 * dp / 1.5))).toInt().coerceIn(0, 22))
        val n = 1 shl zoom
        val left = floor((centerX - width / 2.0 / scale) * n).toInt().coerceAtLeast(0)
        val right = floor((centerX + width / 2.0 / scale) * n).toInt().coerceAtMost(n - 1)
        val top = floor((centerY - height / 2.0 / scale) * n).toInt().coerceAtLeast(0)
        val bottom = floor((centerY + height / 2.0 / scale) * n).toInt().coerceAtMost(n - 1)
        if ((right - left + 1L) * (bottom - top + 1L) > 100) return   // far too many: zoomed out of the map
        for (x in left..right) for (y in top..bottom) {
            val key = "$zoom/$x/$y"
            val tile = tiles.get(key)
            if (tile == null) {
                loadTile(map, key, zoom, x, y)
                continue
            }
            box.set(px(x.toDouble() / n), py(y.toDouble() / n), px((x + 1.0) / n), py((y + 1.0) / n))
            canvas.drawBitmap(tile, null, box, null)
        }
    }

    private fun loadTile(map: OfflineMap, key: String, zoom: Int, x: Int, y: Int) {
        if (key in missing || !wanted.add(key) || loader.isShutdown) return
        loader.execute {
            val tile = try {
                map.tile(zoom, x, y)
            } catch (e: RuntimeException) {   // closed meanwhile, or damaged
                null
            }
            post {
                wanted.remove(key)
                if (tile == null) missing.add(key) else tiles.put(key, tile)
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        loader.shutdownNow()
        super.onDetachedFromWindow()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            // The place under the fingers stays there.
            val x = (d.focusX - width / 2.0) / scale + centerX
            val y = (d.focusY - height / 2.0) / scale + centerY
            scale = (scale * d.scaleFactor).coerceIn(300.0, 1e10)
            centerX = x - (d.focusX - width / 2.0) / scale
            centerY = y - (d.focusY - height / 2.0) / scale
            invalidate()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale == 0.0 || e2.pointerCount < 2) return false   // one finger scrolls the page
            centerX += dx / scale
            centerY += dy / scale
            invalidate()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            scale = 0.0   // the whole track again
            invalidate()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val p = points.minByOrNull { p ->
                val x = px(Mercator.x(p.lon)) - e.x
                val y = py(Mercator.y(p.lat)) - e.y
                x * x + y * y
            } ?: return false
            onSeek(p.seconds)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")   // a tap only moves the cursor; the slider does that too
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1) parent?.requestDisallowInterceptTouchEvent(true)   // the page must not scroll away
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }
}
