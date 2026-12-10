package com.cvfollow.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.control.DemoController
import com.cvfollow.android.control.DemoMode
import com.cvfollow.android.control.FollowTarget
import com.cvfollow.android.ml.ModelStatus
import com.cvfollow.android.ml.PoseFrameResult
import com.cvfollow.android.robot.BeaconParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs

/**
 * The full demonstration: the microphone array points the camera at the person, the camera then
 * follows them, and the microphone takes over again whenever the camera loses them. Tuning comes
 * from the Person Follow (camera) and Audio Follow (microphone) screens; nothing is tuned here.
 */
@Composable
fun DemoScreen(onBack: () -> Unit) {
    CameraScreenFrame("Demo: Camera + Microphone", onBack) { DemoContent() }
}

@Composable
private fun ColumnScope.DemoContent() {
    val context = LocalContext.current
    val host = rememberCameraHost()
    val robotStore = remember { RobotSettingsStore(context) }
    var robotSettings by remember { mutableStateOf(robotStore.load()) }
    val cameraSettings = remember { FollowSettingsStore(context, "person_follow_settings", PERSON_FOLLOW_DEFAULTS).load() }
    val audioSettings = remember { AudioFollowSettingsStore(context).load() }

    val conn = rememberRobotConnection(robotSettings.baud, commandTimeoutMs = CAMERA_STALL_TIMEOUT_MS)
    val stats by conn.collectStats()
    val runtime = remember { FollowRuntime() }
    val demo = remember {
        DemoController { v, w -> runtime.drive?.setCommand(v, w * runtime.turnSign) }
            .apply { configure(cameraSettings, audioSettings) }
    }
    val target = remember { PersonTargetState().apply { calibrationDistance = cameraSettings.targetDistance } }
    val beacon = remember { MutableStateFlow(BeaconView()) }
    val pipeline = rememberPosePipeline(host)

    SideEffect {
        runtime.drive = conn.controller
        runtime.turnSign = if (robotSettings.invertTurn) -1f else 1f
    }
    conn.onDisconnected = { demo.stop() }

    // Camera thread: pose + re-ID -> target position -> demo controller.
    DisposableEffect(pipeline) {
        pipeline.onResult = { r ->
            val p = r.targetPosition
            val id = r.targetId
            demo.onCameraFrame(
                if (p != null && id != null) FollowTarget(id, p.distance, p.headingDeg) else null,
                System.nanoTime(),
            )
        }
        onDispose {
            pipeline.onResult = null
            demo.stop()
        }
    }
    // Serial reader thread: heading packets -> demo controller.
    DisposableEffect(conn) {
        val parser = BeaconParser()
        conn.onReceive = { bytes, n ->
            for (h in parser.feed(bytes, n)) {
                val now = System.nanoTime()
                beacon.value = beaconView(h, audioSettings, parser, now)
                demo.onHeading(h, now)
            }
        }
        onDispose { conn.onReceive = null }
    }

    val demoStatus by demo.status.collectAsStateWithLifecycle()
    val mode = demoStatus.mode
    val modelStatus by pipeline.status.collectAsStateWithLifecycle()
    val result by pipeline.result.collectAsStateWithLifecycle()
    val b by beacon.collectAsStateWithLifecycle()
    val noPackets = noHeadingPackets(b)

    // Target cleared or IDs reset while following: stop.
    LaunchedEffect(target.targetId) {
        val live = demo.status.value.mode
        if (target.targetId == null && (live == DemoMode.CAMERA || live == DemoMode.MIC_REACQUIRE)) demo.stop()
    }

    Row(Modifier.weight(1f).fillMaxWidth()) {
        // --- Left: camera, with mode and speeds underneath ---
        Column(Modifier.weight(0.5f).fillMaxHeight()) {
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
                AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
                PoseOverlay(
                    result, target.targetId, keypointThreshold = 0.5f, showSkeleton = true, selecting = target.selecting,
                    mirror = host.camera?.facing == "front",
                    onTapPerson = { tapped, index ->
                        target.onTap(pipeline, tapped, index)
                        // Locked on: stop spinning. Following only starts when START FOLLOWING is pressed.
                        if (target.targetId != null && demo.status.value.mode == DemoMode.MIC_ORIENT) demo.stop()
                    },
                    modifier = Modifier.matchParentSize(),
                )
                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(6.dp),
                ) {
                    val white = MaterialTheme.typography.bodySmall.copy(color = Color.White)
                    Text(
                        targetText(target.targetId, result, cameraSettings.targetDistance),
                        style = MaterialTheme.typography.bodyMedium.copy(color = TARGET_COLOR),
                    )
                    PoseModelStatusText(modelStatus, result, white)
                    if (target.selecting) {
                        Text(
                            "Tap a person to make them the target",
                            style = MaterialTheme.typography.titleSmall.copy(color = TARGET_COLOR),
                        )
                    }
                }
            }
            ModeAndSpeedBar(mode, stats.v, stats.w)
        }

        // --- Middle: microphone array ---
        Column(
            Modifier.weight(0.2f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Microphone", style = MaterialTheme.typography.titleSmall)
            Compass(b, noPackets, audioSettings, Modifier.fillMaxWidth().aspectRatio(1f), angleTextSp = 14)
            val h = b.heading
            if (!conn.connected || noPackets || h == null || h.micFault || !h.hasFix) {
                InfoLine(beaconInfoText(conn.connected, noPackets, h))
            } else {
                InfoLine(if (h.locked) "Locked" else "Acquiring")
                InfoLine("Quality %.2f · SNR %d dB".format(h.quality, h.snrDb))
                InfoLine("Fix age ${h.ageMs?.let { "$it ms" } ?: "none"}")
                b.rejectReason?.let { InfoLine("Not usable: $it") }
            }
        }

        // --- Right: buttons (always visible), then target, connection and the tuning in use ---
        Column(Modifier.weight(0.3f).fillMaxHeight().padding(horizontal = 8.dp)) {
            DemoButtons(
                mode = mode,
                connected = conn.connected,
                hasTarget = target.targetId != null,
                onOrient = { demo.startOrient() },
                onFollow = { demo.startFollowing() },
                onStop = { demo.stop() },
            )
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                PersonTargetPanel(target, pipeline, result, modelReady = modelStatus is ModelStatus.Ready)
                OutlinedButton(onClick = { target.resetIds(pipeline) }) { Text("Reset IDs") }

                SettingHeader("Connection")
                RobotConnectionPanel(conn, robotSettings) {
                    robotSettings = it
                    robotStore.save(it)
                }

                SettingHeader("Tuning in use")
                InfoLine(
                    "Camera (from Person Follow Mode): %.2f m away, max %.2f m/s and %.2f rad/s, distance gain %.2f, turn gain %.2f"
                        .format(
                            cameraSettings.targetDistance, cameraSettings.maxSpeed, cameraSettings.maxTurn,
                            cameraSettings.distanceGain, cameraSettings.turnGain,
                        ),
                )
                InfoLine(
                    "Microphone (from Audio Follow): max %.2f rad/s, turn gain %.2f, deadband ±%.0f°"
                        .format(audioSettings.maxTurn, audioSettings.turnGain, audioSettings.deadbandDeg),
                )
                InfoLine(
                    "The microphone takes over after the camera has lost the target for ${cameraSettings.lostTimeoutMs} ms " +
                        "(\"Stop after losing person\" in Person Follow Mode).",
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** "Target ID 1: 2.10 m (+0.60) · 8° right", or why there's no position. */
private fun targetText(targetId: Int?, result: PoseFrameResult, followDistance: Float): String {
    val p = result.targetPosition
    return when {
        targetId == null -> "No target selected"
        p != null -> "Target ID $targetId: %.2f m (%+.2f) · %.0f° %s".format(
            p.distance, p.distance - followDistance, abs(p.headingDeg), if (p.headingDeg >= 0) "right" else "left",
        )
        result.ids.any { it.id == targetId } -> "Target ID $targetId: shoulders/hips not visible"
        else -> "Target ID $targetId: not in view"
    }
}

private fun modeColor(mode: DemoMode) = when (mode) {
    DemoMode.STOPPED -> Color(0xFF616161)
    DemoMode.CAMERA -> Color(0xFF2E7D32)
    DemoMode.MIC_ORIENT, DemoMode.MIC_REACQUIRE -> Color(0xFF1565C0)
}

/** Which sensor is in control, and the speeds actually being sent to the robot. */
@Composable
private fun ModeAndSpeedBar(mode: DemoMode, sentV: Float, sentW: Float) {
    Row(
        Modifier.fillMaxWidth().background(modeColor(mode)).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val small = MaterialTheme.typography.bodySmall.copy(color = Color.White)
        val big = MaterialTheme.typography.titleLarge.copy(color = Color.White, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1.2f)) {
            Text("CONTROL: ${mode.label}", style = MaterialTheme.typography.titleMedium.copy(color = Color.White, fontWeight = FontWeight.Bold))
            Text(mode.detail, style = small)
        }
        Column(Modifier.weight(0.8f)) {
            Text("Speed", style = small)
            Text("%+.2f m/s".format(sentV), style = big)
        }
        Column(Modifier.weight(1f)) {
            Text("Turn (%+.0f°/s)".format(Math.toDegrees(sentW.toDouble())), style = small)
            Text("%+.2f rad/s".format(sentW), style = big)
        }
    }
}

/** FACE SOUND and START FOLLOWING while stopped; one big STOP while anything is moving. */
@Composable
private fun DemoButtons(
    mode: DemoMode,
    connected: Boolean,
    hasTarget: Boolean,
    onOrient: () -> Unit,
    onFollow: () -> Unit,
    onStop: () -> Unit,
) {
    val label = MaterialTheme.typography.titleMedium
    val padding = PaddingValues(horizontal = 8.dp)
    if (mode != DemoMode.STOPPED) {
        Button(
            onClick = onStop,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F), contentColor = Color.White),
            modifier = Modifier.fillMaxWidth().height(96.dp),
        ) { Text("STOP", style = MaterialTheme.typography.headlineMedium) }
    } else {
        Column(Modifier.height(96.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(
                onClick = onOrient,
                enabled = connected && !hasTarget,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1565C0), contentColor = Color.White),
                contentPadding = padding,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) { Text("FACE SOUND", style = label) }
            Button(
                onClick = onFollow,
                enabled = connected && hasTarget,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32), contentColor = Color.White),
                contentPadding = padding,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) { Text("START FOLLOWING", style = label) }
        }
    }
    Text(
        when {
            !connected -> "Connect to the robot below first."
            mode == DemoMode.MIC_ORIENT -> "Spinning to the sound. Select the person when they're in view."
            mode != DemoMode.STOPPED -> "Following. The microphone takes over if the camera loses the target."
            hasTarget -> "Target locked. Ready to follow."
            else -> "Face the sound, then select the person to follow."
        },
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}
