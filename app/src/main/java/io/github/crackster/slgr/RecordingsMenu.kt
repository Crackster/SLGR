package io.github.crackster.slgr

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.text.format.Formatter
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/** The dialogs about finished recordings: sort, name, share, delete. [onChange] shows the list again. */
class RecordingsMenu(private val activity: Activity, private val onChange: () -> Unit) {

    var tagFilter = ""   // "" = all
        private set
    private var busy = false     // a background thread is at work

    /** Does slow disk work in the background, then continues on the main thread if that still makes sense. */
    private fun <T> inBackground(work: () -> T, then: (T) -> Unit) {
        if (busy) return
        busy = true
        Thread {
            val result = work()
            activity.runOnUiThread {
                busy = false
                if (!activity.isFinishing && !activity.isDestroyed && Status.state == Status.State.IDLE) then(result)
            }
        }.start()
    }

    private fun show() = onChange()

    private fun labels(items: List<RecordingItem>): Array<CharSequence> =
        items.map { Ui.twoLines(activity, it.title, listOf(it.date, it.place, it.notes.tags).filter { t -> t.isNotEmpty() }.joinToString(" · ")) }.toTypedArray()

    fun showSort() {
        val values = Settings.sortBy.values
        val tags = SessionShare.sessions(activity).flatMap { Notes.load(it).tagList() }.distinct().sorted()
        fun row(text: String, isChosen: Boolean) = Row(text, if (isChosen) "chosen" else "", marked = isChosen)
        val rows = values.map { row("Sort: $it", it == Settings.sortBy.get(activity)) } +
            (if (tags.isEmpty()) emptyList() else listOf(row("All tags", tagFilter.isEmpty()))) +
            tags.map { row("Only tag: $it", it == tagFilter) }
        Ui.list(activity, "Sort and filter", rows, onBack = ::show) { i ->
            if (i < values.size) Settings.sortBy.set(activity, values[i])
            else tagFilter = tags.getOrElse(i - values.size - 1) { "" }
            show()
        }.show()
    }

    // ------------------------------------------------------- one recording

    fun showOne(item: RecordingItem) {
        val rows = listOf(
            Row("Share or export", "Zip, CSV, JSON, SQLite, Excel, KML", R.drawable.ic_share),
            Row("Name, tags and note", item.notes.note, R.drawable.ic_edit),
            Row("Delete", "", R.drawable.ic_delete),
        )
        Ui.list(activity, item.title, rows) { i ->
            when (i) {
                0 -> chooseFormat(item)
                1 -> editName(item)
                else -> confirmDelete(listOf(item))
            }
        }.show()
    }

    private fun editName(item: RecordingItem) {
        val old = item.notes
        fun back() = showOne(item)
        Ui.askText(activity, "Name", old.name, "empty = date and time", onCancel = ::back) { name ->
            Ui.askText(activity, "Tags", old.tags, "separated by commas", onCancel = ::back) { tags ->
                Ui.askText(activity, "Note", old.note, onCancel = ::back) { note ->
                    try {
                        Notes(name, tags, note).save(item.session, InfoFile.isCsv(item.session))
                    } catch (e: IOException) {
                        Ui.message(activity, "Could not save: ${e.message}")
                    }
                    show()
                }
            }
        }
    }

    // ------------------------------------------------------ share, delete

    private fun chooseFormat(item: RecordingItem) {
        val formats = listOf(SessionShare.ZIP, SessionShare.ZIP_DATA) + Exporter.FORMATS.keys
        Ui.list(activity, "Share as", formats.map { Row(it) }, onBack = { showOne(item) }) { i ->
            confirmShare(listOf(item), formats[i])
        }.show()
    }

    private fun confirmShare(items: List<RecordingItem>, format: String) {
        if (SessionShare.percent >= 0) {
            AlertDialog.Builder(activity)
                .setMessage("A recording is being prepared for sharing.")
                .setPositiveButton("Continue", null)
                .setNegativeButton("Stop it") { _, _ -> SessionShare.cancel() }
                .show()
            return
        }
        val size = SessionShare.neededBytes(items.map { it.session }, format)
        val free = activity.getExternalFilesDir(null)?.usableSpace ?: 0L
        val builder = AlertDialog.Builder(activity)
            .setTitle(if (items.size == 1) items[0].title else "${items.size} recordings")
            .setNegativeButton("Cancel", null)
        if (free > size + Status.STOP_FREE_BYTES) {
            builder.setMessage(
                "A recording shows where and when you were. Video, photos and sound can show other people, " +
                    "and lists of WiFi and Bluetooth devices belong to others too. Share it only with people you trust.\n\n" +
                    "Keep SLGR open until the share menu appears."
            )
            builder.setPositiveButton("Share") { _, _ -> SessionShare.start(activity, items.map { it.session }, format) }
        } else {
            builder.setMessage(
                "Not enough free storage to prepare this (${Formatter.formatFileSize(activity, size)}). Copy it with a PC instead."
            )
        }
        builder.show()
    }

    /** Opens Android's share menu. */
    fun offer(file: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        val type = when (file.extension) {
            "zip" -> "application/zip"
            "csv" -> "text/csv"
            "json" -> "application/json"
            "kml" -> "application/vnd.google-earth.kml+xml"
            "gpx" -> "application/gpx+xml"
            "geojson" -> "application/geo+json"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            else -> "application/octet-stream"
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType(type)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)   // the read permission is attached to this
        activity.startActivity(Intent.createChooser(send, file.name))
    }

    fun showSeveral(items: List<RecordingItem>) {
        val checked = BooleanArray(items.size)
        fun chosen() = items.filterIndexed { i, _ -> checked[i] }
        AlertDialog.Builder(activity)
            .setTitle("Select")
            .setMultiChoiceItems(labels(items), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Share") { _, _ ->
                if (chosen().isEmpty()) show() else confirmShare(chosen(), SessionShare.ZIP)
            }
            .setNeutralButton("Delete") { _, _ -> if (chosen().isEmpty()) show() else confirmDelete(chosen()) }
            .setNegativeButton("Back") { _, _ -> show() }
            .show()
    }

    private fun confirmDelete(items: List<RecordingItem>) {
        val size = Formatter.formatFileSize(activity, items.sumOf { it.size })
        val title = if (items.size == 1) "Delete this recording?" else "Delete ${items.size} recordings?"
        val names = items.take(10).joinToString("\n") { it.title } + (if (items.size > 10) "\n..." else "")
        Ui.confirmDelete(activity, title, "$names\n\n$size. This cannot be undone.", onCancel = ::show) {
            inBackground({ items.map { it.session.deleteRecursively() }.all { it } }) { complete ->
                if (complete) show() else Ui.message(activity, "Not everything could be deleted.", onClose = ::show)
            }
        }
    }
}
