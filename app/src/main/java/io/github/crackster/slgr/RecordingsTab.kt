package io.github.crackster.slgr

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.io.IOException

/** The finished recordings: search, open, share, and the file server for the own WiFi. */
class RecordingsTab(
    activity: Activity, private val menu: RecordingsMenu, private val openPage: (Page?) -> Unit,
) : Page(activity) {
    private var items: List<RecordingItem>? = null   // null = being read
    private var query = ""
    private var loading = false
    private var serverBusy = false
    private var importing = false
    private var shownState = ""
    private var listColumn: LinearLayout? = null
    private var viewer: SessionViewer? = null

    override fun fill() {
        title("Recordings")
        if (Status.state != Status.State.IDLE) {
            text("Available after the recording.")
            shownState = state()
            return
        }
        shownState = state()
        if (SessionShare.percent >= 0)
            row(Row("Preparing a file: ${SessionShare.percent} %", "Tap to stop it", R.drawable.ic_share, marked = true)) { SessionShare.cancel() }
        val search = searchField("Search name, tag, place, sensor", query)
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) {
                query = s.toString().trim()
                fillList()
            }
            override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
        })
        buttons(
            newButton(if (menu.tagFilter.isEmpty()) "Sort: ${Settings.sortBy.get(activity)}" else "Only tag: ${menu.tagFilter}", R.drawable.ic_rates) {
                menu.showSort()
            },
            newButton("Select several", R.drawable.ic_recordings) { items?.let { menu.showSeveral(shown(it)) } },
        )
        server()
        heading("On this phone")
        listColumn = add(LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL })
        fillList()
        map()
        load()
    }

    private fun load() {
        if (loading) return
        loading = true
        val app = activity.applicationContext
        Thread {
            val list = RecordingIndex.load(app)
            activity.runOnUiThread {
                loading = false
                items = list
                if (!activity.isDestroyed) fillList()
            }
        }.start()
    }

    private fun shown(all: List<RecordingItem>): List<RecordingItem> {
        val list = all.filter { (menu.tagFilter.isEmpty() || menu.tagFilter in it.notes.tagList()) && it.matches(query) }
        return when (Settings.sortBy.get(activity)) {
            "Oldest" -> list.sortedBy { it.session.name }
            "Longest" -> list.sortedByDescending { it.seconds }
            "Shortest" -> list.sortedBy { it.seconds }
            "Name" -> list.sortedBy { it.title.lowercase() }
            else -> list   // newest first
        }
    }

    private fun fillList() {
        val into = listColumn ?: return
        into.removeAllViews()
        val all = items
        val list = all?.let { shown(it) } ?: emptyList()
        val empty = when {
            all == null -> "Loading ..."
            all.isEmpty() -> "No recordings yet."
            list.isEmpty() -> "Nothing found."
            else -> ""
        }
        inside(into) {
            if (all != null && all.isEmpty()) empty(R.drawable.ic_recordings, "No recordings yet", "Tap START on the Logger page. Each recording shows up here after STOP.")
            else if (empty.isNotEmpty()) text(empty)
            for (item in list) {
                val facts = listOf(
                    if (item.notes.name.isEmpty()) "" else item.date,
                    if (item.seconds < 0) "not finished" else "${item.seconds / 60} min ${item.seconds % 60} s",
                    Formatter.formatFileSize(activity, item.size), item.place, item.notes.tags,
                    if (item.sensors.isEmpty()) "" else "${item.sensors.size} sources",
                )
                row(Row(item.title, facts.filter { it.isNotEmpty() }.joinToString(" · "), R.drawable.ic_plot)) { open(item) }
            }
        }
    }

    fun open(item: RecordingItem, seconds: Float = 0f) {
        viewer?.close()
        val v = SessionViewer(activity, item, menu, seconds) { openPage(null) }
        viewer = v
        openPage(v)
    }

    /** After the screen was built again (e.g. a rotation): the recording [name] at [seconds]. */
    fun reopen(name: String, seconds: Float) {
        val app = activity.applicationContext
        Thread {
            val item = RecordingIndex.load(app).firstOrNull { it.session.name == name }
            activity.runOnUiThread { if (item != null && !activity.isDestroyed && viewer == null) open(item, seconds) }
        }.start()
    }

    /** The page of one recording was left. */
    fun viewerClosed() {
        viewer?.close()
        viewer = null
    }

    // -------------------------------------------------------------- server

    private fun server() {
        heading("Copy to a computer in the same WiFi")
        if (!FileServer.isRunning) {
            button(if (serverBusy) "Starting ..." else "Start the file server", R.drawable.ic_share) { startServer() }
            return
        }
        text("Open this address in a browser, or scan the code:")
        add(TextView(activity).apply {
            text = FileServer.address
            textSize = 20f
            setTextColor(activity.getColor(R.color.text))
            setTextIsSelectable(true)
        })
        text("Code: ${FileServer.shownCode}. It works until you stop it or leave SLGR. The connection is not encrypted, so use it only in a WiFi you trust.")
        val image = ImageView(activity)
        image.setImageBitmap(QrCode.draw(FileServer.link, (220 * dp).toInt()))
        image.contentDescription = "QR code of the address"
        add(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (220 * dp).toInt()))
        button("Stop the file server", R.drawable.ic_pause) {
            Thread { FileServer.stop() }.start()
            activity.window.decorView.postDelayed({ refresh() }, 300)
        }
    }

    private fun startServer() {
        if (serverBusy) return
        serverBusy = true
        refresh()
        val app = activity.applicationContext
        Thread {
            val error = try {
                FileServer.start(app)
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            activity.runOnUiThread {
                serverBusy = false
                if (activity.isDestroyed) return@runOnUiThread
                refresh()
                if (error != null) Ui.message(activity, error)
            }
        }.start()
    }

    // ----------------------------------------------------------------- map

    private fun map() {
        heading("Offline map behind the route")
        val file = OfflineMap.file(activity)
        when {
            importing -> text("Copying the map ...")
            file.exists() -> row(Row("Remove the map", Formatter.formatFileSize(activity, file.length()), R.drawable.ic_delete)) {
                file.delete()
                refresh()
            }
            else -> row(Row("Choose a map file", "MBTiles with pictures (png or jpg). Without one, a grid is shown.", R.drawable.ic_location)) {
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                try {
                    activity.startActivityForResult(pick, REQUEST_MAP)
                } catch (e: ActivityNotFoundException) {
                    Ui.message(activity, "This phone has no file picker.")
                }
            }
        }
    }

    fun importMap(uri: Uri) {
        importing = true
        refresh()
        val app = activity.applicationContext
        Thread {
            var error: String? = null
            val part = File(app.getExternalFilesDir(null), "map.part")
            try {
                (app.contentResolver.openInputStream(uri) ?: throw IOException("cannot open the file")).use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (part.usableSpace < Status.WARN_FREE_BYTES) throw IOException("not enough free storage")
                            out.write(buffer, 0, n)
                        }
                    }
                }
                val map = OfflineMap.open(part) { error = it }
                map?.close()
                if (map != null && !part.renameTo(OfflineMap.file(app))) throw IOException("cannot store the file")
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            part.delete()
            activity.runOnUiThread {
                importing = false
                if (activity.isDestroyed) return@runOnUiThread
                refresh()
                error?.let { Ui.message(activity, it) }
            }
        }.start()
    }

    // -------------------------------------------------------------- update

    private fun state() = "${Status.state} ${SessionShare.percent} ${FileServer.isRunning}"

    /** Only if something else changed: typing in the search must not be disturbed. */
    override fun update() {
        if (state() != shownState) refresh()
    }

    companion object {
        const val REQUEST_MAP = 2
    }
}
