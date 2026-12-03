package io.github.crackster.slgr

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

/** One row of a list dialog. [marked] = details in the accent colour. [icon] 0 = none. */
class Row(val title: String, val details: String = "", val icon: Int = 0, val marked: Boolean = false)

/** Small helpers for the screen and the dialogs. */
object Ui {

    /** Two lines: the title, and the details smaller and dimmer. A "span" formats part of a text. */
    fun twoLines(context: Context, title: String, details: String): CharSequence =
        small(context, title + "\n" + details, from = title.length, size = 0.8f)

    /** "12.3 km/h" with a small unit */
    fun withUnit(context: Context, value: String, unit: String): CharSequence =
        small(context, "$value $unit", from = value.length, size = 0.7f)

    private fun small(context: Context, all: String, from: Int, size: Float): CharSequence {
        val text = SpannableString(all)
        text.setSpan(RelativeSizeSpan(size), from, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(ForegroundColorSpan(context.getColor(R.color.text_dim)), from, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    fun message(activity: Activity, text: String, onClose: () -> Unit = {}) {
        AlertDialog.Builder(activity).setMessage(text).setPositiveButton("OK", null).setOnDismissListener { onClose() }.show()
    }

    /**
     * A list dialog; add more buttons if needed, then call show(). [onBack] is for the button Back
     * and for the phone's own back gesture; null = there is nothing to go back to.
     */
    fun list(
        activity: Activity, title: String, rows: List<Row>, onBack: (() -> Unit)? = null, onClick: (Int) -> Unit,
    ): AlertDialog.Builder {
        val builder = AlertDialog.Builder(activity)
            .setTitle(title)
            .setAdapter(RowAdapter(activity, rows)) { _, i -> onClick(i) }
        if (onBack == null) builder.setNegativeButton("Close", null)
        else builder.setNegativeButton("Back") { _, _ -> onBack() }.setOnCancelListener { onBack() }
        return builder
    }

    /** Android asks an adapter for the view of each visible row. */
    class RowAdapter(activity: Activity, rows: List<Row>) : ArrayAdapter<Row>(activity, R.layout.row, rows) {
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val view = old ?: LayoutInflater.from(context).inflate(R.layout.row, parent, false)
            val row = getItem(position)!!
            view.findViewById<TextView>(R.id.rowTitle).text = row.title
            val details = view.findViewById<TextView>(R.id.rowDetails)
            details.text = row.details
            details.visibility = if (row.details.isEmpty()) View.GONE else View.VISIBLE
            details.setTextColor(context.getColor(if (row.marked) R.color.accent else R.color.text_dim))
            val icon = view.findViewById<ImageView>(R.id.rowIcon)
            icon.visibility = if (row.icon == 0) View.GONE else View.VISIBLE
            icon.setImageResource(row.icon)
            return view
        }
    }

    /** Asks before something is deleted; the button has a warning colour. */
    fun confirmDelete(activity: Activity, title: String, text: String, onCancel: () -> Unit, onDelete: () -> Unit) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("Delete") { _, _ -> onDelete() }
            .setNegativeButton("Cancel") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(activity.getColor(R.color.warning))
    }

    /** The values of one setting, or its text. [onSet] is called after a change. */
    fun chooseOption(activity: Activity, option: Option, onSet: () -> Unit) {
        chooseValue(activity, option, onBack = {}) { value ->
            if (Status.state != Status.State.IDLE) {   // started by remote control in the meantime
                message(activity, "Settings are locked while recording.")
                return@chooseValue
            }
            option.set(activity, value)
            onSet()
        }
    }

    /** The values to choose from, and "Custom ..." if the setting allows a number of the user's own. */
    fun chooseValue(activity: Activity, option: Option, onBack: () -> Unit, onChoose: (String) -> Unit) {
        val current = option.get(activity)
        if (option.isText) {
            askText(
                activity, option.title, current, option.hint, isSecret = option.isSecret && option.lines == 1,
                sentences = false, lines = option.lines, onCancel = onBack, onOk = onChoose,
            )
            return
        }
        val custom = option.custom
        val isCustom = current !in option.values
        val labels = option.values.toMutableList()
        if (custom != null) labels += if (isCustom) "Custom: $current" else "Custom ..."
        AlertDialog.Builder(activity)
            .setTitle(option.title)
            .setSingleChoiceItems(labels.toTypedArray(), if (isCustom) labels.size - 1 else option.values.indexOf(current)) { dialog, i ->
                dialog.dismiss()
                if (i < option.values.size) onChoose(option.values[i])
                else askCustom(activity, option, custom!!, if (isCustom) custom.number(current) else "", onBack, onChoose)
            }
            .setNegativeButton("Back") { _, _ -> onBack() }
            .setOnCancelListener { onBack() }
            .show()
    }

    private fun askCustom(activity: Activity, option: Option, custom: Custom, typed: String, onBack: () -> Unit, onChoose: (String) -> Unit) {
        askText(
            activity, option.title, typed, custom.unit, isNumber = true, message = custom.question,
            onCancel = { chooseValue(activity, option, onBack, onChoose) },
        ) { text ->
            val value = custom.parse(text)
            if (value != null) onChoose(value)
            else message(activity, "Please enter a number from ${custom.range}.") { askCustom(activity, option, custom, text, onBack, onChoose) }
        }
    }

    /** Asks for a line of text (or a number). [message] = a line of explanation above the field. */
    fun askText(
        activity: Activity, title: String, value: String, hint: String = "", isNumber: Boolean = false,
        isSecret: Boolean = false, sentences: Boolean = true, lines: Int = 1, message: String = "",
        onCancel: () -> Unit = {}, onOk: (String) -> Unit,
    ) {
        val field = EditText(activity)
        field.setText(value)
        field.setSelection(value.length)
        field.hint = hint
        field.inputType = when {
            isNumber -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            isSecret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            lines > 1 -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            sentences -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        if (lines > 1) field.maxLines = lines
        val margin = (20 * activity.resources.displayMetrics.density).toInt()
        val frame = FrameLayout(activity)
        frame.addView(
            field,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(margin, 0, margin, 0) }
        )
        val builder = AlertDialog.Builder(activity)
        if (message.isNotEmpty()) builder.setMessage(message)
        val dialog = builder
            .setTitle(title)
            .setView(frame)
            .setPositiveButton("OK") { _, _ -> onOk(field.text.toString().trim()) }
            .setNegativeButton("Cancel") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .create()
        dialog.setCanceledOnTouchOutside(false)   // a slip of the finger must not lose the text
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        // The field, not the explanation above it, gets the keyboard. A number is replaced by typing.
        if (isNumber) field.selectAll()
        field.requestFocus()
    }
}
