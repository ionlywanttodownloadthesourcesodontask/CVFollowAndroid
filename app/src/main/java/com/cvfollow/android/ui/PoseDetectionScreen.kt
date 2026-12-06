package com.cvfollow.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.ml.ModelStatus
import com.cvfollow.android.ml.PoseFrameResult
import com.cvfollow.android.ml.PosePipeline
import com.cvfollow.android.vision.Coco
import kotlin.math.min
import kotlin.math.roundToInt

/** YOLO11s-pose, 640×384 input (16:9 landscape frames fit with little padding), FP32 weights run as FP16 on the NPU. */
const val POSE_MODEL_ASSET = "yolo11s-pose_384x640_float32.tflite"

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
    var showBoxes by remember { mutableStateOf(true) }

    val pipeline = remember { PosePipeline(context.applicationContext, POSE_MODEL_ASSET) }
    DisposableEffect(host.session) {
        host.session.frameListener = { image -> pipeline.process(image) }
        onDispose {
            host.session.frameListener = null
            pipeline.close()
        }
    }
    pipeline.scoreThreshold = scoreThreshold

    val status by pipeline.status.collectAsStateWithLifecycle()
    val result by pipeline.result.collectAsStateWithLifecycle()

    Row(Modifier.weight(1f).fillMaxWidth()) {
        Box(Modifier.fillMaxHeight().weight(0.62f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            PoseOverlay(
                result, keypointThreshold, showBoxes, mirror = host.camera?.facing == "front",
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
                        Text("Loading model on the NPU… (first start compiles it, can take a few seconds)", style = white)
                    is ModelStatus.Failed -> Text("NPU error: ${s.message}", style = white.copy(color = Color(0xFFFF6B6B)))
                    is ModelStatus.Ready -> {
                        Text(
                            "%.1f Hz · prep %.1f · NPU %.1f · decode %.1f ms".format(
                                result.rateHz, result.prepMs, result.inferMs, result.decodeMs,
                            ),
                            style = white,
                        )
                        Text("${result.people.size} person(s)", style = white)
                    }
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
            SettingHeader("Model")
            when (val s = status) {
                is ModelStatus.Ready -> {
                    InfoLine(s.backend)
                    InfoLine("Input ${s.inputWidth}×${s.inputHeight} · ${s.anchors} candidates · loaded in ${s.loadMs} ms")
                }
                is ModelStatus.Failed -> InfoLine("Failed: ${s.message}")
                else -> InfoLine("Loading…")
            }
            InfoLine("YOLO11s-pose. Runs only on the NPU: there is no GPU or CPU fallback.")
            InfoLine("Camera frame ${result.frameWidth}×${result.frameHeight} (from Camera Setup)")

            SettingHeader("People")
            result.people.forEachIndexed { i, p ->
                val visible = (0 until Coco.NUM_KEYPOINTS).count { p.kc(it) >= keypointThreshold }
                InfoLine(
                    "#${i + 1}: score %.2f · box %d×%d px · %d/17 points".format(
                        p.score, (p.x2 - p.x1).roundToInt(), (p.y2 - p.y1).roundToInt(), visible,
                    ),
                )
            }
            if (result.people.isEmpty()) InfoLine("None detected.")

            SettingHeader("Display")
            SettingSlider(
                "Person score threshold", "%.2f".format(scoreThreshold), scoreThreshold, 0.1f..0.9f,
                { scoreThreshold = (it * 20).roundToInt() / 20f },
            )
            SettingSlider(
                "Keypoint confidence threshold", "%.2f".format(keypointThreshold), keypointThreshold, 0.1f..0.9f,
                { keypointThreshold = (it * 20).roundToInt() / 20f },
            )
            SettingSwitch("Show boxes", showBoxes, { showBoxes = it })
            Spacer(Modifier.height(24.dp))
        }
    }
}

private val PERSON_COLORS = listOf(
    Color(0xFF00E676), Color(0xFF40C4FF), Color(0xFFFFD740), Color(0xFFFF4081), Color(0xFFB388FF),
)

/** Draws boxes, skeletons and keypoints. Coordinates are in the upright frame, like the preview. */
@Composable
private fun PoseOverlay(
    result: PoseFrameResult,
    keypointThreshold: Float,
    showBoxes: Boolean,
    mirror: Boolean,
    modifier: Modifier,
) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        val fw = result.frameWidth.toFloat()
        val fh = result.frameHeight.toFloat()
        if (fw == 0f) return@Canvas
        // PreviewView FIT_CENTER: same fit as the upright frame.
        val s = min(size.width / fw, size.height / fh)
        val ox = (size.width - fw * s) / 2
        val oy = (size.height - fh * s) / 2
        fun map(x: Float, y: Float) = Offset(ox + (if (mirror) fw - x else x) * s, oy + y * s)

        result.people.forEachIndexed { i, p ->
            val color = PERSON_COLORS[i % PERSON_COLORS.size]
            if (showBoxes) {
                val a = map(p.x1, p.y1)
                val b = map(p.x2, p.y2)
                drawRect(
                    color, topLeft = Offset(min(a.x, b.x), a.y), size = Size(kotlin.math.abs(b.x - a.x), b.y - a.y),
                    style = Stroke(width = 3f),
                )
                drawText(
                    measurer, "%.2f".format(p.score), topLeft = Offset(min(a.x, b.x), a.y),
                    style = TextStyle(color = Color.White, fontSize = 12.sp, background = Color(0x99000000)),
                )
            }
            for ((j, k) in Coco.SKELETON) {
                if (p.kc(j) < keypointThreshold || p.kc(k) < keypointThreshold) continue
                drawLine(color, map(p.kx(j), p.ky(j)), map(p.kx(k), p.ky(k)), strokeWidth = 5f)
            }
            for (k in 0 until Coco.NUM_KEYPOINTS) {
                if (p.kc(k) < keypointThreshold) continue
                drawCircle(Color.White, radius = 6f, center = map(p.kx(k), p.ky(k)))
                drawCircle(color, radius = 4f, center = map(p.kx(k), p.ky(k)))
            }
        }
    }
}
