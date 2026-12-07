package com.cvfollow.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.cvfollow.android.calibration.CalibrationStore
import com.cvfollow.android.calibration.IntrinsicsResolver
import com.cvfollow.android.ml.ModelStatus
import com.cvfollow.android.ml.PoseFrameResult
import com.cvfollow.android.ml.PosePipeline
import com.cvfollow.android.vision.Torso
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The pose + re-identification pipeline for a camera screen: fed by the camera, given the
 * camera's intrinsics, closed when the screen leaves.
 */
@Composable
fun rememberPosePipeline(host: CameraHost): PosePipeline {
    val context = LocalContext.current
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
            pipeline.onResult = null
            pipeline.close()
        }
    }
    return pipeline
}

/** Target selection and distance calibration state shared by the person screens. */
@Stable
class PersonTargetState {
    var targetId by mutableStateOf<Int?>(null)
        private set
    var selecting by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)

    /** How far the person stands from the camera when they are selected; calibrates distance. */
    var calibrationDistance by mutableFloatStateOf(1.5f)
    var calibrationInfo by mutableStateOf<String?>(null)
        private set

    /** Handles a tap on person [index] of the frame [tapped] while selecting. */
    fun onTap(pipeline: PosePipeline, tapped: PoseFrameResult, index: Int) {
        val id = tapped.ids.getOrNull(index)?.id
        val torso = tapped.people.getOrNull(index)?.let { Torso.lengthPx(it) }
        when {
            id == null -> message = "That person has no ID yet: wait a moment and tap again."
            torso == null -> message =
                "Can't see that person's shoulders and hips, so distance can't be calibrated. " +
                    "Step back or tilt the camera, then tap again."
            else -> {
                pipeline.lockTarget(id, torso, calibrationDistance)
                targetId = id
                selecting = false
                message = null
                calibrationInfo = "Calibrated: torso %.0f px at %.2f m".format(torso, calibrationDistance)
            }
        }
    }

    fun clear(pipeline: PosePipeline) {
        pipeline.clearTarget()
        targetId = null
        calibrationInfo = null
    }

    fun resetIds(pipeline: PosePipeline) {
        pipeline.gallery.reset()
        clear(pipeline)
    }
}

/** Target status, distance/heading readout, Select target / Clear, calibration distance. */
@Composable
fun PersonTargetPanel(state: PersonTargetState, pipeline: PosePipeline, result: PoseFrameResult, modelReady: Boolean) {
    val targetId = state.targetId
    val targetIndex = result.ids.indexOfFirst { it.id != null && it.id == targetId }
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
        if (state.selecting) {
            TextButton(onClick = { state.selecting = false; state.message = null }) { Text("Cancel") }
        } else {
            Button(onClick = { state.selecting = true }, enabled = modelReady) { Text("Select target") }
        }
        OutlinedButton(onClick = { state.clear(pipeline) }, enabled = targetId != null) { Text("Clear") }
    }
    state.message?.let { InfoLine(it) }
    SettingSlider(
        "Distance when selecting", "%.2f m".format(state.calibrationDistance), state.calibrationDistance, 0.5f..4f,
        { state.calibrationDistance = (it * 20).roundToInt() / 20f },
    )
    InfoLine(
        "Stand this far from the camera, facing it or with your back to it, when you're selected. " +
            "Distance afterwards comes from how big your torso (shoulder to hip) looks compared with then.",
    )
    state.calibrationInfo?.let { InfoLine(it) }
}

/** One line about the models: loading, error, or timings. */
@Composable
fun PoseModelStatusText(status: ModelStatus, result: PoseFrameResult, style: TextStyle) {
    when (status) {
        ModelStatus.NotLoaded, ModelStatus.Loading ->
            Text("Loading models on the NPU… (first start compiles them, can take a few seconds)", style = style)
        is ModelStatus.Failed -> Text("NPU error: ${status.message}", style = style.copy(color = Color(0xFFFF6B6B)))
        is ModelStatus.Ready -> Text(
            "%.1f Hz · prep %.1f · pose %.1f · decode %.1f · re-ID %.1f ms".format(
                result.rateHz, result.prepMs, result.inferMs, result.decodeMs, result.reidMs,
            ),
            style = style,
        )
    }
}
