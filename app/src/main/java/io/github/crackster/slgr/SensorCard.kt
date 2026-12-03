package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/** The last 100 readings as lines, without numbers. */
class Sparkline(context: Context) : View(context) {
    var rows: List<DoubleArray> = emptyList()

    private val dp = resources.displayMetrics.density
    private val colors = listOf(R.color.plot1, R.color.plot2, R.color.plot3, R.color.plot4).map { context.getColor(it) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        if (rows.size < 2) return
        val lines = minOf(rows.minOf { it.size }, colors.size)
        var low = Double.MAX_VALUE
        var high = -Double.MAX_VALUE
        for (row in rows) for (i in 0 until lines) if (row[i].isFinite()) {
            if (row[i] < low) low = row[i]
            if (row[i] > high) high = row[i]
        }
        if (low > high) return
        if (high - low < 1e-6 * maxOf(1.0, abs(high))) { low -= 0.5; high += 0.5 }   // a flat line
        val pad = 2 * dp
        for (i in 0 until lines) {
            path.rewind()
            var drawing = false
            rows.forEachIndexed { k, row ->
                if (!row[i].isFinite()) return@forEachIndexed
                val x = pad + (width - 2 * pad) * k / (LiveChannel.LENGTH - 1)
                val y = (height - pad - (height - 2 * pad) * (row[i] - low) / (high - low)).toFloat()
                if (drawing) path.lineTo(x, y) else path.moveTo(x, y)
                drawing = true
            }
            paint.color = colors[i]
            canvas.drawPath(path, paint)
        }
    }
}

/**
 * One card on the Logger page: on/off, rate, live values and their curve.
 *
 * [channel] = name in LiveHub. [isOn] null = nothing to switch (e.g. a BLE device).
 */
class SensorCard(
    private val activity: Activity, parent: ViewGroup, val channel: String, title: String, private val unit: String,
    private val isOn: (() -> Boolean)?, private val setOn: (Boolean) -> Unit,
    private val rate: Option?, private val onChange: () -> Unit,
) {
    val view: View = LayoutInflater.from(activity).inflate(R.layout.card, parent, false)
    private val titleText = view.findViewById<TextView>(R.id.cardTitle)
    private val values = view.findViewById<TextView>(R.id.cardValues)
    private val rateText = view.findViewById<TextView>(R.id.cardRate)
    private val toggle = view.findViewById<Switch>(R.id.cardSwitch)
    private val curve = Sparkline(activity)
    private var shownCount = -1L

    init {
        titleText.text = title
        view.findViewById<ViewGroup>(R.id.cardCurve).addView(curve)
        toggle.contentDescription = title
        toggle.visibility = if (isOn == null) View.GONE else View.VISIBLE
        toggle.setOnClickListener {
            if (locked()) toggle.isChecked = isOn?.invoke() == true
            else {
                setOn(toggle.isChecked)
                onChange()
            }
        }
        rateText.visibility = if (rate == null) View.GONE else View.VISIBLE
        rateText.setOnClickListener { if (!locked()) chooseRate() }
    }

    private fun locked() = Status.state != Status.State.IDLE || Profiles.isLocked(activity)

    private fun chooseRate() {
        val option = rate ?: return
        AlertDialog.Builder(activity)
            .setTitle(option.title)
            .setSingleChoiceItems(option.values.toTypedArray(), option.values.indexOf(option.get(activity))) { dialog, i ->
                dialog.dismiss()
                if (!locked()) {
                    option.set(activity, option.values[i])
                    onChange()
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    /** Called a few times per second while visible. */
    @SuppressLint("SetTextI18n")
    fun update() {
        val on = isOn?.invoke() ?: true
        if (toggle.isChecked != on) toggle.isChecked = on
        toggle.isEnabled = !locked()
        rate?.let { setText(rateText, it.get(activity)) }
        showOn(on)
        val live = LiveHub.channels[channel]
        if (live == null || !on) {
            setText(values, "No values yet")
            if (curve.rows.isNotEmpty()) {
                curve.rows = emptyList()
                curve.invalidate()
            }
            shownCount = -1
            return
        }
        if (live.count == shownCount) return
        shownCount = live.count
        val last = live.last
        val parts = last.indices.take(MAX_VALUES).map { i ->
            if (last.size == 1) number(last[i]) else "${live.keys.getOrElse(i) { "" }} ${number(last[i])}"
        }
        setText(values, (parts.joinToString("  ") + " " + unit).trim())
        curve.rows = live.snapshot()
        curve.invalidate()
    }

    private fun setText(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    /** A sensor that is off takes one line: its dimmed name and the switch. */
    private fun showOn(on: Boolean) {
        val shown = if (on) View.VISIBLE else View.GONE
        if (values.visibility == shown) return
        values.visibility = shown
        (curve.parent as View).visibility = shown
        if (rate != null) rateText.visibility = shown
        titleText.setTextColor(activity.getColor(if (on) R.color.text else R.color.text_dim))
    }

    private fun number(x: Double): String = when {
        !x.isFinite() -> "–"
        abs(x) >= 1000 -> "%.0f".format(Locale.US, x)
        abs(x) >= 100 -> "%.1f".format(Locale.US, x)
        else -> "%.2f".format(Locale.US, x)
    }

    private companion object {
        const val MAX_VALUES = 4
    }
}

/** Feeds the cards before START. During a recording the recording does that. */
class IdleFeed(context: Context) : SensorEventListener {
    private val app = context.applicationContext
    private val manager = app.getSystemService(SensorManager::class.java)
    private var thread: HandlerThread? = null
    private var byType = emptyMap<Int, List<Pair<SensorKind, Derived?>>>()

    fun start(kinds: List<SensorKind>) {
        stop()
        LiveHub.clear()
        val wanted = kinds.filter { it.isEnabled(app) }
        byType = wanted.groupBy({ it.sensor.type }, { it to it.derived?.let { name -> Derived(name) } })
        val t = HandlerThread("idle feed").apply { start() }
        thread = t
        for (sensor in wanted.map { it.sensor }.distinct()) try {
            manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI, Handler(t.looper))
        } catch (e: SecurityException) {
            Log.w("SLGR", "no live values: ${sensor.name}", e)
        }
    }

    fun stop() {
        manager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (Status.state != Status.State.IDLE) return
        val n = SensorKind.sizeOf(event)
        for ((kind, derived) in byType[event.sensor.type] ?: return) {
            val values = if (derived == null) DoubleArray(n) { event.values[it].toDouble() }
            else derived.compute(event.values, n) ?: continue
            LiveHub.show(Sample(kind.csvName, SystemClock.elapsedRealtimeNanos(), Schema.keysOf(kind.csvName, values.size), values))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
}
