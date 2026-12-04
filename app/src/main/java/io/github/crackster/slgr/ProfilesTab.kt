package io.github.crackster.slgr

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.ImageView
import java.io.File
import java.io.IOException
import java.util.Locale

/** Settings, time server and profiles. [onSwitch] is called when a profile was chosen or left. */
class ProfilesTab(
    activity: Activity, private val openPage: (Page?) -> Unit, private val openSettings: () -> Unit, private val onSwitch: () -> Unit,
) : Page(activity) {
    private var asking = false   // a time server

    /**
     * The profile text while the user chooses where to save it. A file, not a field: Android may
     * build the screen again meanwhile (rotation) or even end the app, and then a field is empty.
     */
    private val toSave get() = File(activity.cacheDir, "profile_to_save.json")

    override fun fill() {
        title("Profiles & settings")
        heading("Settings")
        row(Row("All settings", "Camera, location, sound, formats, export, appearance", R.drawable.ic_settings)) {
            if (!locked()) openSettings()
        }
        heading("Profile")
        if (Profiles.isLocked(activity)) {
            row(Row(Profiles.name(activity), "In use: the settings are locked. Tap to leave it and get your own settings back.", R.drawable.ic_settings, marked = true)) { leave() }
        } else {
            text("A profile has all settings, sensors, rules and streams of an experiment, to use them on other phones.")
            row(Row("Use a profile from a file", "", R.drawable.ic_recordings)) { if (!busy()) pick(Intent.ACTION_OPEN_DOCUMENT, REQUEST_OPEN) }
            row(Row("Use a profile from a QR code", "", R.drawable.ic_camera)) { if (!busy()) scan() }
        }
        row(Row("Save the settings as a profile", "As a file", R.drawable.ic_share)) {
            export { text ->
                try {
                    toSave.writeText(text)
                    pick(Intent.ACTION_CREATE_DOCUMENT, REQUEST_SAVE)
                } catch (e: IOException) {
                    Ui.message(activity, "Not saved: ${e.message}")
                }
            }
        }
        row(Row("Show the settings as a QR code", "For another phone with SLGR", R.drawable.ic_qr)) { export(::showCode) }
        heading("Precise time")
        option(Settings.ntpServer)
        row(Row("Measure now", ntpText(), R.drawable.ic_timer)) { measure() }
        heading("Privacy")
        option(Settings.gpsCloak)
    }

    /** Not under a running recording. */
    private fun busy(): Boolean {
        if (Status.state == Status.State.IDLE) return false
        Ui.message(activity, "Not while recording.")
        return true
    }

    // ------------------------------------------------------------- profile

    private fun leave() {
        if (busy()) return
        AlertDialog.Builder(activity)
            .setMessage("Leave the profile \"${Profiles.name(activity)}\"? Your own settings come back.")
            .setPositiveButton("Leave") { _, _ ->
                if (busy()) return@setPositiveButton
                Profiles.leave(activity)
                onSwitch()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun export(onText: (String) -> Unit) {
        Ui.askText(activity, "Name of the profile", Profiles.name(activity), "e.g. Bumps 100 Hz") { name ->
            if (name.isEmpty()) return@askText
            val secrets = booleanArrayOf(false)
            AlertDialog.Builder(activity)
                .setTitle("Everybody who gets the profile can read it")
                .setMultiChoiceItems(arrayOf("With passwords, headers and keys"), secrets) { _, _, on -> secrets[0] = on }
                .setPositiveButton("OK") { _, _ -> onText(Profiles.export(activity, name, secrets[0])) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun showCode(text: String) {
        if (text.toByteArray().size > QrCode.MAX_LENGTH) {
            Ui.message(activity, "Too much for a QR code. Please save it as a file.")
            return
        }
        val image = ImageView(activity)
        image.setImageBitmap(QrCode.draw(text, (320 * dp).toInt()))
        image.adjustViewBounds = true
        AlertDialog.Builder(activity).setTitle("Scan it with SLGR on the other phone").setView(image).setPositiveButton("Close", null).show()
    }

    private fun pick(action: String, request: Int) {
        val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
        if (request == REQUEST_SAVE) intent.setType("application/json").putExtra(Intent.EXTRA_TITLE, "profile.slgr.json")
        else intent.setType("*/*")   // some phones do not know the type of a .json file
        try {
            @Suppress("DEPRECATION")   // the new way needs another library
            activity.startActivityForResult(intent, request)
        } catch (e: ActivityNotFoundException) {
            Ui.message(activity, "This phone has no file picker.")
        }
    }

    fun save(uri: Uri) {
        val error = try {
            val text = toSave.takeIf { it.exists() }?.readBytes()?.takeIf { it.isNotEmpty() }
                ?: throw IOException("the profile is gone, please save it again")
            (activity.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("cannot open the file")).use { it.write(text) }
            toSave.delete()
            null
        } catch (e: Exception) {   // whatever the other app does
            e.message ?: e.toString()
        }
        Ui.message(activity, if (error == null) "Saved." else "Not saved: $error")
    }

    /** No file was chosen: the text (perhaps with passwords) need not wait any longer. */
    fun cancelSave() {
        toSave.delete()
    }

    fun open(uri: Uri) {
        try {
            val bytes = (activity.contentResolver.openInputStream(uri) ?: throw IOException("cannot open the file")).use { input ->
                val buffer = ByteArray(MAX_FILE + 1)
                var n = 0
                while (n < buffer.size) {
                    val k = input.read(buffer, n, buffer.size - n)
                    if (k < 0) break
                    n += k
                }
                buffer.copyOf(n)
            }
            offer(bytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            Ui.message(activity, "Cannot read it: ${e.message}")
        }
    }

    fun scan() {
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.CAMERA), MainActivity.REQUEST_FOR_BUTTON)   // then tap again
            return
        }
        openPage(QrPage(activity) { text ->
            openPage(null)
            offer(text)
        })
    }

    /** Shows what is in it and asks. */
    private fun offer(text: String) {
        if (busy() || Profiles.isLocked(activity)) return
        val import = try {
            Profiles.read(text)
        } catch (e: IllegalArgumentException) {
            Ui.message(activity, "Cannot use it: ${e.message}")
            return
        }
        val missing = Profiles.missingSensors(activity, import)
        val note = if (missing.isEmpty()) "" else "\n\nNot in this phone: " + missing.joinToString(", ")
        AlertDialog.Builder(activity)
            .setTitle("Use the profile \"${import.name}\"?")
            .setMessage(import.description() + note + "\n\nYour own settings come back when you leave it.")
            .setPositiveButton("Use it") { _, _ ->
                if (busy()) return@setPositiveButton
                Profiles.use(activity, import)
                onSwitch()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------- time

    private fun ntpText(): String {
        if (asking) return "Asking ..."
        val ntp = NtpClock.load(activity) ?: return "Not measured since the phone was switched on"
        return "Phone clock is %+.1f ms wrong (±%.1f ms), %s".format(
            Locale.US, -ntp.getLong("phone_clock_error_ns") / 1e6, ntp.getLong("round_trip_ns") / 2e6, ntp.getString("server")
        )
    }

    private fun measure() {
        val server = Settings.ntpServer.get(activity).trim()
        if (server.isEmpty()) {
            Ui.message(activity, "First enter a time server, e.g. your router or pool.ntp.org.")
            return
        }
        if (asking) return
        asking = true
        refresh()
        val app = activity.applicationContext
        Thread {
            val error = try {
                NtpClock.save(app, NtpClock.measure(server))
                null
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            activity.runOnUiThread {
                asking = false
                if (activity.isDestroyed) return@runOnUiThread
                refresh()
                if (error != null) Ui.message(activity, "No time from $server: $error")
            }
        }.start()
    }

    companion object {
        const val REQUEST_SAVE = 3
        const val REQUEST_OPEN = 4
        private const val MAX_FILE = 200_000
    }
}
