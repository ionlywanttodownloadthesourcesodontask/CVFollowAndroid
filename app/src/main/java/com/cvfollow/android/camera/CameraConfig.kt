package com.cvfollow.android.camera

import android.content.Context
import androidx.core.content.edit

/**
 * Everything the user can choose about the camera. Saved on the phone and shared by every
 * screen that uses the camera (setup now; calibration, detection and follow mode later), so
 * they all see frames from the same lens, resolution and focus.
 */
data class CameraConfig(
    /** Camera2 id of the camera to open; null = the phone's default back camera. */
    val cameraId: String? = null,
    /** A specific lens behind a multi-lens camera; null = let the phone choose. */
    val physicalCameraId: String? = null,
    /** Size of the frames handed to analysis (detection, calibration), in sensor orientation. */
    val analysisWidth: Int = 1280,
    val analysisHeight: Int = 720,
    val zoomRatio: Float = 1f,
    val focusMode: FocusMode = FocusMode.AUTO,
    /** Lens focus distance in diopters (1 / metres). 0 = infinity. Used in [FocusMode.MANUAL]. */
    val focusDistanceDiopters: Float = 0f,
    /** Requested aperture (f-number); null = camera default. Most phones have only one. */
    val aperture: Float? = null,
    val manualExposure: Boolean = false,
    /** Exposure compensation index, used in auto exposure. */
    val exposureCompensation: Int = 0,
    /** Used when [manualExposure]. */
    val exposureTimeNs: Long = 8_000_000L,
    val iso: Int = 400,
    /** Optical and electronic stabilisation shift the image, which breaks distance maths. */
    val stabilizationOff: Boolean = true,
)

enum class FocusMode(val label: String) {
    /** The camera keeps refocusing; the lens moves, so distance values wobble slightly. */
    AUTO("Continuous autofocus"),

    /** Autofocus once on the centre, then hold the lens still. Works on any autofocus camera. */
    LOCK("Focus once, then lock"),

    /** Set the lens distance directly. Needs manual sensor control, and some phones ignore it. */
    MANUAL("Manual distance"),
}

/** Returns a copy with every value made valid for [camera] (clamped, or reset if unsupported). */
fun CameraConfig.coercedTo(camera: CameraEntry?): CameraConfig {
    if (camera == null) return this
    val lens = camera.lensFor(physicalCameraId)
    val physicalOk = physicalCameraId == null || camera.physicalLenses.any { it.id == physicalCameraId }
    val sizeOk = camera.yuvSizes.isEmpty() ||
        camera.yuvSizes.any { it.width == analysisWidth && it.height == analysisHeight }
    val fallbackSize = camera.yuvSizes.firstOrNull { it.width <= 1280 && it.height <= 720 }
        ?: camera.yuvSizes.lastOrNull()
    val zoom = camera.zoomRange
    val canAutofocus = lens.minFocusDistanceDiopters > 0f
    val canManualFocus = canAutofocus && camera.lens.supportsManualSensor
    val canExpose = camera.lens.supportsManualSensor
    val exposureRange = camera.lens.exposureTimeRangeNs
    val isoRange = camera.lens.isoRange

    return copy(
        physicalCameraId = if (physicalOk) physicalCameraId else null,
        analysisWidth = if (sizeOk) analysisWidth else fallbackSize?.width ?: analysisWidth,
        analysisHeight = if (sizeOk) analysisHeight else fallbackSize?.height ?: analysisHeight,
        zoomRatio = zoomRatio.coerceIn(zoom.start, zoom.endInclusive),
        focusMode = when {
            !canAutofocus -> FocusMode.AUTO
            focusMode == FocusMode.MANUAL && !canManualFocus -> FocusMode.LOCK
            else -> focusMode
        },
        focusDistanceDiopters = focusDistanceDiopters.coerceIn(0f, lens.minFocusDistanceDiopters),
        aperture = aperture?.takeIf { it in lens.apertures },
        manualExposure = manualExposure && canExpose && exposureRange != null && isoRange != null,
        exposureCompensation = exposureCompensation.coerceIn(
            camera.aeCompensationRange.lower, camera.aeCompensationRange.upper,
        ),
        exposureTimeNs = exposureRange?.let { exposureTimeNs.coerceIn(it.lower, it.upper) } ?: exposureTimeNs,
        iso = isoRange?.let { iso.coerceIn(it.lower, it.upper) } ?: iso,
    )
}

