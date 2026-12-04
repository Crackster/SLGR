package io.github.crackster.slgr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Does the recording. It is a "foreground service": a part of the app that Android
 * keeps running with the screen off, as long as it shows a notification.
 *
 * Threads:
 *   main       - start/stop/pause logic (never blocked by disk work)
 *   sensors    - sensor, GPS and WiFi callbacks; never waits for the disk
 *   writer     - sensor samples from the ring buffer to the files (inside SensorLogger)
 *   encoder    - video frames (inside VideoRecorder)
 *   microphone - sound (inside MicLogger)
 *   ble        - Bluetooth sensors (inside BleLogger)
 *   http push, mqtt, meshtastic - streams, if the user set some up (see Streams)
 *   ticker     - once per second: flush files, check rules, update Status; also what rules do
 */
class RecordingService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "io.github.crackster.slgr.STOP"
        const val ACTION_PAUSE = "io.github.crackster.slgr.PAUSE"
        const val ACTION_RESUME = "io.github.crackster.slgr.RESUME"
        private const val TAG = "SLGR"
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1
        private const val TICK_MS = 1000L

        /** Set while recording, so MainActivity can pass key presses on. */
        @Volatile var marker: EventMarker? = null
            private set
    }

    private lateinit var sensorThread: HandlerThread
    private lateinit var tickerThread: HandlerThread
    private lateinit var ticker: Handler
    private lateinit var wakeLock: PowerManager.WakeLock
    private var proximityLock: PowerManager.WakeLock? = null

    private lateinit var dir: File
    private val files = mutableListOf<DataFile>()   // all open tables
    private lateinit var sensors: SensorLogger
    private lateinit var gps: GpsLogger
    private lateinit var radio: RadioLogger
    private lateinit var device: DeviceLogger
    private lateinit var events: EventMarker
    private var ble: BleLogger? = null             // null = switched off
    private var streams: Streams? = null
    private var liveRules: LiveRules? = null
    private var video: VideoRecorder? = null       // null = switched off
    private var photos: PhotoLogger? = null
    private var mic: MicLogger? = null
    private var sqlite: LiveSqlite? = null         // null = not wanted
    private var excel = false                      // make session.xlsx at stop
    private var ntp: JSONObject? = null            // null = not measured
    private var rules = emptyList<Rule>()

    // If recordings are split, these belong to the whole ride:
    private var rideStartNs = 0L
    private var earlierPartsNs = 0L    // recorded time of the earlier parts
    private var firstFix: Location? = null

    private var startElapsedNs = 0L
    private var startUtcMs = 0L
    private var stopElapsedNs = 0L
    private var stopUtcMs = 0L
    private var lastAccelCount = 0L
    private var lastTickNs = 0L
    private var ticks = 0
    private var stopWanted = false

    // ---------------------------------------------------------------- start

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopWanted = true   // also while a split recording is being saved
                stopRecording("user")
            }
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            else -> if (Status.state == Status.State.IDLE) startRecording(nextPart = false)
        }
        if (Status.state == Status.State.IDLE) stopSelf(startId)   // e.g. a late tap on Stop: nothing to do
        // Do not restart automatically after a kill: Android forbids starting
        // the camera from the background, so it could not work anyway.
        return START_NOT_STICKY
    }

    private fun startRecording(nextPart: Boolean) {
        Status.reset()
        try {
            if (!nextPart) showForegroundNotification()   // the next part still has it
            Streams.status.clear()
            openSession()
        } catch (e: Exception) {
            Log.e(TAG, "cannot start", e)
            Status.message = "Cannot start recording: ${e.message}"
            Peers.want(this, "recording", false)   // the part before a split had switched it on
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (!nextPart) {
            rideStartNs = startElapsedNs
            earlierPartsNs = 0
            firstFix = null
            rules = Rules.load(this)
        }
        stopWanted = false
        Status.startElapsedNs = startElapsedNs
        Status.accelEnabled = sensors.accel?.enabled == true
        Status.gpsSelected = Settings.gps.isOn(this)
        Status.state = Status.State.RECORDING

        // Partial wake lock = CPU stays on although the screen is off.
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SLGR:recording")
        wakeLock.acquire()
        val proximity = PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK
        if (Settings.proximityLock.isOn(this) && power.isWakeLockLevelSupported(proximity))
            proximityLock = power.newWakeLock(proximity, "SLGR:proximity").apply { acquire() }

        tickerThread = HandlerThread("ticker").apply { start() }
        ticker = Handler(tickerThread.looper)
        streams = Streams(this, clock(), dir.name, rules, ::onCommand) { rule -> ticker.post { onMqttRule(rule) } }.also { it.start() }
        // Also in a pause: a rule like "light.value > 100: resume" must see the light while nothing is recorded.
        liveRules = LiveRules(rules) { rule, t -> ticker.post { act(rule, t) } }.also { if (!it.isEmpty) LiveHub.subscribe(it, whilePaused = true) }
        Peers.want(this, "recording", true)

        sensorThread = HandlerThread("sensors").apply { start() }
        val handler = Handler(sensorThread.looper)
        val refused = sensors.start(handler) + radio.start(handler) + (ble?.start() ?: emptyList())
        gps.start(sensorThread.looper)
        val noSound = mic?.start() == false
        if (refused.isNotEmpty() || noSound)
            Status.message = "Did not start: " + (refused + (if (noSound) listOf("microphone") else emptyList())).joinToString()
        video?.start(this)
        photos?.start(this)
        events.onMark = { t, label ->
            photos?.onMarker()
            LiveHub.publish(Sample("annotation", t, emptyList(), DoubleArray(0), label))
        }
        events.start()
        marker = events
        device.write()
        if (Settings.sounds.get(this) != "Off") beep()

        writeSessionJson(stopReason = null)   // so the clock mapping survives a crash

        lastTickNs = SystemClock.elapsedRealtimeNanos()
        lastAccelCount = 0
        ticks = 0
        ticker.postDelayed(::tick, TICK_MS)
    }

    /** Creates the session folder and files, and stores the clock mapping. */
    private fun openSession() {
        // Read both clocks as close together as possible.
        val before = SystemClock.elapsedRealtimeNanos()
        startUtcMs = System.currentTimeMillis()
        val after = SystemClock.elapsedRealtimeNanos()
        startElapsedNs = (before + after) / 2

        val base = getExternalFilesDir(null) ?: throw IllegalStateException("storage not available")
        if (base.usableSpace < Status.STOP_FREE_BYTES) throw IllegalStateException("less than 300 MB storage free")
        val name = "session_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startUtcMs))
        // Two starts in the same second (e.g. a split, or STOP and START at once) need two folders.
        dir = generateSequence(1) { it + 1 }.map { File(base, "sessions/" + if (it == 1) name else "${name}_$it") }.first { !it.exists() }
        if (!dir.mkdirs()) throw IllegalStateException("cannot create $dir")
        files.clear()
        sqlite = null
        val eventsBefore = if (::events.isInitialized) events else null   // of the part before a split: already stopped
        try {
            openFiles()
        } catch (e: Exception) {
            // Half a start: close what is open, so no file stays open and no thread runs on, and
            // leave no empty recording behind. The folder was made just now, so it holds nothing else.
            for (f in files) f.close()
            files.clear()
            try {
                sqlite?.finish()
            } catch (again: Exception) {
                Log.w(TAG, "session.sqlite", again)
            }
            sqlite = null
            photos?.finish()
            photos = null
            video?.finish()   // its encoder thread runs from the start
            video = null
            mic = null
            if (::events.isInitialized && events !== eventsBefore) events.stop()   // its MediaSession
            dir.deleteRecursively()
            throw e
        }
    }

    private fun openFiles() {
        writeName()
        ntp = NtpClock.load(this)
        LiveHub.clear()
        // Not yet made: so a failure below cleans up only what belongs to this start.
        video = null
        photos = null
        mic = null
        sqlite = if (Settings.liveSqlite.isOn(this)) LiveSqlite(File(dir, "session.sqlite"), clock()) else null
        excel = Settings.dataFormat.get(this) == DataFile.EXCEL
        val gpsHeader = "t_ns,utc_ms,lat,lon,alt,speed_mps,bearing,acc_m"
        sensors = SensorLogger(this, newTable("imu", "t_ns,sensor_type,x,y,z"), ::newTable)
        gps = GpsLogger(
            this, newTable("gps", gpsHeader),
            if (Settings.otherLocation.isOn(this)) newTable("location_other", "$gpsHeader,provider") else null,
        )
        radio = RadioLogger(
            this,
            if (Settings.wifi.isOn(this)) newTable("wifi", "t_ns,bssid,ssid,rssi_dbm,frequency_mhz") else null,
            if (Settings.bluetooth.isOn(this)) newTable("bluetooth", "t_ns,address,name,rssi_dbm,data_hex") else null,
        )
        ble = if (Settings.ble.isOn(this)) BleLogger(this, newTable("ble", "t_ns,device,quantity,value,unit,rssi_dbm")) else null
        device = DeviceLogger(this, if (Settings.device.isOn(this)) newTable("device", "t_ns,name,value") else null)
        events = EventMarker(this, newTable("events", "t_ns,type"))
        val frames = newTable("frames", "frame_index,t_ns")
        when (Settings.cameraMode.get(this)) {
            "Video" -> video = VideoRecorder(this, dir, frames) { Status.message = it }
            "Photos" -> photos = PhotoLogger(this, dir, newTable("photos", "t_ns,file,rotation_degrees"))
        }
        if (Settings.microphoneOn(this)) mic = MicLogger(this, dir, newTable("loudness", "t_ns,first_sample,dbfs"))
    }

    private fun newTable(name: String, header: String): DataFile {
        val extension = DataFile.extensionOf(Settings.dataFormat.get(this))
        val copy = sqlite
        val columns = header.split(',')
        val onLine: ((String) -> Unit)? = if (copy == null) null else { text -> copy.add(name, columns, text) }
        return DataFile(File(dir, "$name.$extension"), header, onLine).also { files += it }
    }

    private fun clock(): SessionClock {
        val json = JSONObject()
            .put("start_elapsed_ns", startElapsedNs)
            .put("elapsed_to_utc_offset_ns", startUtcMs * 1_000_000L - startElapsedNs)
        ntp?.let { json.put("ntp", it) }
        return SessionClock.of(json)
    }

    private fun infoAsCsv() = Settings.infoFormat.get(this) == "CSV"

    /** The name of the recording can be changed later, so it is kept in a file of its own. */
    private fun writeName() {
        val template = Settings.name.get(this)
        if (template.isBlank()) return
        val date = Date(startUtcMs)
        val name = template
            .replace("{date}", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(date))
            .replace("{time}", SimpleDateFormat("HH-mm-ss", Locale.US).format(date))
            .replace("{phone}", Build.MODEL)
        Notes(name = name).save(dir, infoAsCsv())
    }

    private fun showForegroundNotification() {
        var types = 0
        if (Settings.cameraOn(this)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (Settings.locationOn(this)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (Settings.microphoneOn(this) && Build.VERSION.SDK_INT >= 30)
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (Streams.anyOn(this) || Settings.peers.isOn(this))
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        // Only sensors: there is no type of its own for that.
        if (types == 0 && Build.VERSION.SDK_INT >= 34) types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW)
        )
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), types)
    }

    private fun notification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val pause = if (Status.paused) action("Resume", ACTION_RESUME) else action("Pause", ACTION_PAUSE)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.stop))
            .setContentTitle(if (Status.paused) "SLGR is paused" else "SLGR is recording")
            .setContentText("Tap to open")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setWhen(System.currentTimeMillis() - rideNs() / 1_000_000)   // the clock counts from here
            .setShowWhen(!Status.paused)
            .setUsesChronometer(!Status.paused)
            .addAction(pause)
            .addAction(action("Stop", ACTION_STOP))
            .build()
    }

    /** Recorded time of all parts, without pauses. */
    private fun rideNs(): Long =
        if (Status.state != Status.State.RECORDING) 0
        else earlierPartsNs + Status.recordedNs(SystemClock.elapsedRealtimeNanos())

    /** A button on the notification. */
    private fun action(title: String, action: String): Notification.Action {
        val intent = Intent(this, RecordingService::class.java).setAction(action)
        val pending = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, title, pending).build()
    }

    // ---------------------------------------------------------------- pause

    /** Main thread. While paused everything keeps running, but nothing is written. */
    private fun setPaused(on: Boolean) {
        if (Status.state != Status.State.RECORDING || Status.paused == on) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (on) {
            Status.pauseStartNs = now
            Status.pauseEndNs = Long.MAX_VALUE
        } else {
            Status.pausedNs += now - Status.pauseStartNs
            Status.pauseEndNs = now
        }
        Status.paused = on
        events.writeState(now, if (on) "pause" else "resume")
        if (!on) video?.resume()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    // ------------------------------------------------------- once per second

    private fun tick() {
        for (f in files) f.flush()

        val now = SystemClock.elapsedRealtimeNanos()
        val accelCount = sensors.accel?.count ?: 0L   // ?. and ?: = use 0 if there is none
        Status.accelHz = (accelCount - lastAccelCount) * 1e9 / (now - lastTickNs)
        lastAccelCount = accelCount
        lastTickNs = now
        ticks++

        Status.frames = video?.frameCount ?: photos?.count ?: 0L
        Status.samples = sensors.channels.sumOf { it.count } + gps.fixCount + (ble?.counts?.values?.sum() ?: 0L)
        if (ticks % 5 == 1) Status.bytes = SessionShare.size(dir)
        Status.gpsEnabled = gps.isEnabled()
        gps.lastFix?.let { fix ->
            Status.gpsFixElapsedNs = fix.elapsedRealtimeNanos
            Status.gpsAccuracyM = if (fix.hasAccuracy()) fix.accuracy else -1f
            Status.gpsSpeedMps = if (fix.hasSpeed()) fix.speed else -1f
            if (firstFix == null) firstFix = fix
        }
        if (ticks % 10 == 0) if (Status.paused) device.checkPaused() else device.write()
        val beepEvery = when (Settings.sounds.get(this)) { "Every 10 s too" -> 10; "Every 60 s too" -> 60; else -> 0 }
        if (beepEvery > 0 && ticks % beepEvery == 0 && !Status.paused) beep()

        val mediaFailed = video?.writeFailed == true || photos?.writeFailed == true || mic?.writeFailed == true
        if (mediaFailed || files.any { it.failed }) {
            stopFromTicker("write_error", "Stopped: could not write to storage")
            return
        }
        if (dir.usableSpace < Status.STOP_FREE_BYTES) {
            stopFromTicker("low_storage", "Stopped: less than 300 MB storage free")
            return
        }
        val limitMin = Settings.number(Settings.autoStop.get(this))
        if (limitMin > 0 && now - rideStartNs >= limitMin * 60_000_000_000L) {
            stopFromTicker("auto_stop", "Stopped after $limitMin min, as set")
            return
        }
        val splitMin = Settings.number(Settings.split.get(this))
        if (splitMin > 0 && Status.recordedNs(now) >= splitMin * 60_000_000_000L) {
            stopFromTicker("split", "")
            return
        }
        if (checkRules(now)) return
        streams?.tick(ticks)
        ticker.postDelayed(::tick, TICK_MS)
    }

    /** start/stop logic belongs to the main thread, so hand the request over to it. */
    private fun stopFromTicker(reason: String, message: String) {
        Status.message = message
        mainExecutor.execute { stopRecording(reason) }
    }

    /** Returns true if a rule stops the recording. */
    private fun checkRules(now: Long): Boolean {
        val peak = sensors.takePeak()
        val loudness = mic?.takePeak()
        val fix = gps.lastFix?.takeIf { now - it.elapsedRealtimeNanos < 5_000_000_000L }   // older = signal lost
        val due = Rules.check(rules) { condition ->
            when (condition) {
                Rules.TIME -> rideNs() / 1e9
                Rules.SPEED_OVER, Rules.SPEED_UNDER -> if (fix != null && fix.hasSpeed()) fix.speed * 3.6 else null
                Rules.ACCELERATION -> if (sensors.accel?.enabled == true) peak else null
                Rules.LOUDNESS -> loudness
                Rules.BATTERY -> device.batteryPercent()
                Rules.FAR, Rules.NEAR -> firstFix?.let { fix?.distanceTo(it)?.toDouble() }
                else -> null
            }
        }
        for (rule in due) if (act(rule, now)) return true
        return false
    }

    /** Ticker thread: does what the rule says. Returns true if it stops the recording. */
    private fun act(rule: Rule, t: Long): Boolean {
        if (Status.state != Status.State.RECORDING) return true
        var stop = false
        for (action in rule.actions) when (action) {
            Rules.MARK -> if (!Status.paused) events.write(t, rule.label)
            Rules.PAUSE -> mainExecutor.execute { setPaused(true) }
            Rules.RESUME -> mainExecutor.execute { setPaused(false) }
            Rules.ALERT -> {
                beep()
                events.vibrate(500)
            }
            Rules.STOP -> stop = true
        }
        streams?.publishRule(rule, t)
        if (stop) stopFromTicker("rule", "Stopped by rule: if ${rule.what}")
        return stop
    }

    private fun onMqttRule(rule: Rule) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (rule.ready(now)) act(rule, now)
    }

    /** From the user's MQTT broker, if allowed in the settings. Any thread. */
    private fun onCommand(name: String, text: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        when (name) {
            "mark" -> ticker.post { if (!Status.paused) events.write(now, text.ifBlank { "remote" }) }
            "pause" -> mainExecutor.execute { setPaused(true) }
            "resume" -> mainExecutor.execute { setPaused(false) }
            "stop" -> {
                mainExecutor.execute { stopWanted = true }   // also ends a recording that is split
                stopFromTicker("mqtt", "Stopped by an MQTT command")
            }
        }
    }

    private fun beep() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 200)
            Handler(mainLooper).postDelayed({ tone.release() }, 400)
        } catch (e: RuntimeException) {
            Log.w(TAG, "no beep", e)   // must never stop a recording
        }
    }

    // ----------------------------------------------------------------- stop

    private fun stopRecording(reason: String) {
        if (Status.state != Status.State.RECORDING) return
        stopElapsedNs = SystemClock.elapsedRealtimeNanos()
        earlierPartsNs += Status.recordedNs(stopElapsedNs)
        if (Status.paused) {   // count the last pause and close it in events.csv, but stay paused
            events.writeState(stopElapsedNs, "resume")
            Status.pausedNs += stopElapsedNs - Status.pauseStartNs
        }
        Status.state = Status.State.SAVING
        stopUtcMs = System.currentTimeMillis()
        liveRules?.let { LiveHub.unsubscribe(it) }
        sensors.stop()
        gps.stop()
        radio.stop()
        video?.stopCamera()
        photos?.stopCamera()
        marker = null
        events.stop()
        if (Settings.sounds.get(this) != "Off") beep()

        // Closing files may take a moment, so do it on a separate thread.
        Thread {
            mic?.stop()
            ble?.stop()
            video?.finish()
            photos?.finish()
            ticker.removeCallbacksAndMessages(null)
            tickerThread.quitSafely()
            tickerThread.join()
            sensorThread.quitSafely()
            sensorThread.join()
            sensors.finish()
            streams?.stop()
            for (f in files) f.close()
            sqlite?.finish()
            writeSessionJson(reason)
            if (excel) {
                val folder = dir
                // The next part of a split must not wait; it keeps the service (and so this thread) alive.
                if (reason == "split") Thread { writeExcel(folder, showProgress = false) }.start()
                else writeExcel(folder, showProgress = true)
            }
            mainExecutor.execute { shutDown(reason) }
        }.start()
    }

    /** session.xlsx from the finished CSV files, one sheet per table. A failure only costs this file. */
    private fun writeExcel(folder: File, showProgress: Boolean) {
        val target = File(folder, "session.xlsx")
        val part = File(folder, "session.xlsx.part")
        val total = DataFile.tables(folder).sumOf { it.length() }.coerceAtLeast(1L)
        val before = Status.message
        var read = 0L
        var shown = -1L
        try {
            Exporter(this, folder) { bytes ->
                read += bytes
                val percent = read * 100 / total
                if (showProgress && percent != shown) {
                    shown = percent
                    Status.message = "Writing session.xlsx: $percent %"
                }
            }.write(Exporter.EXCEL, part)
            if (!part.renameTo(target)) throw java.io.IOException("cannot rename ${part.name}")
            if (showProgress) Status.message = before
        } catch (e: Exception) {
            Log.e(TAG, "session.xlsx", e)
            part.delete()
            Status.message = "Could not write session.xlsx: ${e.message}"
        }
    }

    private fun shutDown(reason: String) {
        if (wakeLock.isHeld) wakeLock.release()
        proximityLock?.let { if (it.isHeld) it.release() }
        proximityLock = null
        Status.state = Status.State.IDLE
        if (reason == "split" && !stopWanted) {
            // Stay in the foreground: from the background Android would refuse the camera.
            startRecording(nextPart = true)
            return
        }
        Peers.want(this, "recording", false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRecording("service_destroyed")   // does nothing if already stopped
        super.onDestroy()
    }

    // -------------------------------------------- session.json or session.csv

    /** Written at start (stopReason = null) and again, complete, at stop. */
    private fun writeSessionJson(stopReason: String?) {
        val json = JSONObject()
        json.put("session", dir.name)
        json.put("finished", stopReason != null)
        json.put("stop_reason", stopReason ?: "")
        json.put("app_version", BuildConfig.VERSION_NAME)
        json.put("device_manufacturer", Build.MANUFACTURER)
        json.put("device_model", Build.MODEL)
        json.put("android_version", Build.VERSION.RELEASE)
        json.put("android_sdk", Build.VERSION.SDK_INT)

        // utc_ns = t_ns + elapsed_to_utc_offset_ns
        json.put("start_elapsed_ns", startElapsedNs)
        json.put("start_utc_ms", startUtcMs)
        json.put("elapsed_to_utc_offset_ns", startUtcMs * 1_000_000L - startElapsedNs)
        if (stopReason != null) {
            json.put("stop_elapsed_ns", stopElapsedNs)
            json.put("stop_utc_ms", stopUtcMs)
            json.put("paused_ns", Status.pausedNs)
        }

        json.put("settings", Settings.toJson(this))
        json.put("rules", Rules.toJson(rules))

        val sensorsJson = JSONObject()
        for (ch in sensors.channels) {
            val s = JSONObject()
            s.put("hardware", ch.kind.sensor.name)
            s.put("available", ch.available)
            s.put("enabled", ch.enabled)
            s.put("requested_rate", ch.kind.rate.get(this))
            s.put("samples", ch.count)
            s.put("measured_rate_hz", ch.averageHz())
            s.put("clock_base", ch.clockBase)
            s.put("clock_offset_ns", ch.clockOffsetNs)
            sensorsJson.put(ch.kind.csvName, s)
        }
        json.put("sensors", sensorsJson)
        json.put("dropped_samples", sensors.dropped)
        ble?.let { json.put("ble", JSONObject(it.counts as Map<*, *>)) }
        ntp?.let { json.put("ntp", it) }
        json.put("gps_fixes", gps.fixCount)
        json.put("events", events.count)

        video?.let {
            val v = JSONObject()
            v.put("file", it.fileName)
            v.put("format", it.format.title)
            v.put("camera", it.cameraName)
            v.put("width", it.width)
            v.put("height", it.height)
            v.put("rotation_degrees", it.rotationDegrees)
            v.put("frames", it.frameCount)
            v.put("requested_fps", it.wantedFps)
            v.put("camera_fps", it.cameraFps)
            v.put("measured_fps", it.averageFps())
            v.put("camera_timestamp_source", it.timestampSource)
            v.put("clock_base", it.clock.base)
            v.put("clock_offset_ns", it.clock.offsetNs)
            json.put("video", v)
        }
        photos?.let {
            val p = JSONObject()
            p.put("camera", if (CameraChoice.isFront(this)) "front" else "rear")
            p.put("photos", it.count)
            p.put("interval_s", it.intervalS)
            p.put("skipped", it.skipped)
            p.put("clock_base", it.clock.base)
            p.put("clock_offset_ns", it.clock.offsetNs)
            json.put("photos", p)
        }
        mic?.let {
            val a = JSONObject()
            a.put("sample_rate", it.sampleRate)
            a.put("samples", it.samples)
            a.put("time_source", it.timeSource)
            json.put("audio", a)
        }

        try {
            InfoFile.write(dir, "session", json, infoAsCsv())
        } catch (e: java.io.IOException) {
            Log.e(TAG, "cannot write session info", e)
            Status.message = "Could not write the session file: ${e.message}"
        }
    }
}
