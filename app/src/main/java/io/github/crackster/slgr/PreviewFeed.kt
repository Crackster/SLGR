package io.github.crackster.slgr

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import java.util.concurrent.Executors

/**
 * The small live picture on the screen.
 *
 * Why not a normal preview Surface? That Surface disappears when the screen goes off, and
 * the camera would have to be reconfigured: a gap in the video. Instead the camera always
 * delivers small pictures here (CameraX "ImageAnalysis"), and if nobody is looking we
 * simply throw them away.
 */
object PreviewFeed {

    /** Set by MainActivity while it is visible: (picture, degrees to rotate it). */
    @Volatile var onFrame: ((Bitmap, Int) -> Unit)? = null

    private val executor = Executors.newSingleThreadExecutor()
    private const val MIN_INTERVAL_MS = 66L   // at most 15 pictures per second
    private var lastMs = 0L                   // only touched on the executor thread

    fun newUseCase(): ImageAnalysis {
        val resolution = ResolutionSelector.Builder()
            // 16:9 like the video, so the preview shows the same part of the scene
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .build()
        val useCase = ImageAnalysis.Builder()
            .setResolutionSelector(resolution)
            .setTargetRotation(Surface.ROTATION_0)   // MainActivity corrects for a rotated screen
            // If we are slow, skip pictures instead of slowing down the camera.
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        useCase.setAnalyzer(executor, ::analyze)
        return useCase
    }

    private fun analyze(image: ImageProxy) {
        // use {} closes the image at the end; the camera needs it back.
        image.use {
            val listener = onFrame ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - lastMs < MIN_INTERVAL_MS) return
            lastMs = now
            try {
                listener(image.toBitmap(), image.imageInfo.rotationDegrees)
            } catch (e: Exception) {
                Log.w("SLGR", "preview picture failed", e)   // must never stop a recording
            }
        }
    }
}
