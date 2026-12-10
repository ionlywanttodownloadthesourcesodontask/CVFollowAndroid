package com.cvfollow.android.ui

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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.control.FollowController
import com.cvfollow.android.control.FollowOutput
import com.cvfollow.android.control.FollowSettings
import com.cvfollow.android.control.FollowTarget
import com.cvfollow.android.ml.ModelStatus
import kotlinx.coroutines.flow.MutableStateFlow

/** Person-following defaults: people stand farther away and walk faster than a held tag moves. */
internal val PERSON_FOLLOW_DEFAULTS = FollowSettings(targetDistance = 1.5f, maxSpeed = 0.25f, lostTimeoutMs = 600)

@Composable
fun PersonFollowScreen(onBack: () -> Unit) {
    CameraScreenFrame("Person Follow Mode", onBack) { PersonFollowContent() }
}

@Composable
private fun ColumnScope.PersonFollowContent() {
    val context = LocalContext.current
    val host = rememberCameraHost()
    val robotStore = remember { RobotSettingsStore(context) }
    var robotSettings by remember { mutableStateOf(robotStore.load()) }
    val followStore = remember { FollowSettingsStore(context, "person_follow_settings", PERSON_FOLLOW_DEFAULTS) }
    var settings by remember { mutableStateOf(followStore.load()) }

    val conn = rememberRobotConnection(robotSettings.baud, commandTimeoutMs = CAMERA_STALL_TIMEOUT_MS)
    val stats by conn.collectStats()
    var following by remember { mutableStateOf(false) }
    val follow = remember { FollowController(settings) }
    val runtime = remember { FollowRuntime() }
    val output = remember { MutableStateFlow(FollowOutput()) }
    // Default the calibration distance to the follow distance: select yourself where you'll be followed.
    val target = remember { PersonTargetState().apply { calibrationDistance = settings.targetDistance } }
    val pipeline = rememberPosePipeline(host)

    SideEffect {
        runtime.following = following
        runtime.drive = conn.controller
        runtime.turnSign = if (robotSettings.invertTurn) -1f else 1f
        follow.settings = settings
    }
    conn.onDisconnected = {
        following = false
        runtime.following = false
        follow.reset()
    }

    fun startFollowing() {
        follow.reset() // ramp up from standstill
        following = true
        runtime.following = true
    }

    fun stopFollowing() {
        following = false
        runtime.following = false
        conn.controller?.stop()
        follow.reset()
    }

    fun update(s: FollowSettings) {
        settings = s
        followStore.save(s)
    }

    // No target any more (cleared or IDs reset): stop.
    LaunchedEffect(target.targetId) { if (target.targetId == null && following) stopFollowing() }

    // Camera frames -> pose + re-ID -> target distance/heading -> follow logic -> drive loop, on the camera thread.
    DisposableEffect(pipeline) {
        pipeline.onResult = { r ->
            val p = r.targetPosition
            val id = r.targetId
            val t = if (p != null && id != null) FollowTarget(id, p.distance, p.headingDeg) else null
            val out = follow.update(t, System.nanoTime())
            output.value = out
            val drive = runtime.drive
            if (drive != null) {
                // Zero when not following; either way the command stays fresh so the stall timeout only
                // fires if frames really stop.
                if (runtime.following) drive.setCommand(out.v, out.w * runtime.turnSign) else drive.setCommand(0f, 0f)
            }
        }
        onDispose { pipeline.onResult = null }
    }

    val status by pipeline.status.collectAsStateWithLifecycle()
    val result by pipeline.result.collectAsStateWithLifecycle()
    val out by output.collectAsStateWithLifecycle()

    Row(Modifier.weight(1f).fillMaxWidth()) {
        // --- Left: camera with people, target and follow status ---
        Box(Modifier.fillMaxHeight().weight(0.58f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            PoseOverlay(
                result, target.targetId, keypointThreshold = 0.5f, showSkeleton = true, selecting = target.selecting,
                mirror = host.camera?.facing == "front",
                onTapPerson = { tapped, index -> target.onTap(pipeline, tapped, index) },
                modifier = Modifier.matchParentSize(),
            )
            FollowStatusOverlay("Person", following, conn.connected, out, stats.v, stats.w, result.rateHz, Modifier.align(Alignment.TopStart))
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(6.dp),
            ) {
                PoseModelStatusText(status, result, MaterialTheme.typography.bodySmall.copy(color = Color.White))
                if (target.selecting) {
                    Text(
                        "Tap a person to make them the target",
                        style = MaterialTheme.typography.titleSmall.copy(color = TARGET_COLOR),
                    )
                }
            }
        }

        // --- Right: start/stop, target, connection, settings ---
        Column(
            Modifier
                .weight(0.42f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            FollowStartStop(
                following = following,
                canStart = conn.connected && target.targetId != null,
                hint = when {
                    !conn.connected -> "Connect to the robot below first."
                    target.targetId == null -> "Select the person to follow below first."
                    following -> "Following. Tap STOP or leave the app to stop."
                    else -> "Ready. The overlay shows what it would send."
                },
                onStart = ::startFollowing,
                onStop = ::stopFollowing,
            )

            Column(Modifier.fillMaxWidth()) {
                PersonTargetPanel(target, pipeline, result, modelReady = status is ModelStatus.Ready)
                OutlinedButton(onClick = { target.resetIds(pipeline) }) { Text("Reset IDs") }

                SettingHeader("Connection")
                RobotConnectionPanel(conn, robotSettings) {
                    robotSettings = it
                    robotStore.save(it)
                }

                FollowTuningPanel(settings, ::update, lostLabel = "Stop after losing person", defaults = PERSON_FOLLOW_DEFAULTS)

                InfoLine(
                    "If the target leaves the view (or their shoulders and hips aren't visible) the robot holds " +
                        "briefly, then stops. It only moves again when the same person is recognised.",
                )
                InfoLine("Camera, lens and focus come from Camera Setup. Turning direction follows \"Invert turning\" in Robot Control.")
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
