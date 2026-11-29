package com.cvfollow.android.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
import android.hardware.camera2.CameraCharacteristics.LENS_FACING_EXTERNAL
import android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Range
import android.util.Size
import android.util.SizeF
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.lifecycle.ProcessCameraProvider
import kotlin.math.atan

/** Optical properties of one lens (a whole camera, or one physical lens behind it). */
data class LensInfo(
    val id: String,
    val isPhysical: Boolean,
    val focalLengthsMm: List<Float>,
    val apertures: List<Float>,
    /** Physical size of the active sensor area, in mm. */
    val activeSensorSizeMm: SizeF?,
    /** Active pixel area size, in pixels (what calibration values are expressed in). */
    val activeArraySize: Size?,
    val horizontalFovDeg: Float?,
    val verticalFovDeg: Float?,
    /** Closest focus in diopters (1/m). 0 means fixed focus. */
    val minFocusDistanceDiopters: Float,
    /** "Calibrated", "Approximate" or "Uncalibrated": how trustworthy focus distances are. */
    val focusCalibration: String,
    /** Factory calibration [fx, fy, cx, cy, skew] in active-array pixels, if the phone reports it. */
    val intrinsics: List<Float>?,
    /** Factory distortion coefficients [k1, k2, k3, p1, p2], if reported. */
    val distortion: List<Float>?,
    val supportsManualSensor: Boolean,
    val exposureTimeRangeNs: Range<Long>?,
    val isoRange: Range<Int>?,
    val hasOis: Boolean,
) {
    val label: String
        get() = buildString {
            append(if (isPhysical) "Lens $id" else "Camera $id")
            focalLengthsMm.firstOrNull()?.let { append(" · %.2f mm".format(it)) }
            horizontalFovDeg?.let { append(" · %.0f° wide".format(it)) }
        }

    /** Approximate focal length in pixels for frames [frameWidth] wide (assumes full sensor width). */
    fun focalLengthPx(frameWidth: Int): Float? {
        intrinsics?.let { k -> activeArraySize?.let { return k[0] * frameWidth / it.width } }
        val f = focalLengthsMm.firstOrNull() ?: return null
        val w = activeSensorSizeMm?.width ?: return null
        return f / w * frameWidth
    }
}

/** A camera the app can open, as CameraX sees it. */
data class CameraEntry(
    val id: String,
    val facing: String,
    val hardwareLevel: String,
    val isLogicalMultiCamera: Boolean,
    /** Properties of the camera as a whole (for a multi-lens camera, its default lens). */
    val lens: LensInfo,
    /** Individual lenses behind a multi-lens camera; empty for ordinary cameras. */
    val physicalLenses: List<LensInfo>,
    /** Frame sizes available for analysis, largest first. */
    val yuvSizes: List<Size>,
    val zoomRange: ClosedFloatingPointRange<Float>,
    val aeCompensationRange: Range<Int>,
    val aeCompensationStep: Float,
) {
    fun lensFor(physicalId: String?): LensInfo =
        physicalLenses.firstOrNull { it.id == physicalId } ?: lens

    val label: String
        get() = buildString {
            append("Camera $id · $facing")
            lens.horizontalFovDeg?.let { append(" · %.0f°".format(it)) }
            if (isLogicalMultiCamera) append(" · ${physicalLenses.size} lenses")
        }
}

@OptIn(ExperimentalCamera2Interop::class)
object CameraInventory {

    fun load(context: Context, provider: ProcessCameraProvider): List<CameraEntry> {
        val manager = context.getSystemService(CameraManager::class.java)
        return provider.availableCameraInfos
            .map { Camera2CameraInfo.from(it).cameraId }
            .distinct()
            .mapNotNull { id -> runCatching { describeCamera(manager, id) }.getOrNull() }
    }

    private fun describeCamera(manager: CameraManager, id: String): CameraEntry {
        val c = manager.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val isLogical =
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps
        val physical = if (isLogical) {
            c.physicalCameraIds.mapNotNull { pid ->
                runCatching { describeLens(pid, manager.getCameraCharacteristics(pid), true) }
                    .getOrNull()
            }
        } else {
            emptyList()
        }
        val yuvSizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.sortedByDescending { it.width.toLong() * it.height }
            ?: emptyList()
        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { it.lower..it.upper }
        } else {
            null
        } ?: (1f..(c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f))

        return CameraEntry(
            id = id,
            facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                LENS_FACING_BACK -> "back"
                LENS_FACING_FRONT -> "front"
                LENS_FACING_EXTERNAL -> "external"
                else -> "unknown"
            },
            hardwareLevel = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "External"
                else -> "Unknown"
            },
            isLogicalMultiCamera = isLogical,
            lens = describeLens(id, c, false),
            physicalLenses = physical,
            yuvSizes = yuvSizes,
            zoomRange = zoomRange,
            aeCompensationRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                ?: Range(0, 0),
            aeCompensationStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
                ?.toFloat() ?: 0f,
        )
    }

    private fun describeLens(id: String, c: CameraCharacteristics, isPhysical: Boolean): LensInfo {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()
            ?: emptyList()
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val activeRect = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val active = activeRect?.let { Size(it.width(), it.height()) }

        // The physical sensor size covers the whole pixel array; scale it down to the active area.
        val activeSensor = if (sensor != null && pixelArray != null && active != null) {
            SizeF(
                sensor.width * active.width / pixelArray.width,
                sensor.height * active.height / pixelArray.height,
            )
        } else {
            sensor
        }
        val f = focal.firstOrNull()
        fun fov(sizeMm: Float) = Math.toDegrees(2.0 * atan(sizeMm / (2.0 * f!!))).toFloat()

        return LensInfo(
            id = id,
            isPhysical = isPhysical,
            focalLengthsMm = focal,
            apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList()
                ?: emptyList(),
            activeSensorSizeMm = activeSensor,
            activeArraySize = active,
            horizontalFovDeg = if (f != null && activeSensor != null) fov(activeSensor.width) else null,
            verticalFovDeg = if (f != null && activeSensor != null) fov(activeSensor.height) else null,
            minFocusDistanceDiopters =
                c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            focusCalibration = when (c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) {
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "Calibrated"
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "Approximate"
                else -> "Uncalibrated"
            },
            intrinsics = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.toList()
                ?.takeIf { it.size >= 4 && it[0] > 0f },
            distortion = c.get(CameraCharacteristics.LENS_DISTORTION)?.toList(),
            supportsManualSensor =
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps,
            exposureTimeRangeNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
            isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
            hasOis = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.any { it == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON } ?: false,
        )
    }
}
