package io.github.crackster.slgr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors

/** Looks for a QR code with the camera. [onText] is called once, on the main thread. */
class QrPage(activity: Activity, private val onText: (String) -> Unit) : Page(activity) {
    private val executor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var useCase: ImageAnalysis? = null
    private var asked = false
    private var lastPictureMs = 0L      // only touched on the executor thread
    @Volatile private var done = false
    private lateinit var picture: ImageView
    private lateinit var hint: TextView

    override fun fill() {
        title("Scan a QR code")
        hint = text("Hold the camera over the code.")
        picture = ImageView(activity).apply { adjustViewBounds = true }
        add(picture, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (asked) return
        asked = true
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                if (!done) bind(future.get())
            } catch (e: Exception) {
                Log.w("SLGR", "no camera", e)
                hint.text = "The camera does not work: ${e.message}"
            }
        }, activity.mainExecutor)
    }

    private fun bind(p: ProcessCameraProvider) {
        val resolution = ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val analysis = ImageAnalysis.Builder().setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        analysis.setAnalyzer(executor, ::analyze)
        val camera = if (p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        p.bindToLifecycle(activity as LifecycleOwner, camera, analysis)
        provider = p
        useCase = analysis
    }

    private fun analyze(image: ImageProxy) = image.use {
        if (done) return
        val plane = image.planes[0]   // brightness
        val bytes = ByteArray(plane.buffer.remaining())
        plane.buffer.get(bytes)
        val text = if (bytes.size >= plane.rowStride * (image.height - 1) + image.width) QrCode.read(
            bytes.copyOf(plane.rowStride * image.height), plane.rowStride, image.width, image.height
        ) else null
        if (text != null) {
            done = true
            activity.runOnUiThread { onText(text) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastPictureMs < 100) return
        lastPictureMs = now
        val rotation = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation * 90
        val matrix = Matrix().apply {
            postScale(0.5f, 0.5f)
            postRotate((image.imageInfo.rotationDegrees - rotation).toFloat())
        }
        val small = image.toBitmap().let { Bitmap.createBitmap(it, 0, 0, it.width, it.height, matrix, true) }
        activity.runOnUiThread { picture.setImageBitmap(small) }
    }

    override fun onHide() {
        done = true
        useCase?.let { provider?.unbind(it) }
        useCase = null
        executor.shutdown()
    }
}
