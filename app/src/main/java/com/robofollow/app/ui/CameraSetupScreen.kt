package com.robofollow.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robofollow.app.camera.CameraConfig
import com.robofollow.app.camera.CameraConfigStore
import com.robofollow.app.camera.CameraEntry
import com.robofollow.app.camera.CameraInventory
import com.robofollow.app.camera.CameraSession
import com.robofollow.app.camera.CaptureStats
import com.robofollow.app.camera.FocusMode
import com.robofollow.app.camera.FrameStats
import com.robofollow.app.camera.coercedTo
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

@Composable
fun CameraSetupScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text("Camera Setup", style = MaterialTheme.typography.titleLarge)
        }
        if (granted) {
            CameraSetupContent()
        } else {
            Column(Modifier.padding(16.dp)) {
                Text("The camera permission is needed to show the camera.")
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant permission")
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.CameraSetupContent() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val store = remember { CameraConfigStore(context) }
    val session = remember { CameraSession(context) }
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            session.release()
        }
    }

    var config by remember { mutableStateOf(store.load()) }
    var cameras by remember { mutableStateOf<List<CameraEntry>>(emptyList()) }
    LaunchedEffect(Unit) { cameras = CameraInventory.load(context, session.provider()) }

    val openId by session.openCameraId.collectAsStateWithLifecycle()
    val frame by session.frameStats.collectAsStateWithLifecycle()
    val capture by session.captureStats.collectAsStateWithLifecycle()
    val error by session.error.collectAsStateWithLifecycle()

    val camera = cameras.firstOrNull { it.id == (config.cameraId ?: openId) }
    val effective = config.coercedTo(camera)
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
    }
    LaunchedEffect(effective) { session.apply(owner, previewView, effective) }

    val update: (CameraConfig) -> Unit = {
        config = it
        store.save(it)
    }

    Box(Modifier.fillMaxWidth().weight(0.45f).background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        StatsOverlay(effective, camera, frame, capture, error, Modifier.align(Alignment.TopStart))
    }
    CameraSettingsList(effective, camera, cameras, update, session::refocus, Modifier.weight(0.55f))
}

