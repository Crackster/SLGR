package io.github.crackster.slgr

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * One of the pages behind the bar at the bottom (the Logger page is in activity_main.xml).
 * Rows that follow each other share a rounded card; a heading, a text or a button ends the card.
 */
abstract class Page(protected val activity: Activity) {
    protected val dp = activity.resources.displayMetrics.density
    protected val column: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(16), px(8), px(16), px(24))
    }
    val view: View = ScrollView(activity).apply { addView(column) }

    /** Set by MainActivity for a page above a tab: the title then gets an arrow back. */
    var onClose: (() -> Unit)? = null

    /** Where the next views go: [column], or the box given to [inside]. */
    private var into: LinearLayout = column
    /** The card the next row goes into; null = a new one. */
    private var card: LinearLayout? = null

    private fun px(dps: Int) = (dps * dp).toInt()

    /** Adds everything to [column]. */
    protected abstract fun fill()

    /** Called when the page is opened and whenever its content changed. */
    fun refresh() {
        column.removeAllViews()
        into = column
        card = null
        fill()
    }

    /** Called twice per second while the page is visible. */
    open fun update() {}

    /** The page is left, or the app. */
    open fun onHide() {}

    /** The back gesture or arrow. True = the page went back by itself (e.g. one level up). */
    open fun onBack(): Boolean = false

    protected fun scrollToTop() = view.scrollTo(0, 0)

    protected fun title(text: String): TextView {
        val label = TextView(activity).apply {
            this.text = text
            textSize = 28f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(activity.getColor(R.color.text))
        }
        val close = onClose
        if (close == null) {
            label.setPadding(px(4), px(12), px(4), px(12))
            return add(label)
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(8), 0, px(8))
        }
        val back = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_back)
            imageTintList = ColorStateList.valueOf(activity.getColor(R.color.text))
            setBackgroundResource(attribute(android.R.attr.selectableItemBackgroundBorderless))
            contentDescription = "Back"
            setOnClickListener { close() }
        }
        bar.addView(back, LinearLayout.LayoutParams(px(48), px(48)).apply { marginEnd = px(4) })
        bar.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        add(bar)
        return label
    }

    protected fun heading(text: String) = add(TextView(activity).apply {
        this.text = text
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(activity.getColor(R.color.accent))
        setPadding(px(16), px(20), px(16), px(8))
    })

    protected fun text(text: String): TextView = add(TextView(activity).apply {
        this.text = text
        textSize = 14f
        setTextColor(activity.getColor(R.color.text_dim))
        setPadding(px(16), px(4), px(16), px(4))
    })

    /** Two lines with an icon, in a card; returns the view so that its text can be changed. */
    protected fun row(row: Row, onClick: (() -> Unit)? = null): View {
        val view = LayoutInflater.from(activity).inflate(R.layout.row, into, false)
        view.setPadding(px(16), view.paddingTop, px(16), view.paddingBottom)
        setRow(view, row)
        if (onClick != null) {
            view.setBackgroundResource(attribute(android.R.attr.selectableItemBackground))
            view.setOnClickListener { onClick() }
        }
        val box = card ?: LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.surface)
            clipToOutline = true   // the touch ripple keeps the round corners
            into.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(4)
                bottomMargin = px(4)
            })
            card = this
        }
        if (box.childCount > 0) box.addView(View(activity).apply { setBackgroundColor(activity.getColor(R.color.divider)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, px(1))).apply {
                marginStart = px(16)
                marginEnd = px(16)
            })
        box.addView(view)
        return view
    }

    protected fun setRow(view: View, row: Row) {
        view.findViewById<TextView>(R.id.rowTitle).text = row.title
        val details = view.findViewById<TextView>(R.id.rowDetails)
        details.text = row.details
        details.visibility = if (row.details.isEmpty()) View.GONE else View.VISIBLE
        details.setTextColor(activity.getColor(if (row.marked) R.color.accent else R.color.text_dim))
        val icon = view.findViewById<ImageView>(R.id.rowIcon)
        icon.visibility = if (row.icon == 0) View.GONE else View.VISIBLE
        icon.setImageResource(row.icon)
    }

    /** A row for a setting: a tap opens its values, or flips the switch of an Off/On setting. */
    protected fun option(o: Option, onSet: () -> Unit = {}) {
        val value = o.get(activity)
        if (o.isSwitch) {
            switchRow(o, onSet)
            return
        }
        val shown = when {
            value.isEmpty() -> "Not set · " + o.hint
            o.isSecret -> "set"
            o.isText && !o.isDefault(activity) -> value   // the hint is an example, not needed any more
            else -> value + " · " + o.hint
        }
        row(Row(o.title, shown.removeSuffix(" · "), marked = !o.isDefault(activity))) {
            if (!locked()) Ui.chooseOption(activity, o) {
                refresh()
                onSet()
            }
        }
    }

    private fun switchRow(o: Option, onSet: () -> Unit) {
        val switch = Switch(activity).apply {
            isChecked = o.isOn(activity)
            thumbTintList = activity.getColorStateList(R.color.switch_thumb)
            trackTintList = activity.getColorStateList(R.color.switch_track)
            isClickable = false   // the whole row is the button
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val view = row(Row(o.title, o.hint)) {
            if (locked()) return@row
            val on = !o.isOn(activity)
            o.set(activity, if (on) "On" else "Off")
            switch.isChecked = on   // moves, before the page is built again
            onSet()
            column.postDelayed(::refresh, 250)   // other rows may depend on it
        }
        (view as LinearLayout).addView(switch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = px(12)
        })
        // TalkBack: a switch, on or off
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            @Suppress("DEPRECATION")   // setChecked(Int) is new in Android 16
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = switch.isChecked
            }
        }
    }

    /** Settings must not change under a recording, and not while a profile is in use. */
    protected fun locked(): Boolean {
        val reason = when {
            Status.state != Status.State.IDLE -> "Locked while recording."
            Profiles.isLocked(activity) -> "Locked by the profile in use. Leave it on the Profiles page."
            else -> return false
        }
        Ui.message(activity, reason)
        return true
    }

    /** Where a list is empty: a large icon, a line, and what to do. */
    protected fun empty(icon: Int, title: String, details: String) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundResource(R.drawable.surface)
            setPadding(px(24), px(28), px(24), px(28))
        }
        box.addView(ImageView(activity).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(activity.getColor(R.color.text_dim))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(px(48), px(48)))
        box.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(activity.getColor(R.color.text))
            setPadding(0, px(12), 0, px(4))
        })
        box.addView(TextView(activity).apply {
            text = details
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(activity.getColor(R.color.text_dim))
        })
        add(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(4)
            bottomMargin = px(4)
        })
    }

    /** A button as wide as the page. */
    protected fun button(text: String, icon: Int = 0, onClick: () -> Unit): Button {
        val b = newButton(text, icon, onClick)
        add(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(48)).apply { topMargin = px(8) })
        return b
    }

    /** Buttons side by side, equally wide. */
    protected fun buttons(vararg list: Button) {
        val bar = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        list.forEachIndexed { i, b ->
            bar.addView(b, LinearLayout.LayoutParams(0, px(48), 1f).apply { if (i > 0) marginStart = px(8) })
        }
        add(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(8) })
    }

    protected fun newButton(text: String, icon: Int = 0, onClick: () -> Unit): Button {
        val b = Button(activity, null, 0, R.style.SmallButton)
        b.text = text
        b.isClickable = true
        b.isFocusable = true
        b.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        b.setOnClickListener { onClick() }
        return b
    }

    /** A rounded field with a magnifier. */
    protected fun searchField(hint: String, value: String): EditText = add(EditText(activity).apply {
        this.hint = hint
        setText(value)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        textSize = 16f
        setTextColor(activity.getColor(R.color.text))
        setHintTextColor(activity.getColor(R.color.text_dim))
        setBackgroundResource(R.drawable.search_field)
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
        compoundDrawablePadding = px(12)
        minHeight = px(52)
        setPadding(px(16), px(10), px(16), px(10))
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(4) })

    /** Runs [block] with [add] and [row] putting their views into [box] instead of the page. */
    protected fun inside(box: LinearLayout, block: () -> Unit) {
        val old = into
        into = box
        card = null
        try {
            block()
        } finally {
            into = old
            card = null
        }
    }

    protected fun <T : View> add(view: T, params: ViewGroup.LayoutParams? = null): T {
        card = null
        if (params == null) into.addView(view) else into.addView(view, params)
        return view
    }

    private fun attribute(id: Int): Int {
        val value = TypedValue()
        activity.theme.resolveAttribute(id, value, true)
        return value.resourceId
    }
}
