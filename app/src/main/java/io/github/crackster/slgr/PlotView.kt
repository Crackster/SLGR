package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** One line of a plot. Only the first [count] values are used. */
class Series(val name: String, val xs: FloatArray, val ys: FloatArray, var count: Int = xs.size)

/** Draws up to four lines, or a track. Touch a finished plot to read values. */
class PlotView(context: Context) : View(context) {

    /** First line, e.g. the name of a sensor. Empty = none. */
    var title = ""
    var series: List<Series> = emptyList()
    /** Dashed vertical lines at these x values: the markers. */
    var markers: List<Float> = emptyList()
    var xUnit = "s"
    /** Same scale in both directions, for a track. */
    var isTrack = false
    /** Show the newest value of each line in the legend. */
    var isLive = false
    /** Two fingers zoom. [fromX], [toX] = the visible part; NaN = everything. */
    var zoomable = false
    var fromX = Float.NaN
    var toX = Float.NaN
    /** A line at the place where the playback is. */
    var cursorX = Float.NaN
    var onSeek: (Float) -> Unit = {}
    var onRange: (Float, Float) -> Unit = { _, _ -> }

    private val dp = resources.displayMetrics.density
    private val sp = 12 * dp * resources.configuration.fontScale.coerceAtMost(1.3f)
    private val colors = listOf(R.color.plot1, R.color.plot2, R.color.plot3, R.color.plot4).map { context.getColor(it) }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
        strokeJoin = Paint.Join.ROUND
    }
    private val gridPaint = Paint().apply { color = context.getColor(R.color.outline); strokeWidth = dp }
    private val markerPaint = Paint().apply {
        color = context.getColor(R.color.text)
        strokeWidth = dp
        pathEffect = DashPathEffect(floatArrayOf(4 * dp, 4 * dp), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.text_dim); textSize = sp }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.text); textSize = sp }
    private val cursorPaint = Paint().apply { color = context.getColor(R.color.stop); strokeWidth = 2 * dp }
    private val path = Path()
    private var touchX: Float? = null

    // Where the plot was drawn, for the fingers
    private var drawnLeft = 0f
    private var drawnRight = 0f
    private var drawnFrom = 0f
    private var drawnTo = 1f
    private var allFrom = 0f
    private var allTo = 1f

    override fun onDraw(canvas: Canvas) {
        val shown = series.filter { it.count > 1 }
        if (title.isNotEmpty()) canvas.drawText(title, 12 * dp, 1.5f * sp, titlePaint)
        if (shown.isEmpty()) {
            val text = if (isLive) "Waiting for values" else "No data"
            canvas.drawText(text, (width - textPaint.measureText(text)) / 2, height / 2f, textPaint)
            return
        }
        var minX = shown.minOf { s -> (0 until s.count).minOf { s.xs[it] } }
        var maxX = shown.maxOf { s -> (0 until s.count).maxOf { s.xs[it] } }
        allFrom = minX
        allTo = maxX
        if (!fromX.isNaN() && !toX.isNaN()) {
            minX = fromX
            maxX = toX
        }
        val visible = shown.flatMap { s -> (0 until s.count).filter { s.xs[it] in minX..maxX }.map { s.ys[it] } }
        var minY = visible.minOrNull() ?: 0f
        var maxY = visible.maxOrNull() ?: 1f
        if (maxY - minY < 1e-3f * max(1f, abs(maxY))) { minY -= 0.5f; maxY += 0.5f }   // a flat line
        if (maxX - minX < 1e-6f) maxX = minX + 1

        // Room for the legend on top and the numbers on the left and below.
        val titleRows = if (title.isEmpty()) 0 else 1
        val legendRows = (shown.size + 1) / 2
        val labels = listOf(minY, (minY + maxY) / 2, maxY).map { number(it, maxY - minY) } + "-0000"
        val left = labels.maxOf { textPaint.measureText(it) } + 12 * dp
        val top = (titleRows + legendRows + 0.6f) * 1.5f * sp
        val right = width - 8 * dp
        val bottom = height - 2 * sp
        if (right - left < 20 * dp || bottom - top < 20 * dp) return   // no room
        var scaleX = (right - left) / (maxX - minX)
        var scaleY = (bottom - top) / (maxY - minY)
        if (isTrack) {
            scaleX = minOf(scaleX, scaleY)
            scaleY = scaleX
            val spareX = (right - left) / scaleX - (maxX - minX)
            val spareY = (bottom - top) / scaleY - (maxY - minY)
            minX -= spareX / 2
            maxX += spareX / 2
            minY -= spareY / 2
            maxY += spareY / 2
        }
        drawnLeft = left
        drawnRight = right
        drawnFrom = minX
        drawnTo = maxX
        fun px(x: Float) = left + (x - minX) * scaleX
        fun py(y: Float) = bottom - (y - minY) * scaleY

        // Grid and numbers
        for (i in 0..2) {
            val y = minY + (maxY - minY) * i / 2
            canvas.drawLine(left, py(y), right, py(y), gridPaint)
            val text = number(y, maxY - minY)
            canvas.drawText(text, left - 6 * dp - textPaint.measureText(text), py(y) + sp / 3, textPaint)
        }
        if (!isLive) {
            canvas.drawText("${number(minX, maxX - minX)} $xUnit", left, height - sp / 2, textPaint)
            val text = "${number(maxX, maxX - minX)} $xUnit"
            canvas.drawText(text, right - textPaint.measureText(text), height - sp / 2, textPaint)
            val note = if (markers.isEmpty()) "" else "dashed = marker"
            canvas.drawText(note, (left + right - textPaint.measureText(note)) / 2, height - sp / 2, textPaint)
        }
        canvas.save()
        if (zoomable) canvas.clipRect(left, top, right, bottom)
        for (m in markers) canvas.drawLine(px(m), top, px(m), bottom, markerPaint)

        // Lines
        shown.forEachIndexed { i, s ->
            path.rewind()
            for (k in 0 until s.count) if (k == 0) path.moveTo(px(s.xs[k]), py(s.ys[k])) else path.lineTo(px(s.xs[k]), py(s.ys[k]))
            linePaint.color = colors[i % colors.size]
            canvas.drawPath(path, linePaint)
        }

        if (!cursorX.isNaN()) canvas.drawLine(px(cursorX), top, px(cursorX), bottom, cursorPaint)
        canvas.restore()

        // A finger on the plot: a vertical line, and the values there in the legend.
        val finger = touchX?.coerceIn(left, right)?.takeIf { !isTrack && !isLive }
        val fingerX = finger?.let { minX + (it - left) / scaleX }
        if (finger != null) canvas.drawLine(finger, top, finger, bottom, textPaint)

        // Legend: two names per row, the colour as a short line in front
        shown.forEachIndexed { i, s ->
            val x = 12 * dp + (i % 2) * width / 2f
            val y = (titleRows + i / 2 + 1) * 1.5f * sp
            val k = when {
                fingerX != null -> (0 until s.count).minByOrNull { abs(s.xs[it] - fingerX) }
                isLive -> s.count - 1
                else -> null
            }
            linePaint.color = colors[i % colors.size]
            canvas.drawLine(x, y - sp / 3, x + 14 * dp, y - sp / 3, linePaint)
            val text = if (k == null) s.name else "${s.name} ${number(s.ys[k], maxY - minY)}".trim()
            canvas.drawText(text, x + 20 * dp, y, textPaint)
        }
    }

    /** As many digits as make sense for a plot of this height. */
    private fun number(x: Float, range: Float): String {
        val digits = if (range < 1) 3 else if (range < 20) 2 else if (range < 200) 1 else 0
        val text = "%.${digits}f".format(Locale.US, x)
        return if (text.any { it in '1'..'9' }) text else text.removePrefix("-")   // not "-0.00"
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var lastFocus = 0f

        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            lastFocus = d.focusX
            return drawnRight > drawnLeft
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val range = drawnTo - drawnFrom
            val perPixel = range / (drawnRight - drawnLeft)
            val focus = drawnFrom + (d.focusX - drawnLeft) * perPixel   // this time stays under the fingers
            val newRange = (range / d.scaleFactor).coerceAtLeast(0.02f)
            var from = focus - (focus - drawnFrom) * newRange / range - (d.focusX - lastFocus) * perPixel
            lastFocus = d.focusX
            var to = from + newRange
            if (fullFrom.isNaN()) { fullFrom = allFrom; fullTo = allTo }
            from = from.coerceAtLeast(fullFrom)
            to = to.coerceAtMost(fullTo)
            if (to - from >= fullTo - fullFrom) showAll() else onRange(from, to)
            return true
        }
    })
    private var fullFrom = Float.NaN   // the whole recording, before zooming
    private var fullTo = Float.NaN

    private fun showAll() {
        fullFrom = Float.NaN
        onRange(Float.NaN, Float.NaN)
    }

    private val doubleTap = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoomable) showAll()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (zoomable && e.x in drawnLeft..drawnRight)
                onSeek(drawnFrom + (e.x - drawnLeft) / (drawnRight - drawnLeft) * (drawnTo - drawnFrom))
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")   // a tap does nothing else
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isLive) return false   // the frame behind handles the tap
        if (zoomable) {
            if (event.pointerCount > 1) parent?.requestDisallowInterceptTouchEvent(true)   // the page must not scroll away
            pinch.onTouchEvent(event)
            doubleTap.onTouchEvent(event)
        }
        val up = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        touchX = if (up || event.pointerCount > 1) null else event.x
        invalidate()
        return true
    }
}
