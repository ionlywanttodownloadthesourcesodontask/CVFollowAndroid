package com.cvfollow.android.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.calibration.CalibrationStore
import com.cvfollow.android.calibration.IntrinsicsResolver
import com.cvfollow.android.vision.DetectorSettings
import com.cvfollow.android.vision.TagFamily
import com.cvfollow.android.vision.TagFrameResult
import com.cvfollow.android.vision.TagPipeline
import com.cvfollow.android.vision.bearing
import kotlin.math.min

/** Tag detection choices, saved on the phone. Follow mode will reuse them. */
data class TagSettings(
    val family: TagFamily = TagFamily.TAG36H11,
    /** Edge length of the black square, metres. */
    val tagSizeMeters: Double = 0.15,
    val decimate: Float = 2f,
)

class TagSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("tag_settings", Context.MODE_PRIVATE)

    fun load(): TagSettings {
        val d = TagSettings()
        return TagSettings(
            family = prefs.getString("family", null)
                ?.let { n -> TagFamily.entries.firstOrNull { it.name == n } } ?: d.family,
            tagSizeMeters = prefs.getFloat("size_m", d.tagSizeMeters.toFloat()).toDouble(),
            decimate = prefs.getFloat("decimate", d.decimate),
        )
    }

    fun save(s: TagSettings) = prefs.edit {
        putString("family", s.family.name)
        putFloat("size_m", s.tagSizeMeters.toFloat())
        putFloat("decimate", s.decimate)
    }
}

@Composable
fun TagDetectionScreen(onBack: () -> Unit) {
    CameraScreenFrame("Tag Detection", onBack) { TagDetectionContent() }
}

