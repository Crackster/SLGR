package io.github.crackster.slgr

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera

/** Camera settings that video and photos have in common. */
@OptIn(ExperimentalCamera2Interop::class)
object CameraOptions {

    /** Before opening: stabilization and focus. Camera2Interop passes them straight to the camera driver. */
    fun extend(interop: Camera2Interop.Extender<*>, info: Camera2CameraInfo, context: Context) {
        // Electronic stabilization shifts the image and optical stabilization moves the lens;
        // both would hide the motion that the accelerometer sees. So they are off by default.
        val stabilize = Settings.stabilization.isOn(context)
        interop.setCaptureRequestOption(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (stabilize) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        interop.setCaptureRequestOption(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (stabilize) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )
        val afModes = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return
        if (Settings.focus.get(context) == "Infinity" && CameraMetadata.CONTROL_AF_MODE_OFF in afModes) {
            interop.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            interop.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)   // 0 = infinity
        } else if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes) {
            interop.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }
    }

    /** On an open camera: zoom, torch and exposure. */
    fun apply(camera: Camera, context: Context, withTorch: Boolean) {
        val info = camera.cameraInfo
        val control = camera.cameraControl

        val zoomRange = info.zoomState.value
        if (zoomRange != null) {
            val wanted = Settings.zoom.get(context).removeSuffix("x").toFloat()
            control.setZoomRatio(wanted.coerceIn(zoomRange.minZoomRatio, zoomRange.maxZoomRatio))
        }
        if (withTorch && info.hasFlashUnit() && Settings.torch.isOn(context)) control.enableTorch(true)

        val exposure = info.exposureState
        val ev = Settings.exposure.get(context).removePrefix("+").toInt()
        if (exposure.isExposureCompensationSupported && ev != 0) {
            // The camera counts in small steps, e.g. 1/3 EV each.
            val index = Math.round(ev / exposure.exposureCompensationStep.toFloat())
            control.setExposureCompensationIndex(
                index.coerceIn(exposure.exposureCompensationRange.lower, exposure.exposureCompensationRange.upper)
            )
        }
    }
}
