package com.cvfollow.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import com.cvfollow.android.calibration.CalibrationStore
import com.cvfollow.android.calibration.IntrinsicsResolver
import com.cvfollow.android.ml.ModelStatus
import com.cvfollow.android.vision.Torso
import com.cvfollow.android.ml.PoseFrameResult
import com.cvfollow.android.ml.PosePipeline
import com.cvfollow.android.vision.Coco
import com.cvfollow.android.vision.PersonId
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** YOLO11s-pose, 640×384 input (16:9 landscape frames fit with little padding), FP32 weights run as FP16 on the NPU. */
const val POSE_MODEL_ASSET = "yolo11s-pose_384x640_float32.tflite"

/** OSNet x1.0 (MSMT17) person re-identification, 128×256 crops → 512 appearance features. */
const val REID_MODEL_ASSET = "osnet_x1_0_msmt17_256x128_float32.tflite"

@Composable
fun PoseDetectionScreen(onBack: () -> Unit) {
    CameraScreenFrame("Pose Detection (test)", onBack) { PoseDetectionContent() }
}

@Composable
private fun ColumnScope.PoseDetectionContent() {
    val context = LocalContext.current
    val host = rememberCameraHost()
    var scoreThreshold by remember { mutableFloatStateOf(0.5f) }
    var keypointThreshold by remember { mutableFloatStateOf(0.5f) }
    var matchThreshold by remember { mutableFloatStateOf(0.65f) }
    var showSkeleton by remember { mutableStateOf(true) }
    var targetId by remember { mutableStateOf<Int?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var selectMessage by remember { mutableStateOf<String?>(null) }
    /** How far the person stands from the camera when they are selected; calibrates distance. */
    var calibrationDistance by remember { mutableFloatStateOf(1.5f) }
    var calibrationInfo by remember { mutableStateOf<String?>(null) }

    val pipeline = remember { PosePipeline(context.applicationContext, POSE_MODEL_ASSET, REID_MODEL_ASSET) }
    val calibrationStore = remember { CalibrationStore(context) }
    LaunchedEffect(host.config, host.camera, host.openCameraId) {
        val config = host.config
        val camera = host.camera
        val id = host.openCameraId
        pipeline.intrinsicsProvider = { w, h ->
            IntrinsicsResolver.resolve(calibrationStore, id, config, camera, w, h).intrinsics
        }
    }
    DisposableEffect(host.session) {
        host.session.frameListener = { image -> pipeline.process(image) }
        onDispose {
            host.session.frameListener = null
            pipeline.close()
        }
    }
    pipeline.scoreThreshold = scoreThreshold
    pipeline.gallerySettings = pipeline.gallerySettings.copy(matchThreshold = matchThreshold)

    val status by pipeline.status.collectAsStateWithLifecycle()
    val result by pipeline.result.collectAsStateWithLifecycle()
    val targetIndex = result.ids.indexOfFirst { it.id != null && it.id == targetId }

    Row(Modifier.weight(1f).fillMaxWidth()) {
        Box(Modifier.fillMaxHeight().weight(0.62f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            PoseOverlay(
                result, targetId, keypointThreshold, showSkeleton, selecting,
                mirror = host.camera?.facing == "front",
                onTapPerson = { tapped, index ->
                    val id = tapped.ids.getOrNull(index)?.id
                    val torso = tapped.people.getOrNull(index)?.let { Torso.lengthPx(it) }
                    when {
                        id == null -> selectMessage = "That person has no ID yet: wait a moment and tap again."
                        torso == null -> selectMessage =
                            "Can't see that person's shoulders and hips, so distance can't be calibrated. " +
                                "Step back or tilt the camera, then tap again."
                        else -> {
                            pipeline.lockTarget(id, torso, calibrationDistance)
                            targetId = id
                            selecting = false
                            selectMessage = null
                            calibrationInfo = "Calibrated: torso %.0f px at %.2f m".format(torso, calibrationDistance)
                        }
                    }
                },
                modifier = Modifier.matchParentSize(),
            )
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(6.dp),
            ) {
                val white = MaterialTheme.typography.bodySmall.copy(color = Color.White)
                when (val s = status) {
                    ModelStatus.NotLoaded, ModelStatus.Loading ->
                        Text("Loading models on the NPU… (first start compiles them, can take a few seconds)", style = white)
                    is ModelStatus.Failed -> Text("NPU error: ${s.message}", style = white.copy(color = Color(0xFFFF6B6B)))
                    is ModelStatus.Ready -> {
                        Text(
                            "%.1f Hz · prep %.1f · pose %.1f · decode %.1f · re-ID %.1f ms".format(
                                result.rateHz, result.prepMs, result.inferMs, result.decodeMs, result.reidMs,
                            ),
                            style = white,
                        )
                        Text("${result.people.size} person(s)", style = white)
                    }
                }
                if (selecting) {
                    Text(
                        "Tap a person to make them the target",
                        style = MaterialTheme.typography.titleSmall.copy(color = TARGET_COLOR),
                    )
                }
            }
        }

        Column(
            Modifier
                .weight(0.38f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SettingHeader("Target")
            Text(
                when {
                    targetId == null -> "No target selected"
                    targetIndex >= 0 -> "Target: ID $targetId · in view (match %.2f)".format(result.ids[targetIndex].similarity)
                    else -> "Target: ID $targetId · not in view"
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            val pos = result.targetPosition
            if (pos != null) {
                Text(
                    "%.2f m · heading %.1f° %s".format(pos.distance, abs(pos.headingDeg), if (pos.headingDeg >= 0) "right" else "left"),
                    style = MaterialTheme.typography.titleLarge,
                )
                InfoLine(
                    "Position: %.2f m forward, %.2f m %s · torso %.0f px".format(
                        pos.forward, abs(pos.lateral), if (pos.lateral >= 0) "right" else "left", pos.torsoPx,
                    ),
                )
            } else if (targetIndex >= 0) {
                InfoLine("Distance: shoulders/hips not visible")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selecting) {
                    TextButton(onClick = { selecting = false; selectMessage = null }) { Text("Cancel") }
                } else {
                    Button(onClick = { selecting = true }, enabled = status is ModelStatus.Ready) { Text("Select target") }
                }
                OutlinedButton(
                    onClick = {
                        targetId = null
                        pipeline.clearTarget()
                        calibrationInfo = null
                    },
                    enabled = targetId != null,
                ) { Text("Clear") }
            }
            selectMessage?.let { InfoLine(it) }
            SettingSlider(
                "Distance when selecting", "%.2f m".format(calibrationDistance), calibrationDistance, 0.5f..4f,
                { calibrationDistance = (it * 20).roundToInt() / 20f },
            )
            InfoLine(
                "Stand this far from the camera, facing it or with your back to it, when you're selected. " +
                    "Distance afterwards comes from how big your torso (shoulder to hip) looks compared with then.",
            )
            calibrationInfo?.let { InfoLine(it) }

            SettingHeader("People")
            result.people.forEachIndexed { i, p ->
                InfoLine("${idLabel(result.ids.getOrNull(i), targetId)} · score %.2f · %d px tall".format(p.score, (p.y2 - p.y1).roundToInt()))
            }
            if (result.people.isEmpty()) InfoLine("None detected.")
            InfoLine("Known IDs this session: ${pipeline.gallery.knownIds.size}")
            OutlinedButton(onClick = {
                pipeline.gallery.reset()
                pipeline.clearTarget()
                targetId = null
                calibrationInfo = null
            }) { Text("Reset IDs") }

            SettingHeader("Matching")
            SettingSlider(
                "Same-person threshold", "%.2f".format(matchThreshold), matchThreshold, 0.4f..0.9f,
                { matchThreshold = (it * 100).roundToInt() / 100f },
            )
            InfoLine(
                "Appearance similarity needed to keep an ID. Different people usually score about 0.5, the same " +
                    "person 0.7–0.9. Raise it if two people share an ID; lower it if one person keeps getting new IDs.",
            )

            SettingHeader("Display")
            SettingSlider(
                "Person score threshold", "%.2f".format(scoreThreshold), scoreThreshold, 0.1f..0.9f,
                { scoreThreshold = (it * 20).roundToInt() / 20f },
            )
            SettingSlider(
                "Keypoint confidence threshold", "%.2f".format(keypointThreshold), keypointThreshold, 0.1f..0.9f,
                { keypointThreshold = (it * 20).roundToInt() / 20f },
            )
            SettingSwitch("Show skeletons", showSkeleton, { showSkeleton = it })

            SettingHeader("Models")
            when (val s = status) {
                is ModelStatus.Ready -> {
                    InfoLine(s.backend)
                    InfoLine("${s.description} · loaded in ${s.loadMs} ms")
                }
                is ModelStatus.Failed -> InfoLine("Failed: ${s.message}")
                else -> InfoLine("Loading…")
            }
            InfoLine("YOLO11s-pose + OSNet x1.0. NPU only: no GPU or CPU fallback.")
            InfoLine("Camera frame ${result.frameWidth}×${result.frameHeight} (from Camera Setup)")
            Spacer(Modifier.height(24.dp))
        }
    }
}

private val TARGET_COLOR = Color(0xFFFFD600)
private val UNKNOWN_COLOR = Color(0xFFBDBDBD)
private val ID_COLORS = listOf(
    Color(0xFF00E676), Color(0xFF40C4FF), Color(0xFFFF4081), Color(0xFFB388FF), Color(0xFFFF9100), Color(0xFF64FFDA),
)

private fun idColor(id: Int?) = if (id == null) UNKNOWN_COLOR else ID_COLORS[(id - 1).mod(ID_COLORS.size)]

private fun idLabel(pid: PersonId?, targetId: Int?): String = when {
    pid == null -> "?"
    pid.id != null && pid.id == targetId -> "TARGET · ID ${pid.id}"
    pid.id != null -> "ID ${pid.id}"
    pid.pendingFrames > 0 -> "new ${pid.pendingFrames}/5"
    else -> "? (too small)"
}

/**
 * Draws boxes with IDs, skeletons and keypoints over the preview (upright-frame coordinates).
 * While [selecting], tapping a person reports the frame tapped on and their index in its people.
 */
@Composable
private fun PoseOverlay(
    result: PoseFrameResult,
    targetId: Int?,
    keypointThreshold: Float,
    showSkeleton: Boolean,
    selecting: Boolean,
    mirror: Boolean,
    onTapPerson: (PoseFrameResult, Int) -> Unit,
    modifier: Modifier,
) {
    val measurer = rememberTextMeasurer()
    val latest by rememberUpdatedState(result)
    val onTap by rememberUpdatedState(onTapPerson)

    Canvas(
        modifier.pointerInput(selecting, mirror) {
            if (!selecting) return@pointerInput
            detectTapGestures { pos ->
                val r = latest
                val fw = r.frameWidth.toFloat()
                val fh = r.frameHeight.toFloat()
                if (fw == 0f) return@detectTapGestures
                val s = min(size.width / fw, size.height / fh)
                val fx0 = (pos.x - (size.width - fw * s) / 2) / s
                val fx = if (mirror) fw - fx0 else fx0
                val fy = (pos.y - (size.height - fh * s) / 2) / s
                // Smallest box containing the tap (the person in front when boxes overlap).
                val hit = r.people.indices
                    .filter { i -> r.people[i].let { fx in it.x1..it.x2 && fy in it.y1..it.y2 } }
                    .minByOrNull { i -> r.people[i].let { (it.x2 - it.x1) * (it.y2 - it.y1) } }
                if (hit != null) onTap(r, hit)
            }
        },
    ) {
        val fw = result.frameWidth.toFloat()
        val fh = result.frameHeight.toFloat()
        if (fw == 0f) return@Canvas
        // PreviewView FIT_CENTER: same fit as the upright frame.
        val s = min(size.width / fw, size.height / fh)
        val ox = (size.width - fw * s) / 2
        val oy = (size.height - fh * s) / 2
        fun map(x: Float, y: Float) = Offset(ox + (if (mirror) fw - x else x) * s, oy + y * s)

        result.people.forEachIndexed { i, p ->
            val pid = result.ids.getOrNull(i)
            val isTarget = pid?.id != null && pid.id == targetId
            val color = if (isTarget) TARGET_COLOR else idColor(pid?.id)
            if (showSkeleton) {
                for ((j, k) in Coco.SKELETON) {
                    if (p.kc(j) < keypointThreshold || p.kc(k) < keypointThreshold) continue
                    drawLine(color.copy(alpha = 0.8f), map(p.kx(j), p.ky(j)), map(p.kx(k), p.ky(k)), strokeWidth = 4f)
                }
                for (k in 0 until Coco.NUM_KEYPOINTS) {
                    if (p.kc(k) < keypointThreshold) continue
                    drawCircle(color, radius = 4f, center = map(p.kx(k), p.ky(k)))
                }
            }
            val a = map(p.x1, p.y1)
            val b = map(p.x2, p.y2)
            val left = min(a.x, b.x)
            drawRect(
                color, topLeft = Offset(left, a.y), size = Size(abs(b.x - a.x), b.y - a.y),
                style = Stroke(width = if (isTarget) 9f else 4f),
            )
            val sim = pid?.similarity?.takeIf { !it.isNaN() }?.let { " · %.2f".format(it) } ?: ""
            val where = result.targetPosition?.takeIf { isTarget }?.let {
                " · %.2f m · %.0f° %s".format(it.distance, abs(it.headingDeg), if (it.headingDeg >= 0) "R" else "L")
            } ?: ""
            drawText(
                measurer, idLabel(pid, targetId) + where + sim, topLeft = Offset(left, a.y),
                style = TextStyle(
                    color = if (isTarget) Color.Black else Color.White,
                    fontSize = if (isTarget) 16.sp else 13.sp,
                    fontWeight = if (isTarget) FontWeight.Bold else FontWeight.Normal,
                    background = if (isTarget) TARGET_COLOR else Color(0xAA000000),
                ),
            )
        }
    }
}
