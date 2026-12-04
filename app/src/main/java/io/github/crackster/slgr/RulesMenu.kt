package io.github.crackster.slgr

import android.app.Activity
import android.app.AlertDialog

/** The dialogs for "if ..., then ...". */
class RulesMenu(private val activity: Activity, private val onClose: () -> Unit) {

    fun show() {
        val rules = Rules.load(activity)
        val rows = rules.map { Row("If ${it.what}", it.actions.joinToString(", ") + more(it), R.drawable.ic_rules) }
        val builder = Ui.list(activity, if (rules.isEmpty()) "No rules yet" else "Rules", rows, onBack = onClose) { i -> edit(rules[i], i) }
        if (rules.size < Rules.MAX) builder.setPositiveButton("Add") { _, _ -> chooseCondition() }
        builder.show()
    }

    private fun more(rule: Rule) = if (rule.cooldownS > 0) " · at most every ${seconds(rule)} s" else ""

    private fun seconds(rule: Rule) = rule.cooldownS.toString().removeSuffix(".0")

    // ----------------------------------------------------------- condition

    private fun chooseCondition() {
        val rows = Rules.CONDITIONS.map { Row(it) } +
            Row("A value of a sensor", "e.g. accel.z > 2.5g, checked at every sample") +
            Row("An MQTT message", "from my broker, see Streams")
        Ui.list(activity, "If ...", rows, onBack = ::show) { i ->
            when (i) {
                Rules.CONDITIONS.size -> chooseChannel()
                Rules.CONDITIONS.size + 1 -> askTopic()
                else -> askNumber(Rules.CONDITIONS[i], ::chooseCondition)
            }
        }.show()
    }

    /** All that can be there during a recording. */
    private fun channels(): Map<String, List<String>> {
        val map = LinkedHashMap<String, List<String>>()
        for (kind in SensorKind.allOnPhone(activity)) map[kind.csvName] = Schema.usualKeys(kind.csvName)
        map["location"] = listOf("speed_mps", "alt", "bearing", "acc_m", "lat", "lon")
        map["microphone"] = listOf("dBFS")
        map["battery"] = listOf("percent", "charging")
        map["brightness"] = listOf("brightness")
        for ((name, channel) in LiveHub.channels) if ('/' !in name) map[name] = channel.keys   // also Bluetooth sensors
        return map
    }

    private fun chooseChannel() {
        val channels = channels()
        val names = channels.keys.toList()
        val other = "Other ..."
        val rows = names.map { Row(SensorKind.titleOf(it), listOf(it, SensorKind.unitOf(it)).filter { t -> t.isNotEmpty() }.joinToString(" · ")) } + Row(other)
        Ui.list(activity, "Sensor", rows, onBack = ::chooseCondition) { i ->
            if (i < names.size) chooseKey(names[i], channels.getValue(names[i]))
            else Ui.askText(activity, "Sensor and value", "", "e.g. ble_belt_heart_rate.value", sentences = false, onCancel = ::chooseChannel) { text ->
                chooseDirection(text.substringBeforeLast('.'), text.substringAfterLast('.', "value"))
            }
        }.show()
    }

    private fun chooseKey(channel: String, keys: List<String>) {
        if (keys.size == 1) chooseDirection(channel, keys[0])
        else Ui.list(activity, SensorKind.titleOf(channel), keys.map { Row(it) }, onBack = ::chooseChannel) { i -> chooseDirection(channel, keys[i]) }.show()
    }

    private fun chooseDirection(channel: String, key: String) {
        Ui.list(activity, "$channel.$key", listOf(Row("> larger than"), Row("< smaller than")), onBack = ::chooseChannel) { i ->
            askNumber("$channel.$key " + (if (i == 0) ">" else "<"), ::chooseChannel)
        }.show()
    }

