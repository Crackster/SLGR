package io.github.crackster.slgr

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.location.LocationManager
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.text.SpannableString
import android.text.Spanned
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.util.Locale

/** The only screen, with four pages. It shows Status and tells RecordingService to start or stop. */
class MainActivity : Activity(), LifecycleOwner {

    // CameraX opens and closes the camera according to this state (see onStart/onStop).
    override val lifecycle = LifecycleRegistry(this)

    private lateinit var stateChip: TextView
    private lateinit var timeValue: TextView
    private lateinit var speedValue: TextView
    private lateinit var gpsValue: TextView
    private lateinit var accelValue: TextView
    private lateinit var storageValue: TextView
    private lateinit var summaryText: TextView   // what is or will be recorded
    private lateinit var messageText: TextView
    private lateinit var previewImage: ImageView
    private lateinit var noPreviewText: TextView
    private lateinit var plot: PlotView
    private lateinit var livePlot: LivePlot
    private lateinit var scroll: ScrollView
    private lateinit var panel: View             // the preview and, upright, the tiles
    private lateinit var quickBar: View
    private lateinit var liveText: TextView
    private lateinit var leftButton: Button    // idle: sensors, recording: pause
    private lateinit var rightButton: Button   // idle: camera, recording: marker
    private lateinit var settingsButton: ImageButton
    private lateinit var button: Button
    private lateinit var recordingDot: View      // on the Logger tab
    private val handler = Handler(Looper.getMainLooper())
    private val recordingsMenu = RecordingsMenu(this) {
        openPage(null)   // a recording may be gone or have another name
        currentPage?.refresh()
    }
    private lateinit var settingsPage: SettingsPage
    private var tab = 0                          // 0 = Logger
    private var pages = emptyList<Page>()        // the pages 1 to 3
    private var subPage: Page? = null            // e.g. one recording
    private val currentPage get() = subPage ?: pages.getOrNull(tab - 1)
    private lateinit var recordingsTab: RecordingsTab
    private lateinit var profilesTab: ProfilesTab
    private var cards = emptyList<SensorCard>()
    private lateinit var idleFeed: IdleFeed
    private var feeding = false
    private val visibleRect = Rect()

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraProviderRequested = false
    private var idlePreview: ImageAnalysis? = null
    private var idlePreviewFailed = false
    private var lastPictureMs = 0L
    private var countdownEndMs = 0L            // 0 = no countdown running
    private var plotKind: SensorKind? = null   // null = the camera picture is shown
    private var remoteCommand: Uri? = null     // waits until the screen is visible
    private var summary = ""

