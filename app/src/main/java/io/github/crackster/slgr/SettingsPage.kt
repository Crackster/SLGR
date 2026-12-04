package io.github.crackster.slgr

import android.app.Activity

/** All settings: first the groups, then the settings of one group. [onChange] is called after each change. */
class SettingsPage(activity: Activity, private val onChange: (Option) -> Unit) : Page(activity) {

    /** The group shown, or null for the list of groups. MainActivity keeps it across a rotation. */
    var group: String? = null

    private val icons = mapOf(
        "Camera" to R.drawable.ic_camera, "Location" to R.drawable.ic_location, "Sound" to R.drawable.ic_mic,
        "Other data" to R.drawable.ic_bluetooth, "Recording" to R.drawable.ic_timer, "Markers" to R.drawable.ic_marker,
        "File formats" to R.drawable.ic_recordings,
        "Export" to R.drawable.ic_share, "Appearance" to R.drawable.ic_palette, RATES to R.drawable.ic_rates,
    )

    /** The headings of the first level, and the groups under each. */
    private val sections = listOf(
        "What is recorded" to listOf("Camera", "Location", "Sound", "Other data", RATES),
        "While recording" to listOf("Recording", "Markers", RULES),
        "Files" to listOf("File formats", "Export"),
        "Look" to listOf("Appearance"),
    )

    private fun groups(): Map<String, List<Option>> = (Settings.groups + (RATES to rates())).toMap()

    private fun rates(): List<Option> =
        SensorKind.allOnPhone(activity).filter { it.isEnabled(activity) && it.continuous }.map { it.rate }

    override fun fill() {
        val options = group?.let { groups()[it] }
        if (options == null) {
            group = null
            showGroups()
        } else {
            showOptions(group!!, options)
        }
    }

    private fun showGroups() {
        title("Settings")
        when {
            Status.state != Status.State.IDLE -> text("Locked while recording.")
            Profiles.isLocked(activity) -> text("Locked by the profile \"${Profiles.name(activity)}\". Leave it on the Profiles page to change them.")
        }
        val groups = groups()
        for ((heading, names) in sections) {
            heading(heading)
            for (name in names) {
                if (name == RULES) {
                    val rules = Rules.load(activity).size
                    row(Row("Rules", if (rules == 0) "If ..., then ...: none yet" else "$rules active", R.drawable.ic_rules, marked = rules > 0)) {
                        if (!locked()) RulesMenu(activity, ::refresh).show()   // part of a profile, like the other settings
                    }
                    continue
                }
                val options = groups.getValue(name)
                row(Row(name, changed(options), icons.getValue(name), options.any { !it.isDefault(activity) })) { open(name) }
            }
        }
    }

    /** What differs from the defaults. */
    private fun changed(options: List<Option>): String =
        if (options.isEmpty()) "No sensor with a rate is switched on"
        else options.filter { !it.isDefault(activity) }.joinToString(" · ") { "${it.title}: ${it.get(activity)}" }.ifEmpty { "Default" }

    private fun showOptions(name: String, options: List<Option>) {
        title(name)
        if (options.isEmpty()) {
            text("First switch on a sensor that has a rate, on the Logger page.")
            return
        }
        for (o in options) option(o) { onChange(o) }
    }

    private fun open(name: String) {
        group = name
        refresh()
        scrollToTop()
    }

    override fun onBack(): Boolean {
        if (group == null) return false
        group = null
        refresh()
        scrollToTop()
        return true
    }

    private companion object {
        const val RATES = "Sensor rates"
        const val RULES = "Rules"
    }
}
