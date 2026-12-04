package io.github.crackster.slgr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.heifwriter.HeifWriter
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What a photo is saved as. The camera always delivers a JPEG: that one is written as it is. The
 * others are made from it on the phone, which takes time (PNG about 1 to 3 s for 12 megapixels).
 */
class PhotoFormat(val title: String, val extension: String) {
    companion object {
        val JPEG = PhotoFormat("JPEG", "jpg")
        val PNG = PhotoFormat("PNG (lossless)", "png")
        val WEBP = PhotoFormat("WebP", "webp")
        val HEIC = PhotoFormat("HEIC", "heic")
        val ALL = listOf(JPEG, PNG, WEBP, HEIC)

        fun of(context: Context) = ALL.firstOrNull { it.title == Settings.photoFormat.get(context) } ?: JPEG
    }
}

/** Photos at a fixed interval (or at each marker) instead of a video: the photos folder and photos.csv. */
@OptIn(ExperimentalCamera2Interop::class)
class PhotoLogger(private val context: Context, dir: File, private val csv: DataFile) {
    @Volatile var count = 0L; private set
    @Volatile var writeFailed = false; private set
    /** Photos that were due while the one before was not finished yet: the phone is too slow for the interval. */
    @Volatile var skipped = 0L; private set
    val clock = ClockFixer()

    private val folder = File(dir, "photos").apply { mkdirs() }
    val intervalS = Settings.seconds(Settings.photoInterval.get(context))   // 0 = at markers
    private val intervalMs = Math.round(intervalS * 1000)
    private var nextAt = 0L   // uptime of the next photo; main thread only
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var provider: ProcessCameraProvider? = null
    private var capture: ImageCapture? = null
    private var screenPicture: ImageAnalysis? = null
    private var busy = false        // main thread only
    private var stopping = false    // main thread only
    private var failing = false     // main thread only
    @Volatile private var format = PhotoFormat.of(context)
    private val quality = when (Settings.videoQuality.get(context)) { "Low" -> 60; "High" -> 97; else -> 88 }

