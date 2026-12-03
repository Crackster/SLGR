package io.github.crackster.slgr

import android.content.Context
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector

/** Rear or front camera. The user's choice is stored permanently; rear at first. */
object CameraChoice {

    fun phoneHasFront(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)

    fun isFront(context: Context): Boolean =
        phoneHasFront(context) &&
            context.getSharedPreferences("slgr", Context.MODE_PRIVATE).getBoolean("camera_front", false)

    fun setFront(context: Context, front: Boolean) =
        context.getSharedPreferences("slgr", Context.MODE_PRIVATE).edit().putBoolean("camera_front", front).apply()

    fun selector(context: Context): CameraSelector =
        if (isFront(context)) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
}
