package nav.blind.ui

import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider

object UiPrefs {
    const val FILE = "nav_ui"
    const val WIDE = "wide_lens"
    const val SHOW_BOXES = "show_boxes"
}

/** 后置里焦距最短的一颗。没有就回落主摄。 */
@OptIn(ExperimentalCamera2Interop::class)
fun widestBackSelector(provider: ProcessCameraProvider, wide: Boolean): CameraSelector {
    if (!wide) return CameraSelector.DEFAULT_BACK_CAMERA
    return try {
        val backs = provider.availableCameraInfos.mapNotNull { info ->
            val cam = Camera2CameraInfo.from(info)
            val facing = cam.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) return@mapNotNull null
            val lengths = cam.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val shortest = lengths?.minOrNull() ?: return@mapNotNull null
            info to shortest
        }
        Log.i("WideCamera", "back focal ${backs.joinToString { it.second.toString() }}")
        backs.minByOrNull { it.second }?.first?.cameraSelector ?: CameraSelector.DEFAULT_BACK_CAMERA
    } catch (e: Exception) {
        Log.w("WideCamera", "wide lens fallback", e)
        CameraSelector.DEFAULT_BACK_CAMERA
    }
}