    private fun askNumber(condition: String, back: () -> Unit) {
        val unit = SensorKind.unitOf(condition.substringBeforeLast('.'))
        val hint = if (unit == "m/s²") "in m/s², or e.g. 2.5g" else unit
        val live = condition !in Rules.CONDITIONS
        Ui.askText(activity, "If $condition", "", hint, isNumber = !live, sentences = false, onCancel = back) { text ->
            val rule = Rules.number(text)?.let { Rule(condition, it, listOf(Rules.MARK)) }
            if (rule == null || !Rules.isValid(rule)) Ui.message(activity, "Please enter a number.", onClose = back)
            else edit(rule, -1)
        }
    }

    private fun askTopic() {
        Ui.askText(activity, "Topic of the MQTT message", "", "e.g. home/door or sensors/+/alarm", sentences = false, onCancel = ::chooseCondition) { topic ->
            when {
                topic.isBlank() -> chooseCondition()
                !Rules.isTopicFilter(topic) -> Ui.message(activity, "+ and # must stand alone between the / and # only at the end, e.g. sensors/+/alarm or home/#.", onClose = ::askTopic)
                else -> edit(Rule(Rules.MQTT + topic, 0.0, listOf(Rules.MARK)), -1)
            }
        }
    }

    // ---------------------------------------------------------------- edit

    /** [index] -1 = a new rule. */
    private fun edit(rule: Rule, index: Int) {
        fun changed(actions: List<String> = rule.actions, text: String = rule.text, cooldown: Double = rule.cooldownS) =
            edit(Rule(rule.condition, rule.value, actions, text, cooldown), index)
        fun again() = edit(rule, index)
        val rows = listOf(
            Row("Then", rule.actions.joinToString(", "), marked = true),
            Row(if (rule.isMqtt) "Only if the message has this text" else "Text of the marker or message", rule.text.ifEmpty { if (rule.isMqtt) "any message" else "rule: ${rule.what}" }),
            Row("Not again within", if (rule.cooldownS > 0) "${seconds(rule)} s" else "no limit"),
        )
        val builder = Ui.list(activity, "If ${rule.what}", rows, onBack = ::show) { i ->
            when (i) {
                0 -> chooseActions(rule, ::again) { changed(actions = it) }
                1 -> Ui.askText(activity, rows[1].title, rule.text, sentences = false, onCancel = ::again) { changed(text = it.take(100)) }
                else -> Ui.askText(activity, "Not again within ... seconds", if (rule.cooldownS > 0) seconds(rule) else "", isNumber = true, onCancel = ::again) {
                    changed(cooldown = (Rules.number(it) ?: 0.0).coerceIn(0.0, 86_400.0))
                }
            }
        }
        builder.setPositiveButton("Save") { _, _ ->
            val rules = Rules.load(activity).toMutableList()
            if (index in rules.indices) rules[index] = rule else rules += rule
            Rules.save(activity, rules)
            show()
        }
        if (index >= 0) builder.setNeutralButton("Delete") { _, _ ->
            Ui.confirmDelete(activity, "Delete this rule?", rule.toString(), onCancel = ::show) {
                Rules.save(activity, Rules.load(activity).filterIndexed { i, _ -> i != index })
                show()
            }
        }
        builder.show()
    }

    private fun chooseActions(rule: Rule, back: () -> Unit, onOk: (List<String>) -> Unit) {
        val labels = Rules.ACTIONS.map { it.replaceFirstChar { c -> c.uppercase() } }.toTypedArray()
        val checked = Rules.ACTIONS.map { it in rule.actions }.toBooleanArray()
        AlertDialog.Builder(activity)
            .setTitle("Then ...")
            .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("OK") { _, _ ->
                val actions = Rules.ACTIONS.filterIndexed { i, _ -> checked[i] }
                if (actions.isEmpty()) back() else onOk(actions)
            }
            .setNegativeButton("Back") { _, _ -> back() }
            .setOnCancelListener { back() }
            .show()
    }
}