    /** Dark, light, or like the phone: decides between the folders values and values-notnight. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val night = when (Settings.theme.get(base)) {
            "Dark" -> Configuration.UI_MODE_NIGHT_YES
            "Light" -> Configuration.UI_MODE_NIGHT_NO
            else -> return
        }
        val config = Configuration()
        config.fontScale = 0f   // 0 = do not change the phone's text size
        config.uiMode = night
        applyOverrideConfiguration(config)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.currentState = Lifecycle.State.CREATED
        setContentView(R.layout.activity_main)
        stateChip = findViewById(R.id.stateChip)
        timeValue = tile(R.id.timeTile, "TIME")
        speedValue = tile(R.id.speedTile, "SPEED")
        gpsValue = tile(R.id.gpsTile, "GPS")
        accelValue = tile(R.id.accelTile, "ACCEL")
        storageValue = tile(R.id.storageTile, "FREE")
        summaryText = findViewById(R.id.summaryText)
        messageText = findViewById(R.id.messageText)
        previewImage = findViewById(R.id.previewImage)
        noPreviewText = findViewById(R.id.noPreviewText)
        val frame = findViewById<FrameLayout>(R.id.previewFrame)
        frame.clipToOutline = true   // cut the picture to the round corners
        frame.setOnClickListener { chooseView() }
        plot = PlotView(this)
        plot.visibility = View.GONE
        frame.addView(plot, 0)   // behind the messages
        livePlot = LivePlot(this, plot)
        idleFeed = IdleFeed(this)
        scroll = findViewById(R.id.scroll)
        panel = findViewById(R.id.panel) ?: frame   // sideways only the preview scrolls
        quickBar = findViewById(R.id.quickBar)
        liveText = findViewById(R.id.liveText)
        scroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ -> sizePanel(bottom - top) }
        recordingsTab = RecordingsTab(this, recordingsMenu, ::openPage)
        settingsPage = SettingsPage(this, ::settingChanged)
        profilesTab = ProfilesTab(this, ::openPage, { openPage(settingsPage) }) {
            Peers.restart(this)
            recreate()   // everything may be different
        }
        pages = listOf(recordingsTab, StreamsTab(this, ::openPage, ::settingChanged), profilesTab)
        setUpTabs()
        fitInsets()
        leftButton = findViewById(R.id.leftButton)
        leftButton.setOnClickListener { if (Status.state == Status.State.RECORDING) togglePause() else showSensorMenu() }
        rightButton = findViewById(R.id.rightButton)
        rightButton.setOnClickListener { if (Status.state == Status.State.RECORDING) chooseMarker() else switchCamera() }
        settingsButton = findViewById(R.id.settingsButton)
        settingsButton.setOnClickListener { openPage(settingsPage) }
        button = findViewById(R.id.startStopButton)
        button.setOnClickListener { onButton() }

        // savedInstanceState is null on a real launch, non-null after e.g. a rotation.
        if (savedInstanceState != null) {
            countdownEndMs = savedInstanceState.getLong("countdown")
            tab = savedInstanceState.getInt("tab")
            val plotName = savedInstanceState.getString("plot")
            plotKind = SensorKind.allOnPhone(this).firstOrNull { it.csvName == plotName }
        } else {
            SessionShare.deleteFiles(this, olderThanMs = 24 * 3600 * 1000L)   // do not waste storage
            // Opened again from the list of recent apps: that is the old command, not a new one.
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) takeRemoteCommand(intent)
            val missing = missingPermissions()
            if (missing.isEmpty()) askBatteryOnce()
            else askFor(missing)
        }
        showTab(tab)
        // A page stays open when the screen is built again, e.g. after a rotation or a new theme.
        savedInstanceState?.getString("settings")?.let {
            settingsPage.group = it.ifEmpty { null }
            openPage(settingsPage)
        }
        savedInstanceState?.getString("viewer")?.let { recordingsTab.reopen(it, savedInstanceState.getFloat("viewer_s")) }
        if (savedInstanceState?.getBoolean("peers") == true) openPage(PeersPage(this))
        if (savedInstanceState?.getBoolean("qr") == true) profilesTab.scan()
    }

    // --------------------------------------------------------------- pages

    /** Shows a page above the current one; null = back to that. */
    private fun openPage(page: Page?) {
        val old = subPage
        if (old === page) return
        old?.onHide()
        if (old is SessionViewer) recordingsTab.viewerClosed()
        if (old === settingsPage) settingsPage.group = null   // next time: the list of groups
        old?.onClose = null
        page?.onClose = ::goBack
        subPage = page
        showTab(tab)
        if (tab == 0) restartPreview()   // no camera under a page
        if (Build.VERSION.SDK_INT >= 33) {   // the back gesture closes it
            val dispatcher = onBackInvokedDispatcher
            if (page != null && old == null)
                dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback as android.window.OnBackInvokedCallback)
            if (page == null) dispatcher.unregisterOnBackInvokedCallback(backCallback as android.window.OnBackInvokedCallback)
        }
    }

    /** An OnBackInvokedCallback, which does not exist before Android 13. */
    private val backCallback: Any? =
        if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { goBack() } else null

    /** One step back: within the page (e.g. a group of settings), else to the tab. */
    private fun goBack() {
        if (subPage?.onBack() != true) openPage(null)
    }

    @SuppressLint("GestureBackNavigation")   // Android 13 and newer use backCallback
    @Deprecated("Deprecated in Java")   // only Android 12 and older still call it
    override fun onBackPressed() {
        if (subPage != null) goBack()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")   // the new way needs another library
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(request, result, data)
        if (request == ProfilesTab.REQUEST_SAVE && result != RESULT_OK) profilesTab.cancelSave()
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        when (request) {
            RecordingsTab.REQUEST_MAP -> recordingsTab.importMap(uri)
            ProfilesTab.REQUEST_SAVE -> profilesTab.save(uri)
            ProfilesTab.REQUEST_OPEN -> profilesTab.open(uri)
        }
    }

    private fun showTab(i: Int) {
        if (i != tab) {
            if (subPage != null) openPage(null)
            currentPage?.onHide()
            restartPreview()   // only the Logger page needs the camera
        }
        tab = i
        // A page such as the settings can lie above the Logger too.
        findViewById<View>(R.id.loggerPage).visibility = if (i == 0 && subPage == null) View.VISIBLE else View.GONE
        val frame = findViewById<FrameLayout>(R.id.otherPage)
        frame.visibility = if (currentPage == null) View.GONE else View.VISIBLE
        frame.removeAllViews()
        currentPage?.let {
            frame.addView(it.view)
            it.refresh()
        }
        TABS.forEachIndexed { k, id ->
            val t = findViewById<View>(id)
            val open = k == i
            // The pill of a newly opened tab grows out of its icon (not at the start of the app).
            if (open && !t.isSelected && t.isLaidOut) t.findViewById<View>(R.id.tabPill).apply {
                scaleX = 0.4f
                animate().scaleX(1f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
            }
            t.isSelected = open   // colours and pill follow, see layout/tab.xml
        }
    }

    /** Icon, name and click of the four tabs. */
    private fun setUpTabs() {
        // TalkBack: "Logger, selected, button"
        val asButton = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        TABS.forEachIndexed { i, id ->
            val t = findViewById<View>(id)
            t.findViewById<ImageView>(R.id.tabIcon).setImageResource(TAB_ICONS[i])
            t.findViewById<TextView>(R.id.tabLabel).setText(TAB_NAMES[i])
            t.accessibilityDelegate = asButton
            // The open tab again: back to its first page.
            t.setOnClickListener { if (i == tab && subPage != null) openPage(null) else showTab(i) }
        }
        recordingDot = findViewById<View>(R.id.loggerTab).findViewById(R.id.tabBadge)
    }

    /** The red dot on the Logger tab: a recording runs, also while another page is open. */
    private fun updateRecordingDot() {
        val recording = Status.state == Status.State.RECORDING
        if (recording == (recordingDot.visibility == View.VISIBLE)) return
        recordingDot.visibility = if (recording) View.VISIBLE else View.GONE
        findViewById<View>(R.id.loggerTab).contentDescription =
            if (recording) getString(R.string.tab_logger) + ", recording" else null
    }

    /**
     * Keeps the content out from under the status bar, the navigation bar and a notch, as
     * fitsSystemWindows did, with one difference: the tab bar's colour goes on under the
     * navigation bar instead of a strip of page colour. Only matters where Android draws the app
     * behind the bars (Android 15 and newer); elsewhere all insets are 0.
     */
    private fun fitInsets() {
        val root = findViewById<View>(R.id.root)
        val bar = findViewById<View>(R.id.tabBar)
        val barHeight = resources.getDimensionPixelSize(R.dimen.tab_bar_height)
        root.setOnApplyWindowInsetsListener { v, platform ->
            val insets = WindowInsetsCompat.toWindowInsetsCompat(platform, v)
            // Bars, notch and, when the app has to make room for it, the keyboard.
            @Suppress("DEPRECATION") val all = insets.systemWindowInsets
            // With the keyboard open the tab bar stays below it, so the whole page moves up.
            val underBar = if (insets.isVisible(WindowInsetsCompat.Type.ime())) 0 else all.bottom
            v.setPadding(all.left, all.top, all.right, all.bottom - underBar)
            bar.setPadding(0, bar.paddingTop, 0, underBar)
            if (bar.layoutParams.height != barHeight + underBar) {
                bar.layoutParams.height = barHeight + underBar
                bar.requestLayout()
            }
            WindowInsetsCompat.CONSUMED.toWindowInsets()!!
        }
    }

    /** The panel fills the visible part, but the first card peeks out below it. */
    private fun sizePanel(visible: Int) {
        val dp = resources.displayMetrics.density
        // below the panel: the buttons and the summary, sideways nothing
        val below = if (panel.id != R.id.panel) 0
        else 12 + 52 + 10 + 18 + (if (quickBar.visibility == View.VISIBLE) 18 + 8 + 48 else 0)
        val height = (visible - (below + 44) * dp).toInt().coerceAtLeast((if (below > 0) 200 * dp else 120 * dp).toInt())
        if (panel.layoutParams.height == height) return
        panel.post {
            panel.layoutParams.height = height
            panel.requestLayout()
        }
    }

    /** One card for everything that can be recorded continuously. */
    private fun buildCards() {
        val parent = findViewById<LinearLayout>(R.id.cards)
        parent.removeAllViews()
        fun change(option: Option?) {
            if (option == null) {
                updateSummary()
                restartFeed()
            } else settingChanged(option)
        }
        fun option(channel: String, title: String, unit: String, o: Option, on: String, rate: Option?) =
            SensorCard(this, parent, channel, title, unit, { o.get(this) != "Off" }, { o.set(this, if (it) on else "Off") }, rate) { change(o) }
        val list = SensorKind.allOnPhone(this).map { kind ->
            SensorCard(
                this, parent, kind.csvName, kind.title(), SensorKind.unitOf(kind.csvName),
                { kind.isEnabled(this) }, { kind.setEnabled(this, it) }, if (kind.continuous) kind.rate else null,
            ) { change(null) }
        }.toMutableList()
        list += option("location", "GPS", "", Settings.gps, "On", Settings.gpsInterval)
        list += option("microphone", "Microphone", "dBFS", Settings.microphone, "Loudness only", Settings.microphone)
        list += option("battery", "Battery, brightness, network", "", Settings.device, "On", null)
        list += option("wifi", "WiFi networks nearby", "", Settings.wifi, "On", null)
        list += option("bluetooth", "Bluetooth devices nearby", "", Settings.bluetooth, "On", null)
        for (card in list) parent.addView(card.view)
        cards = list
    }

    /** Bluetooth sensors are only known when they have been heard. */
    private fun addBleCards() {
        val known = cards.map { it.channel }.toSet()
        val parent = findViewById<LinearLayout>(R.id.cards)
        for (name in LiveHub.channels.keys.filter { it.startsWith("ble_") && it !in known }.sorted().take(MAX_BLE_CARDS)) {
            val card = SensorCard(this, parent, name, name.removePrefix("ble_").replace('_', ' '), "", null, {}, null) {}
            parent.addView(card.view)
            cards = cards + card
        }
    }

    private fun restartFeed() {
        idleFeed.stop()
        feeding = false
    }

    /** Live values before START: only while the Logger page is visible. */
    private fun updateFeed() {
        val wanted = (tab == 0 || subPage is PeersPage) && Status.state == Status.State.IDLE
        if (wanted == feeding) return
        feeding = wanted
        if (wanted) idleFeed.start(SensorKind.allOnPhone(this)) else idleFeed.stop()
    }

    /** Runs five times per second while the screen is visible. */
    private val refreshCards = object : Runnable {
        override fun run() {
            updateFeed()
            if (tab == 0 && Status.state == Status.State.RECORDING) addBleCards()
            if (tab == 0) for (card in cards) if (card.view.getLocalVisibleRect(visibleRect)) card.update()
            handler.postDelayed(this, 200)
        }
    }

    /** The buttons for notes and labels, made new for each recording. */
    private fun buildQuickBar() {
        val bar = findViewById<LinearLayout>(R.id.quickButtons)
        bar.removeAllViews()
        fun add(text: String, icon: Int, onClick: () -> Unit) {
            val b = Button(this, null, 0, R.style.SmallButton)
            b.text = text
            b.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            b.setOnClickListener { onClick() }
            val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
            params.marginEnd = (8 * resources.displayMetrics.density).toInt()
            bar.addView(b, params)
        }
        add("Note", R.drawable.ic_edit) {
            val now = SystemClock.elapsedRealtimeNanos()
            Ui.askText(this, "Note", "") { if (it.isNotEmpty()) RecordingService.marker?.write(now, it) }
        }
        for (label in presetLabels()) add(label, R.drawable.ic_marker) {
            RecordingService.marker?.write(SystemClock.elapsedRealtimeNanos(), label)
        }
    }

    private fun presetLabels() = Settings.presets.get(this).split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Writes the label into a tile and returns the text field for its value. */
    private fun tile(id: Int, label: String): TextView {
        val view = findViewById<View>(id)
        view.findViewById<TextView>(R.id.label).text = label
        return view.findViewById(R.id.value)
    }

    override fun onStart() {
        super.onStart()
        lifecycle.currentState = Lifecycle.State.STARTED
        PreviewFeed.onFrame = ::showPicture
        Peers.want(this, "screen", true)
    }

    override fun onStop() {
        PreviewFeed.onFrame = null
        if (!isChangingConfigurations && FileServer.isRunning) Thread { FileServer.stop() }.start()
        if (!isChangingConfigurations) Peers.want(this, "screen", false)
        lifecycle.currentState = Lifecycle.State.CREATED
        super.onStop()
    }

    override fun onDestroy() {
        recordingsTab.viewerClosed()
        lifecycle.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        updateSummary()
        plotKind?.let { livePlot.start(it) }
        buildCards()
        refresh.run()
        refreshCards.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(refreshCards)
        restartFeed()
        currentPage?.onHide()
        livePlot.stop()
        if (!isChangingConfigurations) countdownEndMs = 0L   // never start unseen; a rotation is fine
        super.onPause()
    }

    /** Kept while Android rebuilds the screen, e.g. after a rotation. */
    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putLong("countdown", countdownEndMs)
        state.putInt("tab", tab)
        state.putString("plot", plotKind?.csvName)
        when (val page = subPage) {
            settingsPage -> state.putString("settings", settingsPage.group ?: "")
            is SessionViewer -> {
                state.putString("viewer", page.sessionName)
                state.putFloat("viewer_s", page.seconds)
            }
            is PeersPage -> state.putBoolean("peers", true)
            is QrPage -> state.putBoolean("qr", true)
            else -> {}
        }
    }

    // ------------------------------------------------------------- buttons

    private fun onButton() {
        when (Status.state) {
            Status.State.RECORDING ->
                if (Settings.confirmStop.isOn(this)) {
                    AlertDialog.Builder(this)
                        .setMessage("Stop recording?")
                        .setPositiveButton("Stop") { _, _ -> tellService(RecordingService.ACTION_STOP) }
                        .setNegativeButton("Continue", null)
                        .show()
                } else tellService(RecordingService.ACTION_STOP)
            // Between two parts of a split recording: do not begin the next part.
            Status.State.SAVING -> tellService(RecordingService.ACTION_STOP)
            Status.State.IDLE -> {
                val needed = Settings.permissions(this).keys
                val missing = missingPermissions().filter { it in needed }
                val seconds = Settings.number(Settings.countdown.get(this))
                when {
                    missing.isNotEmpty() -> askFor(missing)
                    countdownEndMs != 0L -> countdownEndMs = 0L   // second press = cancel
                    seconds > 0 -> countdownEndMs = SystemClock.elapsedRealtime() + seconds * 1000L
                    else -> startRecording()
                }
                updateScreen()
            }
        }
    }

    private fun startRecording() {
        countdownEndMs = 0L
        if (!Settings.canRecord(this)) {
            Status.message = "Switch on the camera, GPS, the microphone or a sensor"
            return
        }
        SessionShare.cancel()   // the recording needs the storage more
        startForegroundService(Intent(this, RecordingService::class.java))
    }

    private fun tellService(action: String) {
        startService(Intent(this, RecordingService::class.java).setAction(action))
    }

    private fun togglePause() =
        tellService(if (Status.paused) RecordingService.ACTION_RESUME else RecordingService.ACTION_PAUSE)

    /** Choose a label for a marker. The time counts from the press of the button, not from the choice. */
    private fun chooseMarker() {
        val marker = RecordingService.marker ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val labels = presetLabels()
        val other = "Other text ..."
        val rows = labels.map { Row(it, icon = R.drawable.ic_marker) } + Row(other, icon = R.drawable.ic_edit)
        Ui.list(this, "Marker", rows) { i ->
            if (i < labels.size) marker.write(now, labels[i])
            else Ui.askText(this, "Marker", "") { if (it.isNotEmpty()) marker.write(now, it) }
        }.show()
    }

    /** Checkboxes for all sensors of this phone. A tap is stored at once and counts from the next START on. */
    private fun showSensorMenu() {
        if (Profiles.isLocked(this)) {
            Ui.message(this, "Locked by the profile in use. Leave it on the Profiles page.")
            return
        }
        val kinds = SensorKind.allOnPhone(this)
        val labels = kinds.map { Ui.twoLines(this, it.title(), it.details()) }.toTypedArray()
        val checked = kinds.map { it.isEnabled(this) }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Sensors to record (${kinds.size} found)")
            .setMultiChoiceItems(labels, checked) { _, i, on -> kinds[i].setEnabled(this, on) }
            .setPositiveButton("OK", null)
            .setOnDismissListener {
                updateSummary()
                restartFeed()
            }
            .show()
    }

    /** Camera picture or live plot of a sensor. */
    private fun chooseView() {
        val kinds = SensorKind.allOnPhone(this)
        val rows = listOf(Row("Camera", icon = R.drawable.ic_camera)) +
            kinds.map { Row(it.title(), SensorKind.unitOf(it.csvName), R.drawable.ic_plot) }
        Ui.list(this, "Show", rows) { i ->
            plotKind = kinds.getOrNull(i - 1)
            val kind = plotKind
            if (kind == null) livePlot.stop() else livePlot.start(kind)
            updateScreen()
        }.show()
    }

    private fun settingChanged(option: Option) {
        if (option === Settings.theme) {
            recreate()
            return
        }
        if (option in Settings.peerOptions) Peers.restart(this)
        Status.message = ""   // it may be about the old setting
        updateSummary()
        restartFeed()
        buildCards()
        if (option in Settings.cameraOptions) restartPreview()   // so that e.g. the zoom is visible at once
        if (option !in Settings.permissionOptions) return
        val needed = Settings.permissions(this).keys
        val missing = missingPermissions().filter { it in needed }
        if (missing.isNotEmpty()) askFor(missing)
    }

    private fun updateSummary() {
        summary = Settings.summary(this)
    }

    // ------------------------------------------------------ remote control

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeRemoteCommand(intent)
    }

    /** slgr://start, slgr://stop, slgr://pause, slgr://resume, slgr://mark?label=... */
    private fun takeRemoteCommand(intent: Intent?) {
        val link = intent?.data ?: return
        if (link.scheme == "slgr") remoteCommand = link
    }

    private fun runRemoteCommand() {
        val link = remoteCommand ?: return
        remoteCommand = null
        if (!Settings.remote.isOn(this)) {
            Status.message = "Remote control is switched off in the settings"
            return
        }
        val recording = Status.state == Status.State.RECORDING
        val idle = Status.state == Status.State.IDLE
        when (link.host) {
            "start" -> if (idle && countdownEndMs == 0L) onButton()
            // While saving, too: a split recording would go on with the next part.
            "stop" -> if (idle) countdownEndMs = 0L else tellService(RecordingService.ACTION_STOP)
            "pause" -> if (recording) tellService(RecordingService.ACTION_PAUSE)
            "resume" -> if (recording) tellService(RecordingService.ACTION_RESUME)
            "mark" -> if (recording && !Status.paused) RecordingService.marker?.write(
                SystemClock.elapsedRealtimeNanos(), link.getQueryParameter("label").orEmpty().ifBlank { "remote" }
            )
        }
    }

    /**
     * Called for every key before anything else in the app sees it. Returning true means
     * "handled", so VOLUME DOWN does not change the volume while recording.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val marker = RecordingService.marker
        if (marker == null || event.keyCode !in EventMarker.KEYS) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) marker.mark()
        return true
    }

    // --------------------------------------------------------- permissions

    private fun missingPermissions(): List<String> {
        val wanted = Settings.permissions(this).keys.toMutableList()
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        return wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun askFor(missing: List<String>) {
        // Android 12+ ignores a request for FINE unless COARSE is requested together with it.
        val list = if (Manifest.permission.ACCESS_FINE_LOCATION in missing)
            missing + Manifest.permission.ACCESS_COARSE_LOCATION else missing
        requestPermissions(list.toTypedArray(), REQUEST_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        if (results.isEmpty()) return   // dialog was interrupted, not answered
        if (code == REQUEST_FOR_BUTTON) {
            // After "Don't allow" twice Android refuses at once without asking: without this, the button
            // would do nothing. After the first "no" it still asks, so then the next tap is enough.
            val refused = permissions.filterIndexed { i, _ -> results[i] != PackageManager.PERMISSION_GRANTED }
            if (refused.any { !shouldShowRequestPermissionRationale(it) }) AlertDialog.Builder(this)
                .setMessage("SLGR may not use ${refused.map(::permissionName).distinct().joinToString(" and ")}. " +
                    "It can be allowed in Android's settings for SLGR.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        val missing = missingPermissions()
        val text = StringBuilder()
        for ((permission, reason) in Settings.permissions(this)) if (permission in missing) text.append("$reason\n\n")
        if (text.isEmpty()) {   // if only the notifications are missing: they are optional, so be quiet
            // Android hides the step sensors from a screen that was opened without this permission.
            if (Manifest.permission.ACTIVITY_RECOGNITION in permissions) recreate()
            askBatteryOnce()
            return
        }
        text.append("What you do not want can be switched off in SLGR's settings.\n\n")
        if (Build.VERSION.SDK_INT >= 33 && Manifest.permission.POST_NOTIFICATIONS in missing)
            text.append("Notifications (optional): shows that a recording is running.\n\n")
        AlertDialog.Builder(this)
            .setTitle("Permissions missing")
            .setMessage(text.toString().trim())
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("Not now", null)
            .setOnDismissListener { askBatteryOnce() }
            .show()
    }

    /** First launch only: ask Android not to put this app to sleep. */
    @SuppressLint("BatteryLife")   // a Play Store rule; fine for a personally installed app
    private fun askBatteryOnce() {
        val prefs = getSharedPreferences("slgr", MODE_PRIVATE)
        if (prefs.getBoolean("battery_asked", false)) return
        prefs.edit().putBoolean("battery_asked", true).apply()
        if (getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) return
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: ActivityNotFoundException) {
            Log.w("SLGR", "this phone has no battery optimization page", e)
        }
    }

    // ------------------------------------------------------------- preview

    private fun switchCamera() {
        CameraChoice.setFront(this, !CameraChoice.isFront(this))
        restartPreview()
        updateScreen()
    }

    private fun restartPreview() {
        idlePreview?.let { cameraProvider?.unbind(it) }   // updateScreen() starts it again
        idlePreview = null
        if (idlePreviewFailed) Status.message = ""
        idlePreviewFailed = false
    }

    /**
     * Shows the camera before START. Called repeatedly while idle; does nothing once the
     * preview runs. While recording, VideoRecorder delivers the pictures instead.
     */
    private fun keepIdlePreviewRunning() {
        if (idlePreviewFailed || !Settings.cameraOn(this) || tab != 0 || subPage != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val provider = cameraProvider
        if (provider == null) {
            if (cameraProviderRequested) return   // answer is still on its way
            cameraProviderRequested = true
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                try {
                    cameraProvider = future.get()
                } catch (e: Exception) {
                    previewFailed(e)
                }
            }, mainExecutor)
            return
        }
        val current = idlePreview
        if (current != null && provider.isBound(current)) return
        try {
            val picture = PreviewFeed.newUseCase()
            val camera = provider.bindToLifecycle(this, CameraChoice.selector(this), picture)
            CameraOptions.apply(camera, this, withTorch = false)
            idlePreview = picture
        } catch (e: Exception) {
            previewFailed(e)
        }
    }

    private fun previewFailed(e: Exception) {
        Log.e("SLGR", "preview failed", e)
        idlePreviewFailed = true
        Status.message = "No preview: ${e.message}"
    }

    /** Runs on the PreviewFeed thread. Turns the picture upright and hands it to the screen. */
    private fun showPicture(picture: Bitmap, rotation: Int) {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val screen = display.rotation * 90   // display.rotation counts quarter turns
        // The front camera looks the other way, so the screen rotation counts the other way too.
        val degrees = if (CameraChoice.isFront(this)) rotation + screen else rotation - screen
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        val upright = Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, matrix, true)
        runOnUiThread {
            lastPictureMs = SystemClock.elapsedRealtime()
            previewImage.setImageBitmap(upright)
            noPreviewText.visibility = View.GONE
        }
    }

    // -------------------------------------------------------------- screen

    /** Runs twice per second while the screen is visible. */
    private val refresh = object : Runnable {
        override fun run() {
            runRemoteCommand()
            updateScreen()
            handler.postDelayed(this, 500)
        }
    }

    private fun updateScreen() {
        val freeBytes = getExternalFilesDir(null)?.usableSpace ?: 0L
        val lowStorage = freeBytes < Status.WARN_FREE_BYTES
        val warning = if (lowStorage) "Low storage: less than 1 GB free" else ""
        val message = listOf(Status.message, warning).filter { it.isNotEmpty() }.joinToString("\n")
        setText(messageText, message)
        messageText.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        show(storageValue, Ui.withUnit(this, "%.1f".format(Locale.US, freeBytes / 1e9), "GB"), if (lowStorage) R.color.warning else R.color.text)

        updatePicture()
        updateButtons()
        updateRecordingDot()
        updateSummaryText()
        updateLive()
        updateBrightness()
        currentPage?.update()

        when (Status.state) {
            Status.State.IDLE -> {
                keepIdlePreviewRunning()
                val percent = SessionShare.percent
                val leftMs = countdownEndMs - SystemClock.elapsedRealtime()
                if (countdownEndMs != 0L && leftMs <= 0) startRecording()
                else if (countdownEndMs != 0L) showState("WAIT", R.color.neutral, R.color.chip_busy, "${(leftMs + 999) / 1000}", R.color.start)
                else if (percent >= 0) showState("FILE $percent %", R.color.neutral, R.color.chip_busy, "START", R.color.start)
                else showState("READY", R.color.neutral, R.color.chip_ready, "START", R.color.start)
                SessionShare.readyFile?.let {
                    SessionShare.readyFile = null
                    recordingsMenu.offer(it)
                }
                showIdleValues()
            }
            Status.State.SAVING -> showState("SAVING", R.color.neutral, R.color.chip_busy, "SAVING ...", R.color.neutral)
            Status.State.RECORDING -> {
                if (Status.paused) showState("PAUSED", R.color.neutral, R.color.chip_busy, "STOP", R.color.stop)
                else showState("REC", R.color.stop, android.R.color.white, "STOP", R.color.stop)
                showRecordingValues()
            }
        }
    }

    private fun updatePicture() {
        val showPlot = plotKind != null
        plot.visibility = if (showPlot) View.VISIBLE else View.GONE
        previewImage.visibility = if (showPlot) View.GONE else View.VISIBLE
        // No new picture for 2 s: show "No preview", not a frozen picture that looks alive.
        val noPicture = SystemClock.elapsedRealtime() - lastPictureMs > 2000
        if (noPicture) previewImage.setImageDrawable(null)
        // Black bars beside a picture of another shape, as in any camera app; none around the text.
        val behind = if (noPicture) Color.TRANSPARENT else Color.BLACK
        if ((previewImage.background as? ColorDrawable)?.color != behind) previewImage.setBackgroundColor(behind)
        setText(noPreviewText, when {
            !Settings.cameraOn(this) -> "Camera is off"
            Status.state == Status.State.RECORDING && Status.frames > 0 -> "Recording,\nbut no live picture"
            else -> "No preview"
        })
        noPreviewText.visibility = if (noPicture && !showPlot) View.VISIBLE else View.GONE
    }

    private fun updateButtons() {
        val idle = Status.state == Status.State.IDLE
        val recording = Status.state == Status.State.RECORDING
        val ready = idle && countdownEndMs == 0L
        enable(settingsButton, ready)
        enable(leftButton, ready || recording)
        enable(rightButton, ready || recording && !Status.paused)   // nothing to mark in a pause
        when {
            !recording -> label(leftButton, "Sensors", R.drawable.ic_sensors)
            Status.paused -> label(leftButton, "Resume", R.drawable.ic_resume)
            else -> label(leftButton, "Pause", R.drawable.ic_pause)
        }
        // Short, so it fits on small screens; the button also has a camera icon.
        if (recording) label(rightButton, "Marker", R.drawable.ic_marker)
        else label(rightButton, if (CameraChoice.isFront(this)) "Front" else "Rear", R.drawable.ic_camera)
        rightButton.contentDescription = if (recording) "Marker" else "Camera: " + rightButton.text   // for screen readers
        val useless = !recording && !CameraChoice.phoneHasFront(this)
        rightButton.visibility = if (useless) View.GONE else View.VISIBLE
    }

    private fun updateSummaryText() {
        val markers = "Markers ${RecordingService.marker?.count ?: 0}"
        setText(summaryText, when {
            Status.state == Status.State.IDLE -> summary
            Settings.cameraMode.get(this) == "Video" -> "$markers · Frames ${Status.frames}"
            Settings.cameraMode.get(this) == "Photos" -> "$markers · Photos ${Status.frames}"
            else -> markers
        })
    }

    /** Samples, files and the quick buttons: only while recording. */
    private fun updateLive() {
        val recording = Status.state == Status.State.RECORDING
        liveText.visibility = if (recording) View.VISIBLE else View.GONE
        val quick = if (recording && !Status.paused) View.VISIBLE else View.GONE
        if (quickBar.visibility != quick) {
            if (quick == View.VISIBLE) buildQuickBar()
            quickBar.visibility = quick
            sizePanel(scroll.height)
        }
        if (!recording) return
        val hours = Status.recordedNs(SystemClock.elapsedRealtimeNanos()) / 3600e9
        val perHour = if (hours > 0.003) " · ${Formatter.formatShortFileSize(this, (Status.bytes / hours).toLong())} per hour" else ""
        setText(liveText, "%,d samples · %s".format(Locale.US, Status.samples, Formatter.formatShortFileSize(this, Status.bytes)) + perHour)
    }

    private fun updateBrightness() {
        // Keep the screen on for an export (a sleeping phone would stop it), a countdown, or if the user wants it.
        val awake = if (Status.state == Status.State.RECORDING) Settings.keepAwake.get(this) else "Off"
        button.keepScreenOn = SessionShare.percent >= 0 || FileServer.isRunning || countdownEndMs != 0L || awake != "Off"
        val brightness = if (awake == "On, dimmed") 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (window.attributes.screenBrightness != brightness)
            window.attributes = window.attributes.apply { screenBrightness = brightness }
    }

    private fun enable(view: View, on: Boolean) {
        view.isEnabled = on
        view.alpha = if (on) 1f else 0.4f
    }

    private fun label(view: Button, text: String, icon: Int) {
        if (view.text == text) return   // nothing new
        view.text = text
        view.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
    }

    /** Setting a text costs a new layout, so only if it is new. */
    private fun setText(view: TextView, text: CharSequence) {
        if (view.text.toString() != text.toString()) view.text = text
    }

    private fun show(view: TextView, text: CharSequence, color: Int) {
        setText(view, text)
        view.setTextColor(getColor(color))
    }

    /** The chip at the top shows the state with a coloured dot; the big button what a tap does. */
    private fun showState(chip: String, chipColor: Int, dotColor: Int, buttonText: String, buttonColor: Int) {
        if (stateChip.text.toString() != "● $chip" || shownDot != dotColor) {
            val text = SpannableString("● $chip")
            text.setSpan(ForegroundColorSpan(getColor(dotColor)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            stateChip.text = text
            shownDot = dotColor
        }
        stateChip.backgroundTintList = ColorStateList.valueOf(getColor(chipColor))
        setText(button, buttonText)
        button.backgroundTintList = ColorStateList.valueOf(getColor(buttonColor))
    }

    private var shownDot = 0

    /** Before START: what the tiles will show, instead of dashes. */
    private fun showIdleValues() {
        show(timeValue, "00:00:00", R.color.text_dim)
        show(speedValue, "–", R.color.text_dim)
        val location = getSystemService(LocationManager::class.java)
        when {
            !Settings.gps.isOn(this) -> show(gpsValue, "Off", R.color.text_dim)
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                show(gpsValue, "No permission", R.color.warning)
            location?.isProviderEnabled(LocationManager.GPS_PROVIDER) == false -> show(gpsValue, "Switched off", R.color.warning)
            else -> show(gpsValue, "On", R.color.text_dim)
        }
        val accel = accelKind
        if (accel == null || !accel.isEnabled(this)) show(accelValue, "Off", R.color.text_dim)
        else show(accelValue, accel.rate.get(this), R.color.text_dim)
    }

    private val accelKind by lazy { SensorKind.allOnPhone(this).firstOrNull { it.csvName == "accel" } }

    private fun showRecordingValues() {
        val now = SystemClock.elapsedRealtimeNanos()
        val sec = Status.recordedNs(now) / 1_000_000_000L
        val fixAgeSec = (now - Status.gpsFixElapsedNs) / 1e9
        val hasFix = Status.gpsFixElapsedNs != 0L && fixAgeSec < 5 + Settings.number(Settings.gpsInterval.get(this))   // older = signal lost

        show(timeValue, "%02d:%02d:%02d".format(Locale.US, sec / 3600, sec / 60 % 60, sec % 60), R.color.text)

        if (hasFix && Status.gpsSpeedMps >= 0)
            show(speedValue, Ui.withUnit(this, "%.1f".format(Locale.US, Status.gpsSpeedMps * 3.6), "km/h"), R.color.text)
        else
            show(speedValue, "–", R.color.text_dim)

        when {
            !Status.gpsSelected -> show(gpsValue, "Off", R.color.text_dim)
            !Status.gpsEnabled -> show(gpsValue, "Switched off", R.color.warning)
            !hasFix -> show(gpsValue, "No fix", R.color.warning)
            Status.gpsAccuracyM < 0 -> show(gpsValue, "Fix", R.color.accent)
            else -> show(gpsValue, "Fix ±%.0f m".format(Locale.US, Status.gpsAccuracyM), R.color.accent)
        }

        when {
            !Status.accelEnabled -> show(accelValue, "Off", R.color.text_dim)
            Status.paused -> show(accelValue, "–", R.color.text_dim)
            else -> show(accelValue, Ui.withUnit(this, "%.0f".format(Locale.US, Status.accelHz), "Hz"), R.color.text)
        }
    }

    companion object {
        const val REQUEST_PERMISSIONS = 1
        /** Asked when a button needs it (QR code, Bluetooth search); then the button is tapped again. */
        const val REQUEST_FOR_BUTTON = 2

        private fun permissionName(permission: String) = when (permission) {
            Manifest.permission.CAMERA -> "the camera"
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION -> "the location"
            else -> "Bluetooth devices nearby"
        }
        private const val MAX_BLE_CARDS = 50
        private val TABS = listOf(R.id.loggerTab, R.id.recordingsTab, R.id.streamsTab, R.id.profilesTab)
        private val TAB_ICONS = listOf(R.drawable.ic_record, R.drawable.tab_icon_recordings, R.drawable.ic_stream, R.drawable.tab_icon_profiles)
        private val TAB_NAMES = listOf(R.string.tab_logger, R.string.tab_recordings, R.string.tab_streams, R.string.tab_profiles)
    }
}