/** Stores [CameraConfig] in SharedPreferences. */
class CameraConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("camera_config", Context.MODE_PRIVATE)

    fun load(): CameraConfig {
        val d = CameraConfig()
        return CameraConfig(
            cameraId = prefs.getString(K_CAMERA, null),
            physicalCameraId = prefs.getString(K_PHYSICAL, null),
            analysisWidth = prefs.getInt(K_WIDTH, d.analysisWidth),
            analysisHeight = prefs.getInt(K_HEIGHT, d.analysisHeight),
            zoomRatio = prefs.getFloat(K_ZOOM, d.zoomRatio),
            focusMode = prefs.getString(K_FOCUS_MODE, null)
                ?.let { name -> FocusMode.entries.firstOrNull { it.name == name } }
                // Older versions stored only a manual-focus switch.
                ?: if (prefs.getBoolean(K_MANUAL_FOCUS, false)) FocusMode.MANUAL else d.focusMode,
            focusDistanceDiopters = prefs.getFloat(K_FOCUS, d.focusDistanceDiopters),
            aperture = prefs.getFloat(K_APERTURE, -1f).takeIf { it > 0f },
            manualExposure = prefs.getBoolean(K_MANUAL_EXPOSURE, d.manualExposure),
            exposureCompensation = prefs.getInt(K_EV, d.exposureCompensation),
            exposureTimeNs = prefs.getLong(K_EXPOSURE, d.exposureTimeNs),
            iso = prefs.getInt(K_ISO, d.iso),
            stabilizationOff = prefs.getBoolean(K_STAB_OFF, d.stabilizationOff),
        )
    }

    fun save(c: CameraConfig) = prefs.edit {
        putString(K_CAMERA, c.cameraId)
        putString(K_PHYSICAL, c.physicalCameraId)
        putInt(K_WIDTH, c.analysisWidth)
        putInt(K_HEIGHT, c.analysisHeight)
        putFloat(K_ZOOM, c.zoomRatio)
        putString(K_FOCUS_MODE, c.focusMode.name)
        remove(K_MANUAL_FOCUS)
        putFloat(K_FOCUS, c.focusDistanceDiopters)
        putFloat(K_APERTURE, c.aperture ?: -1f)
        putBoolean(K_MANUAL_EXPOSURE, c.manualExposure)
        putInt(K_EV, c.exposureCompensation)
        putLong(K_EXPOSURE, c.exposureTimeNs)
        putInt(K_ISO, c.iso)
        putBoolean(K_STAB_OFF, c.stabilizationOff)
    }

    private companion object {
        const val K_CAMERA = "camera_id"
        const val K_PHYSICAL = "physical_camera_id"
        const val K_WIDTH = "analysis_width"
        const val K_HEIGHT = "analysis_height"
        const val K_ZOOM = "zoom_ratio"
        const val K_MANUAL_FOCUS = "manual_focus" // legacy, read once for migration
        const val K_FOCUS_MODE = "focus_mode"
        const val K_FOCUS = "focus_diopters"
        const val K_APERTURE = "aperture"
        const val K_MANUAL_EXPOSURE = "manual_exposure"
        const val K_EV = "exposure_compensation"
        const val K_EXPOSURE = "exposure_time_ns"
        const val K_ISO = "iso"
        const val K_STAB_OFF = "stabilization_off"
    }
}
