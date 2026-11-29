package com.cvfollow.android.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import kotlin.math.atan

/**
 * Plain-text report of every camera the phone exposes, for troubleshooting. Besides the
 * official camera list it tries IDs 0-99 directly, because some phones (notably Samsung)
 * answer for camera IDs they don't list.
 */
object CameraReport {

    fun build(context: Context, cameraXIds: List<String>): String {
        val manager = context.getSystemService(CameraManager::class.java)
        val listed = manager.cameraIdList.toList()
        val hidden = (0..99).map { it.toString() }.filter { id ->
            id !in listed && runCatching { manager.getCameraCharacteristics(id) }.isSuccess
        }

        return buildString {
            appendLine("CV Follow Android camera report")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appendLine("Chip: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
            }
            appendLine("Camera2 list: ${listed.joinToString().ifEmpty { "(none)" }}")
            appendLine("CameraX can open: ${cameraXIds.joinToString().ifEmpty { "(none)" }}")
            appendLine("Unlisted IDs that answer: ${hidden.joinToString().ifEmpty { "(none)" }}")

            val described = mutableSetOf<String>()
            fun describe(id: String, note: String, indent: String = "") {
                if (!described.add(id)) {
                    appendLine("$indent[$id] (see above)")
                    return
                }
                val c = runCatching { manager.getCameraCharacteristics(id) }.getOrElse {
                    appendLine("$indent[$id] $note: error ${it.message}")
                    return
                }
                appendLine()
                appendLine("$indent[$id] $note")
                describeCharacteristics(c, indent + "  ")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    c.physicalCameraIds.forEach { pid -> describe(pid, "physical lens of $id", "$indent  ") }
                }
            }
            listed.forEach { describe(it, if (it in cameraXIds) "listed" else "listed, not usable by CameraX") }
            hidden.forEach { describe(it, "UNLISTED") }
        }
    }

    private fun StringBuilder.describeCharacteristics(c: CameraCharacteristics, p: String) {
        val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
            else -> "?"
        }
        val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level 3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "external"
            else -> "?"
        }
        appendLine("${p}facing $facing, hardware level $level")

        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.map(::capabilityName)
        appendLine("${p}capabilities: ${caps?.joinToString() ?: "?"}")

        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val fov = if (focal?.isNotEmpty() == true && sensor != null) {
            "%.0f°".format(Math.toDegrees(2.0 * atan(sensor.width / (2.0 * focal[0]))))
        } else {
            "?"
        }
        appendLine(
            "${p}focal ${focal?.joinToString { "%.2f".format(it) } ?: "?"} mm, " +
                "sensor ${sensor?.let { "%.2f×%.2f mm".format(it.width, it.height) } ?: "?"}, " +
                "${pixels?.let { "${it.width}×${it.height} px" } ?: "?"}, horizontal FOV $fov",
        )
        appendLine(
            "${p}apertures ${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString() ?: "?"}",
        )

        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        val focusCal = when (c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) {
            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approximate"
            else -> "uncalibrated"
        }
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.map(::afModeName)
        appendLine(
            "${p}min focus ${minFocus ?: "?"} diopters ($focusCal), AF modes: ${afModes?.joinToString() ?: "?"}",
        )

        val intrinsics = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        appendLine(
            "${p}factory calibration: " +
                (intrinsics?.takeIf { it.size >= 4 && it[0] > 0f }?.joinToString { "%.1f".format(it) } ?: "none"),
        )

        val yuv = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.maxByOrNull { it.width.toLong() * it.height }
        appendLine("${p}largest analysis frame: ${yuv?.let { "${it.width}×${it.height}" } ?: "none"}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                appendLine("${p}zoom ratio ${it.lower}–${it.upper}")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val physical = c.physicalCameraIds
            if (physical.isNotEmpty()) appendLine("${p}lenses behind it: ${physical.joinToString()}")
        }
    }

    private fun capabilityName(cap: Int) = when (cap) {
        0 -> "BACKWARD_COMPATIBLE"
        1 -> "MANUAL_SENSOR"
        2 -> "MANUAL_POST_PROCESSING"
        3 -> "RAW"
        4 -> "PRIVATE_REPROCESSING"
        5 -> "READ_SENSOR_SETTINGS"
        6 -> "BURST_CAPTURE"
        7 -> "YUV_REPROCESSING"
        8 -> "DEPTH_OUTPUT"
        9 -> "HIGH_SPEED_VIDEO"
        10 -> "MOTION_TRACKING"
        11 -> "LOGICAL_MULTI_CAMERA"
        12 -> "MONOCHROME"
        13 -> "SECURE_IMAGE_DATA"
        14 -> "SYSTEM_CAMERA"
        15 -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RESOLUTION"
        17 -> "REMOSAIC_REPROCESSING"
        18 -> "TEN_BIT"
        19 -> "STREAM_USE_CASE"
        20 -> "COLOR_SPACE_PROFILES"
        else -> "CAP_$cap"
    }

    private fun afModeName(mode: Int) = when (mode) {
        0 -> "off(manual)"
        1 -> "auto"
        2 -> "macro"
        3 -> "continuous-video"
        4 -> "continuous-picture"
        5 -> "edof"
        else -> "mode$mode"
    }
}
