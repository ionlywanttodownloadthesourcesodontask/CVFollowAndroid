package com.cvfollow.android.calibration

import android.content.Context
import androidx.core.content.edit
import com.cvfollow.android.camera.CameraConfig
import com.cvfollow.android.camera.CameraEntry
import com.cvfollow.android.vision.Intrinsics
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.tan

/** Where the camera values used for distance came from, best first. */
enum class IntrinsicsSource(val label: String) {
    CALIBRATED("your calibration"),
    FACTORY("phone's factory calibration"),
    FACTORY_NOMINAL("phone's nominal values (not a real calibration)"),
    ESTIMATED("estimated from lens specs"),
    GUESS("rough guess: no lens information"),
}

data class ResolvedIntrinsics(
    val intrinsics: Intrinsics,
    val source: IntrinsicsSource,
    val width: Int,
    val height: Int,
)

/** A calibration measured with the checkerboard, for one camera/lens/resolution/zoom. */
data class SavedCalibration(
    val width: Int,
    val height: Int,
    val intrinsics: Intrinsics,
    /** Average reprojection error in pixels; under ~0.5 is good. */
    val rmsError: Double,
    val timestampMs: Long,
)

/** Saves checkerboard calibrations in SharedPreferences, keyed by [key]. */
class CalibrationStore(context: Context) {
    private val prefs = context.getSharedPreferences("calibrations", Context.MODE_PRIVATE)

    /** Calibration only holds for this exact camera, lens, frame size and zoom. */
    fun key(cameraId: String, config: CameraConfig, width: Int, height: Int): String =
        "$cameraId|${config.physicalCameraId ?: "auto"}|${width}x$height|z${"%.2f".format(config.zoomRatio)}"

    fun load(key: String): SavedCalibration? {
        val v = prefs.getString(key, null)?.split(',')?.map { it.toDouble() } ?: return null
        if (v.size < 13) return null
        return SavedCalibration(
            width = v[0].toInt(),
            height = v[1].toInt(),
            intrinsics = Intrinsics(v[2], v[3], v[4], v[5], doubleArrayOf(v[6], v[7], v[8], v[9], v[10])),
            rmsError = v[11],
            timestampMs = v[12].toLong(),
        )
    }

    fun save(key: String, c: SavedCalibration) = prefs.edit {
        val k = c.intrinsics
        val values = listOf(
            c.width.toDouble(), c.height.toDouble(), k.fx, k.fy, k.cx, k.cy,
        ) + k.distortion.toList() + listOf(c.rmsError, c.timestampMs.toDouble())
        putString(key, values.joinToString(","))
    }

    fun delete(key: String) = prefs.edit { remove(key) }
}

object IntrinsicsResolver {

    /**
     * Best available camera model for frames of [width]×[height] from the camera [cameraId],
     * configured as [config]. [camera] is that camera's inventory entry (null if unknown).
     */
    fun resolve(
        store: CalibrationStore,
        cameraId: String?,
        config: CameraConfig,
        camera: CameraEntry?,
        width: Int,
        height: Int,
    ): ResolvedIntrinsics {
        if (cameraId != null) {
            store.load(store.key(cameraId, config, width, height))?.let {
                return ResolvedIntrinsics(it.intrinsics, IntrinsicsSource.CALIBRATED, width, height)
            }
        }

        val lens = camera?.lensFor(config.physicalCameraId)
        val active = lens?.activeArraySize
        if (lens != null && active != null) {
            val aw = active.width.toDouble()
            val ah = active.height.toDouble()

            // Factory calibration, if present and sane.
            val k = lens.intrinsics
            if (k != null && k[2] > 0 && k[2] < aw && k[3] > 0 && k[3] < ah) {
                val nominal = abs(k[2] - aw / 2) < 0.5 && abs(k[3] - ah / 2) < 0.5 && k[0] == k[1]
                // Android order is k1, k2, k3, p1, p2; OpenCV order is k1, k2, p1, p2, k3.
                val d = lens.distortion?.takeIf { it.size >= 5 }
                    ?.let { doubleArrayOf(it[0].toDouble(), it[1].toDouble(), it[3].toDouble(), it[4].toDouble(), it[2].toDouble()) }
                    ?: DoubleArray(5)
                val sensorSpace = Intrinsics(k[0].toDouble(), k[1].toDouble(), k[2].toDouble(), k[3].toDouble(), d)
                return ResolvedIntrinsics(
                    toFrame(sensorSpace, aw, ah, config.zoomRatio, width, height),
                    if (nominal) IntrinsicsSource.FACTORY_NOMINAL else IntrinsicsSource.FACTORY,
                    width,
                    height,
                )
            }

            // Focal length and sensor size from the lens specs.
            val f = lens.focalLengthsMm.firstOrNull()
            val sensor = lens.activeSensorSizeMm
            if (f != null && sensor != null) {
                val sensorSpace = Intrinsics(f / sensor.width * aw, f / sensor.height * ah, aw / 2, ah / 2)
                return ResolvedIntrinsics(
                    toFrame(sensorSpace, aw, ah, config.zoomRatio, width, height),
                    IntrinsicsSource.ESTIMATED,
                    width,
                    height,
                )
            }
        }

        return ResolvedIntrinsics(guess(width, height), IntrinsicsSource.GUESS, width, height)
    }

    /** A typical phone main camera: about 70° wide. */
    fun guess(width: Int, height: Int): Intrinsics {
        val f = width / 2.0 / tan(Math.toRadians(35.0))
        return Intrinsics(f, f, width / 2.0, height / 2.0)
    }

    /**
     * Converts intrinsics given in full-sensor pixels to an output frame. The camera crops the
     * sensor centrally (for zoom and for aspect ratio), then scales the crop to the frame size.
     */
    private fun toFrame(k: Intrinsics, aw: Double, ah: Double, zoom: Float, w: Int, h: Int): Intrinsics {
        val z = max(zoom.toDouble(), 1.0) // below 1× the phone switches lens; can't model that
        val zw = aw / z
        val zh = ah / z
        val frameAspect = w.toDouble() / h
        val (cropW, cropH) = if (frameAspect > zw / zh) zw to zw / frameAspect else zh * frameAspect to zh
        val cropX = (aw - cropW) / 2
        val cropY = (ah - cropH) / 2
        val s = w / cropW
        return Intrinsics(k.fx * s, k.fy * s, (k.cx - cropX) * s, (k.cy - cropY) * s, k.distortion)
    }
}