    /** Main thread. */
    fun start(owner: LifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!stopping) {
                try {
                    openCamera(owner, future.get())
                    if (intervalMs > 0) takeAndRepeat()
                } catch (e: Exception) {
                    Log.e("SLGR", "camera failed", e)
                    Status.message = "Camera failed, NO PHOTOS: ${e.message}"
                }
            }
        }, context.mainExecutor)
    }

    private fun openCamera(owner: LifecycleOwner, provider: ProcessCameraProvider) {
        this.provider = provider
        val selector = CameraChoice.selector(context)
        val info = Camera2CameraInfo.from(selector.filter(provider.availableCameraInfos).first())
        val wanted = Settings.videoSize.get(context)
        val size = when (wanted) {
            "Largest" -> ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
            "480p" -> closestTo(Size(640, 480))
            "720p" -> closestTo(Size(1280, 720))
            else -> closestTo(Size(1920, 1080))
        }
        val shape = if (wanted == "720p" || wanted == "1080p") AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val builder = ImageCapture.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder().setAspectRatioStrategy(shape).setResolutionStrategy(size).build()
            )
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            // A PNG keeps what it gets: give it the best JPEG the camera can make.
            .setJpegQuality(if (format === PhotoFormat.PNG) 100 else quality)
        CameraOptions.extend(Camera2Interop.Extender(builder), info, context)
        val use = builder.build()
        provider.unbindAll()
        val camera = provider.bindToLifecycle(owner, selector, use)
        capture = use
        try {
            val picture = PreviewFeed.newUseCase()
            provider.bindToLifecycle(owner, selector, picture)
            screenPicture = picture
        } catch (e: IllegalArgumentException) {
            Log.w("SLGR", "no preview while recording", e)
        }
        CameraOptions.apply(camera, context, withTorch = true)
    }

    private fun closestTo(size: Size) =
        ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)

    /** On a fixed schedule, so that the time a photo takes does not add up. */
    private fun takeAndRepeat() {
        if (stopping) return
        take()
        val now = SystemClock.uptimeMillis()
        nextAt = if (nextAt == 0L || nextAt + intervalMs < now) now + intervalMs else nextAt + intervalMs
        main.postAtTime(::takeAndRepeat, nextAt)
    }

    /** A marker was set. */
    fun onMarker() {
        if (intervalMs == 0L) main.post(::take)
    }

    /** Main thread. Skipped if the previous photo is not finished. */
    private fun take() {
        val camera = capture ?: return
        if (stopping || Status.paused) return
        if (busy) {
            skipped++
            return
        }
        busy = true
        camera.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                // Like a video frame, a photo carries the capture time set by the camera.
                val t = clock.toElapsed(image.imageInfo.timestamp)
                val rotation = image.imageInfo.rotationDegrees
                val jpeg = image.use {
                    val buffer = it.planes[0].buffer   // a JPEG has only one plane: the finished file
                    ByteArray(buffer.remaining()).also { bytes -> buffer.get(bytes) }
                }
                save(t, jpeg, rotation)   // the camera can take the next one meanwhile
                main.post {
                    busy = false
                    if (failing) Status.message = ""   // it works again
                    failing = false
                }
            }

            override fun onError(e: ImageCaptureException) {
                Log.w("SLGR", "photo failed", e)
                main.post {
                    busy = false
                    if (!stopping) {
                        failing = true
                        Status.message = "Photo failed: ${e.message}"
                    }
                }
            }
        })
    }

    private fun save(t: Long, jpeg: ByteArray, rotation: Int) {
        try {
            var file = File(folder, "$t.${format.extension}")
            var turn = rotation   // how far a viewer must still turn it
            if (format === PhotoFormat.JPEG) file.writeBytes(jpeg)   // the camera's file, rotation in its EXIF
            else try {
                turn = convert(jpeg, rotation, file)
            } catch (e: Exception) {
                Log.w("SLGR", "cannot write ${format.title}", e)
                Status.message = "Cannot write ${format.title} on this phone, photos are JPEG"
                format = PhotoFormat.JPEG
                file.delete()
                file = File(folder, "$t.jpg")
                file.writeBytes(jpeg)
            } catch (e: OutOfMemoryError) {   // a huge picture on a small phone
                Log.w("SLGR", "no memory for ${format.title}", e)
                file.delete()
                file = File(folder, "$t.jpg")
                file.writeBytes(jpeg)
            }
            csv.line("$t,photos/${file.name},$turn")
            count++
        } catch (e: IOException) {
            Log.e("SLGR", "cannot write photo", e)
            writeFailed = true
        }
    }

    /**
     * Writes the JPEG as [format]. PNG, WebP and HEIC files made here keep no orientation note, so
     * the picture itself is turned upright. Returns the turn that is left (0, or [rotation] if
     * there was no memory for a turned copy).
     */
    private fun convert(jpeg: ByteArray, rotation: Int, file: File): Int {
        var bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IOException("unreadable JPEG")
        var turn = rotation
        try {
            if (turn != 0) try {
                val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
                    Matrix().apply { postRotate(turn.toFloat()) }, true)
                bitmap.recycle()
                bitmap = upright
                turn = 0
            } catch (e: OutOfMemoryError) {
                Log.w("SLGR", "photo not turned", e)
            }
            if (format === PhotoFormat.HEIC) {
                HeifWriter.Builder(file.path, bitmap.width, bitmap.height, HeifWriter.INPUT_MODE_BITMAP)
                    .setQuality(quality)
                    .setMaxImages(1)
                    .build().use { writer ->
                        writer.start()
                        writer.addBitmap(bitmap)
                        writer.stop(10_000)
                    }
            } else {
                val (type, q) = if (format === PhotoFormat.PNG) Bitmap.CompressFormat.PNG to 100 else webp() to quality
                val written = file.outputStream().buffered().use { bitmap.compress(type, q, it) }
                if (!written) throw IOException("${format.title} not written")
            }
        } finally {
            bitmap.recycle()
        }
        return turn
    }

    @Suppress("DEPRECATION")   // before Android 11, WEBP with a quality below 100 is the lossy one
    private fun webp() = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

    /** Main thread. */
    fun stopCamera() {
        stopping = true
        capture?.let { provider?.unbind(it) }
        screenPicture?.let { provider?.unbind(it) }
    }

    /**
     * Background thread: waits for the last photo. Making a PNG or HEIC of a large photo can take
     * several seconds (HEIC up to 10 s in writer.stop), and its row in photos.csv comes after that.
     */
    fun finish() {
        executor.shutdown()
        executor.awaitTermination(30, TimeUnit.SECONDS)
    }
}