@Composable
private fun StatsOverlay(
    config: CameraConfig,
    camera: CameraEntry?,
    frame: FrameStats,
    capture: CaptureStats,
    error: String?,
    modifier: Modifier,
) {
    val zoom = capture.zoomRatio ?: config.zoomRatio
    val lines = listOf(
        buildString {
            append("Camera ${camera?.id ?: "…"}")
            config.physicalCameraId?.let { append(" · lens $it") }
            capture.activePhysicalId?.let { append(" · active lens $it") }
        },
        "Frame ${frame.width}×${frame.height} · %.1f fps · rotated ${frame.rotationDegrees}°"
            .format(frame.fps),
        "Focus ${formatFocus(capture.focusDistanceDiopters)}" +
            (capture.afState?.let { " ($it)" } ?: ""),
        "Exposure ${capture.exposureTimeNs?.let(::formatExposure) ?: "?"} · ISO ${capture.iso ?: "?"}",
        "f/${capture.aperture ?: "?"} · " +
            (capture.focalLengthMm?.let { "%.2f mm".format(it) } ?: "?") +
            " · zoom %.2f×".format(zoom),
        "Stabilisation: OIS ${onOff(capture.oisOn)} · EIS ${onOff(capture.videoStabilizationOn)}",
        "Brightness %.0f · Sharpness %.0f".format(frame.meanLuma, frame.sharpness),
    )
    Column(
        modifier
            .padding(6.dp)
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(6.dp),
    ) {
        lines.forEach {
            Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall)
        }
        error?.let {
            Text(it, color = Color(0xFFFF6B6B), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CameraSettingsList(
    config: CameraConfig,
    camera: CameraEntry?,
    cameras: List<CameraEntry>,
    onChange: (CameraConfig) -> Unit,
    onRefocus: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        if (camera == null) {
            Text("Loading cameras…", modifier = Modifier.padding(16.dp))
            return@Column
        }
        val lens = camera.lensFor(config.physicalCameraId)

        // --- Camera, lens, resolution (changing these reopens the camera) ---
        SettingHeader("Camera")
        SettingPicker(
            "Camera",
            camera.label,
            cameras.map { c -> c.label to { onChange(config.copy(cameraId = c.id, physicalCameraId = null)) } },
        )
        if (camera.physicalLenses.isNotEmpty()) {
            val auto = "Automatic (phone switches lenses)"
            SettingPicker(
                "Lens",
                if (config.physicalCameraId == null) auto else lens.label,
                listOf(auto to { onChange(config.copy(physicalCameraId = null)) }) +
                    camera.physicalLenses.map { l ->
                        l.label to { onChange(config.copy(physicalCameraId = l.id)) }
                    },
            )
            if (config.physicalCameraId == null) {
                InfoLine(
                    "On Automatic the phone can switch lenses by itself, which changes distance " +
                        "values. Pick one lens for tracking.",
                )
            }
        }
        SettingPicker(
            "Analysis resolution",
            sizeLabel(config.analysisWidth, config.analysisHeight),
            camera.yuvSizes.filter { it.width <= 4096 }.map { s ->
                sizeLabel(s.width, s.height) to {
                    onChange(config.copy(analysisWidth = s.width, analysisHeight = s.height))
                }
            },
        )
        InfoLine("Smaller frames are processed faster; larger ones detect tags farther away. 1280×720 is a good start.")

        // --- Zoom ---
        SettingHeader("Zoom")
        val zoomRange = camera.zoomRange
        SettingSlider(
            "Zoom",
            "%.2f×".format(config.zoomRatio),
            config.zoomRatio,
            zoomRange,
            { onChange(config.copy(zoomRatio = (it * 20).roundToInt() / 20f)) },
        )
        if (zoomRange.start < 1f && config.physicalCameraId == null) {
            InfoLine("Below 1× the phone switches to the ultra-wide lens.")
        }

        // --- Focus ---
        SettingHeader("Focus")
        val canAutofocus = lens.minFocusDistanceDiopters > 0f
        val canManualFocus = canAutofocus && camera.lens.supportsManualSensor
        if (!canAutofocus) {
            InfoLine("This lens has fixed focus.")
        } else {
            val modes = FocusMode.entries.filter { it != FocusMode.MANUAL || canManualFocus }
            SettingPicker(
                "Focus mode",
                config.focusMode.label,
                modes.map { m -> m.label to { onChange(config.copy(focusMode = m)) } },
            )
            if (!canManualFocus) {
                InfoLine("This camera doesn't offer manual focus control. Use \"Focus once, then lock\" instead.")
            }
        }
        if (config.focusMode == FocusMode.LOCK) {
            InfoLine(
                "Point the centre of the frame at something at your follow distance (e.g. the tag), " +
                    "then tap Refocus. The lens stays there until you refocus or change camera.",
            )
            OutlinedButton(onClick = onRefocus) { Text("Refocus now") }
        }
        if (config.focusMode == FocusMode.MANUAL) {
            val approx = if (lens.focusCalibration == "Calibrated") "" else " (approx.)"
            SettingSlider(
                "Focus distance",
                formatFocus(config.focusDistanceDiopters) + approx,
                config.focusDistanceDiopters,
                0f..lens.minFocusDistanceDiopters,
                { onChange(config.copy(focusDistanceDiopters = it)) },
            )
            InfoLine(
                "Left = far (∞), right = closest (${formatFocus(lens.minFocusDistanceDiopters)}). " +
                    "Focus distance accuracy: ${lens.focusCalibration.lowercase()}. " +
                    "Use the Sharpness number to find the sharpest setting. If the picture doesn't " +
                    "change, this phone ignores manual focus: use \"Focus once, then lock\".",
            )
        }

        // --- Exposure ---
        SettingHeader("Exposure")
        val exposureRange = camera.lens.exposureTimeRangeNs
        val isoRange = camera.lens.isoRange
        val canExpose = camera.lens.supportsManualSensor && exposureRange != null && isoRange != null
        SettingSwitch(
            "Manual exposure",
            config.manualExposure,
            { onChange(config.copy(manualExposure = it)) },
            enabled = canExpose,
            note = if (canExpose) {
                "Short exposures reduce motion blur while the robot moves"
            } else {
                "Not supported on this camera"
            },
        )
        if (config.manualExposure && exposureRange != null && isoRange != null) {
            val lo = log10(exposureRange.lower.toDouble()).toFloat()
            val hi = log10(min(exposureRange.upper, 100_000_000L).toDouble()).toFloat()
            SettingSlider(
                "Exposure time",
                formatExposure(config.exposureTimeNs),
                log10(config.exposureTimeNs.toDouble()).toFloat(),
                lo..hi,
                { onChange(config.copy(exposureTimeNs = 10.0.pow(it.toDouble()).toLong())) },
            )
            SettingSlider(
                "ISO",
                "${config.iso}",
                config.iso.toFloat(),
                isoRange.lower.toFloat()..isoRange.upper.toFloat(),
                { onChange(config.copy(iso = it.roundToInt())) },
            )
        } else {
            val r = camera.aeCompensationRange
            if (r.upper > r.lower) {
                SettingSlider(
                    "Exposure compensation",
                    "%+.1f EV".format(config.exposureCompensation * camera.aeCompensationStep),
                    config.exposureCompensation.toFloat(),
                    r.lower.toFloat()..r.upper.toFloat(),
                    { onChange(config.copy(exposureCompensation = it.roundToInt())) },
                    steps = (r.upper - r.lower - 1).coerceAtLeast(0),
                )
            }
        }

        // --- Aperture ---
        SettingHeader("Aperture")
        if (lens.apertures.size > 1) {
            SettingPicker(
                "Aperture",
                config.aperture?.let { "f/$it" } ?: "Default",
                listOf("Default" to { onChange(config.copy(aperture = null)) }) +
                    lens.apertures.map { a -> "f/$a" to { onChange(config.copy(aperture = a)) } },
            )
        } else {
            InfoLine("Fixed aperture" + (lens.apertures.firstOrNull()?.let { ": f/$it" } ?: ""))
        }

        // --- Stabilisation ---
        SettingHeader("Stabilisation")
        SettingSwitch(
            "Disable stabilisation (recommended)",
            config.stabilizationOff,
            { onChange(config.copy(stabilizationOff = it)) },
            note = "Stabilisation shifts the image, which throws off distance and angle values",
        )

        // --- Read-only details ---
        SettingHeader("Lens details")
        InfoLine("Hardware support level: ${camera.hardwareLevel}")
        InfoLine("Focal length: " + lens.focalLengthsMm.joinToString { "%.2f mm".format(it) })
        lens.horizontalFovDeg?.let {
            InfoLine("Field of view: %.1f° × %.1f°".format(it, lens.verticalFovDeg ?: 0f))
        }
        lens.activeSensorSizeMm?.let {
            InfoLine("Sensor: %.2f × %.2f mm".format(it.width, it.height))
        }
        lens.focalLengthPx(config.analysisWidth)?.let {
            InfoLine("Focal length at ${config.analysisWidth} px wide: ≈ %.0f px".format(it))
        }
        val k = lens.intrinsics
        InfoLine(
            if (k != null) {
                "Factory calibration: fx %.0f, fy %.0f, cx %.0f, cy %.0f (sensor pixels)"
                    .format(k[0], k[1], k[2], k[3])
            } else {
                "Factory calibration: not reported (use Camera Calibration)"
            },
        )
        lens.distortion?.let { d ->
            InfoLine("Lens distortion: " + d.joinToString { "%.4f".format(it) })
        }
        InfoLine(
            "Manual sensor control: ${yesNo(camera.lens.supportsManualSensor)} · " +
                "Optical stabilisation: ${yesNo(lens.hasOis)}",
        )

        OutlinedButton(
            onClick = {
                onChange(CameraConfig(cameraId = config.cameraId, physicalCameraId = config.physicalCameraId))
            },
            modifier = Modifier.padding(top = 12.dp),
        ) { Text("Reset other settings to defaults") }
        Spacer(Modifier.height(24.dp))
    }
}

private fun formatFocus(diopters: Float?): String = when {
    diopters == null -> "?"
    diopters <= 0.001f -> "∞"
    else -> "%.2f m".format(1f / diopters)
}

private fun formatExposure(ns: Long): String =
    if (ns >= 1_000_000L) "%.1f ms".format(ns / 1e6) else "%.0f µs".format(ns / 1e3)

private fun onOff(b: Boolean?) = when (b) {
    true -> "on"
    false -> "off"
    null -> "?"
}

private fun yesNo(b: Boolean) = if (b) "yes" else "no"

private fun sizeLabel(w: Int, h: Int): String {
    val r = w.toFloat() / h
    val ratio = when {
        abs(r - 16f / 9f) < 0.02f -> " (16:9)"
        abs(r - 4f / 3f) < 0.02f -> " (4:3)"
        abs(r - 1f) < 0.02f -> " (1:1)"
        else -> ""
    }
    return "$w×$h$ratio"
}
