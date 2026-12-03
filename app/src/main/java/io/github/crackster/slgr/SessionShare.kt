package io.github.crackster.slgr

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Prepares recordings for sharing: as a zip, or one recording in another file format (Exporter).
 * The file lies in the cache folder and is replaced by the next one.
 */
object SessionShare {
    const val ZIP = "Zip (everything)"
    const val ZIP_DATA = "Zip without video, photos and sound"

    /** 0..100 while a file is being written, -1 otherwise. */
    @Volatile var percent = -1
        private set

    /** A finished file. MainActivity takes it and shows Android's share menu. */
    @Volatile var readyFile: File? = null

    @Volatile private var cancelled = false
    val MEDIA = setOf("mp4", "mkv", "webm", "jpg", "png", "webp", "heic", "aac", "m4a", "wav")

    private class Cancelled : IOException()

    /** All recordings, newest first. */
    fun sessions(context: Context): List<File> {
        val all = File(context.getExternalFilesDir(null), "sessions").listFiles { f -> f.isDirectory }
        return (all ?: emptyArray()).sortedByDescending { it.name }
    }

    fun size(session: File): Long = filesOf(session).sumOf { it.length() }

    /** How large the file will be at most, roughly. */
    fun neededBytes(sessions: List<File>, format: String): Long {
        val files = sessions.flatMap { filesOf(it) }
        return when (format) {
            ZIP -> files.sumOf { it.length() }
            ZIP_DATA -> files.filter { it.extension !in MEDIA }.sumOf { it.length() }
            // The temporary database and the file itself; JSON is the largest
            else -> 8 * sessions.flatMap { DataFile.tables(it) }.sumOf { it.length() } +
                (if (format == Exporter.ZIP_CSV) files.filter { it.extension in MEDIA }.sumOf { it.length() } else 0L)
        }
    }

    /** Main thread. Returns at once; the work is done on a separate thread. */
    fun start(context: Context, sessions: List<File>, format: String) {
        if (percent >= 0 || Status.state != Status.State.IDLE) return   // one at a time, never during a recording
        percent = 0
        cancelled = false
        readyFile = null
        val app = context.applicationContext
        Thread {
            try {
                deleteFiles(app, olderThanMs = 0)
                val dir = folder(app) ?: throw IOException("storage not available")
                dir.mkdirs()
                val name = if (sessions.size == 1) sessions[0].name else "slgr_${sessions.size}_recordings"
                val isZip = format == ZIP || format == ZIP_DATA
                val file = File(dir, name + if (isZip) ".zip" else Exporter.FORMATS.getValue(format))
                if (isZip) zip(sessions, file, withMedia = format == ZIP) else export(app, sessions[0], format, file)
                if (cancelled) throw Cancelled()
                readyFile = file
            } catch (e: Cancelled) {
                deleteFiles(app, olderThanMs = 0)
            } catch (e: Exception) {
                Log.e("SLGR", "cannot export", e)
                Status.message = "Could not prepare the recording: ${e.message}"
                deleteFiles(app, olderThanMs = 0)
            } catch (e: OutOfMemoryError) {
                Status.message = "Not enough memory, choose a longer step in Settings > Export"
                deleteFiles(app, olderThanMs = 0)
            }
            percent = -1
        }.start()
    }

    fun cancel() {
        cancelled = true
        readyFile = null
    }

    fun deleteFiles(context: Context, olderThanMs: Long) {
        val limit = System.currentTimeMillis() - olderThanMs
        folder(context)?.listFiles()?.filter { it.lastModified() <= limit }?.forEach { it.delete() }
    }

    private fun folder(context: Context): File? = context.externalCacheDir?.let { File(it, "shared") }

    private fun filesOf(session: File): List<File> = session.walkTopDown().filter { it.isFile }.toList()

    private fun export(context: Context, session: File, format: String, file: File) {
        val total = DataFile.tables(session).sumOf { it.length() }.coerceAtLeast(1)
        var done = 0L
        Exporter(context, session) { bytes ->
            if (cancelled) throw Cancelled()
            done += bytes
            percent = (done * 100 / total).toInt().coerceAtMost(99)
        }.write(format, file)
    }

    private fun zip(sessions: List<File>, zip: File, withMedia: Boolean) {
        val files = sessions.flatMap { s -> filesOf(s).map { it to s } }.filter { (f, _) -> withMedia || f.extension !in MEDIA }
        val total = files.sumOf { (f, _) -> f.length() }.coerceAtLeast(1)
        var done = 0L
        val buffer = ByteArray(256 * 1024)
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for ((file, session) in files) {
                // Video and photos are compressed already; trying again would only cost time.
                out.setLevel(if (file.extension in MEDIA) Deflater.NO_COMPRESSION else Deflater.BEST_SPEED)
                out.putNextEntry(ZipEntry("${session.name}/${file.relativeTo(session).invariantSeparatorsPath}"))
                file.inputStream().use { input ->
                    while (true) {
                        if (cancelled) throw Cancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        percent = (done * 100 / total).toInt()
                    }
                }
                out.closeEntry()
            }
        }
    }
}