@Composable
private fun ColumnScope.TagDetectionContent() {
    val context = LocalContext.current
    val host = rememberCameraHost()
    val tagStore = remember { TagSettingsStore(context) }
    val calibrationStore = remember { CalibrationStore(context) }
    var settings by remember { mutableStateOf(tagStore.load()) }

    val pipeline = remember { TagPipeline() }
    DisposableEffect(host.session) {
        host.session.frameListener = { image ->
            val y = image.planes[0]
            if (y.pixelStride == 1) {
                pipeline.process(y.buffer, image.width, image.height, y.rowStride, image.imageInfo.rotationDegrees)
            }
        }
        onDispose {
            host.session.frameListener = null
            pipeline.close()
        }
    }

    // Keep the pipeline's settings and camera model in step with the UI.
    LaunchedEffect(settings) {
        pipeline.detectorSettings = DetectorSettings(family = settings.family, decimate = settings.decimate)
        pipeline.tagSizeMeters = settings.tagSizeMeters
    }
    LaunchedEffect(host.config, host.camera, host.openCameraId) {
        val config = host.config
        val camera = host.camera
        val id = host.openCameraId
        pipeline.intrinsicsProvider = { w, h ->
            IntrinsicsResolver.resolve(calibrationStore, id, config, camera, w, h).intrinsics
        }
    }

    val result by pipeline.result.collectAsStateWithLifecycle()
    val resolved = remember(host.config, host.camera, host.openCameraId, result.frameWidth, result.frameHeight) {
        if (result.frameWidth == 0) {
            null
        } else {
            IntrinsicsResolver.resolve(
                calibrationStore, host.openCameraId, host.config, host.camera, result.frameWidth, result.frameHeight,
            )
        }
    }

    // Landscape: camera preview on the left, readout and settings on the right.
    Row(Modifier.weight(1f).fillMaxWidth()) {
        Box(Modifier.fillMaxHeight().weight(0.58f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            TagOverlay(result, mirror = host.camera?.facing == "front", modifier = Modifier.matchParentSize())
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(6.dp),
            ) {
                val white = MaterialTheme.typography.bodySmall.copy(color = Color.White)
                Text(
                    "%.1f Hz · %.0f ms/frame · %d×%d".format(
                        result.rateHz, result.detectMs, result.frameWidth, result.frameHeight,
                    ),
                    style = white,
                )
                Text("${result.detections.size} tag(s)", style = white)
                result.error?.let { Text(it, style = white.copy(color = Color(0xFFFF6B6B))) }
            }
        }

        Column(
            Modifier
                .weight(0.42f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SettingHeader("Detected tags")
            if (result.detections.isEmpty()) {
                InfoLine("None in view.")
            }
            result.detections.sortedBy { it.id }.forEach { d ->
                val b = d.bearing(result.rotationDegrees)
                Text(
                    "ID ${d.id}: %.2f m · %s %.1f° · %s %.1f° · turned %.0f°".format(
                        d.distance,
                        if (b.horizontalDeg >= 0) "right" else "left", kotlin.math.abs(b.horizontalDeg),
                        if (b.verticalDeg >= 0) "up" else "down", kotlin.math.abs(b.verticalDeg),
                        b.tagYawDeg,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
                InfoLine(
                    "x %.2f  y %.2f  z %.2f m · margin %.0f · corrected bits %d · pose error %.1e".format(
                        d.tx, d.ty, d.tz, d.decisionMargin, d.hamming, d.poseError,
                    ),
                )
            }

            SettingHeader("Distance calculation")
            if (resolved != null) {
                val k = resolved.intrinsics
                InfoLine("Camera values from: ${resolved.source.label}")
                InfoLine(
                    "fx %.0f  fy %.0f  cx %.0f  cy %.0f px".format(k.fx, k.fy, k.cx, k.cy) +
                        if (k.distortion.any { it != 0.0 }) " · with lens distortion" else " · no distortion model",
                )
            } else {
                InfoLine("Waiting for frames…")
            }
            InfoLine("Camera, lens, resolution and focus come from Camera Setup.")

            SettingHeader("Tag settings")
            SettingPicker(
                "Tag family",
                settings.family.label,
                TagFamily.entries.map { f -> f.label to { settings = settings.copy(family = f).also(tagStore::save) } },
            )
            TagSizeField(settings.tagSizeMeters) { settings = settings.copy(tagSizeMeters = it).also(tagStore::save) }
            val decimateOptions = listOf(
                1f to "Full resolution (slowest, longest range)",
                1.5f to "1.5× smaller",
                2f to "2× smaller (default)",
                3f to "3× smaller",
                4f to "4× smaller (fastest, shortest range)",
            )
            SettingPicker(
                "Detection image size",
                decimateOptions.firstOrNull { it.first == settings.decimate }?.second ?: "${settings.decimate}×",
                decimateOptions.map { (v, label) ->
                    label to { settings = settings.copy(decimate = v).also(tagStore::save) }
                },
            )
            InfoLine("Distance and angle are always worked out from the full-resolution corners.")
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Text field for the tag size in centimetres. */
@Composable
private fun TagSizeField(sizeMeters: Double, onChange: (Double) -> Unit) {
    var text by remember { mutableStateOf("%.1f".format(sizeMeters * 100)) }
    val parsed = text.replace(',', '.').toDoubleOrNull()
    val valid = parsed != null && parsed in 0.5..500.0
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            it.replace(',', '.').toDoubleOrNull()?.takeIf { v -> v in 0.5..500.0 }?.let { v -> onChange(v / 100) }
        },
        label = { Text("Tag size (cm): edge of the black square") },
        isError = !valid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

/** Draws tag outlines and labels over the camera preview. */
@Composable
internal fun TagOverlay(result: TagFrameResult, mirror: Boolean, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        val fw = result.frameWidth.toFloat()
        val fh = result.frameHeight.toFloat()
        if (fw == 0f) return@Canvas
        val rot = ((result.rotationDegrees % 360) + 360) % 360
        val (dw, dh) = if (rot == 90 || rot == 270) fh to fw else fw to fh
        // PreviewView FIT_CENTER: scale the upright frame to fit, centred.
        val s = min(size.width / dw, size.height / dh)
        val ox = (size.width - dw * s) / 2
        val oy = (size.height - dh * s) / 2

        fun map(x: Float, y: Float): Offset {
            var (ux, uy) = when (rot) {
                90 -> (fh - y) to x
                180 -> (fw - x) to (fh - y)
                270 -> y to (fw - x)
                else -> x to y
            }
            if (mirror) ux = dw - ux
            return Offset(ox + ux * s, oy + uy * s)
        }

        result.detections.forEach { d ->
            val pts = (0 until 4).map { map(d.corners[2 * it], d.corners[2 * it + 1]) }
            val path = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                pts.drop(1).forEach { lineTo(it.x, it.y) }
                close()
            }
            drawPath(path, Color(0xFF00E676), style = Stroke(width = 4f))
            // Mark the tag's first edge so its orientation is visible.
            drawLine(Color(0xFFFF5252), pts[0], pts[1], strokeWidth = 6f)
            val c = map(d.centerX, d.centerY)
            drawText(
                measurer,
                "${d.id}  %.2f m".format(d.distance),
                topLeft = c,
                style = TextStyle(color = Color.White, fontSize = 14.sp, background = Color(0x99000000)),
            )
        }
    }
}
