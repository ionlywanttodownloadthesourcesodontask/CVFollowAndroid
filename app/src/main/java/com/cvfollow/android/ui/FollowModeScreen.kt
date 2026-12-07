package com.cvfollow.android.ui

import android.content.Context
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.calibration.CalibrationStore
import com.cvfollow.android.calibration.IntrinsicsResolver
import com.cvfollow.android.control.FollowController
import com.cvfollow.android.control.FollowOutput
import com.cvfollow.android.control.FollowSettings
import com.cvfollow.android.control.FollowState
import com.cvfollow.android.control.selectTarget
import com.cvfollow.android.robot.DriveController
import com.cvfollow.android.vision.DetectorSettings
import com.cvfollow.android.vision.TagPipeline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

/** Follow tuning saved under [prefsName]; tag and person following each keep their own. */
class FollowSettingsStore(
    context: Context,
    prefsName: String = "follow_settings",
    private val defaults: FollowSettings = FollowSettings(),
) {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    fun load(): FollowSettings {
        val d = defaults
        return FollowSettings(
            targetDistance = prefs.getFloat("target_distance", d.targetDistance),
            distanceTolerance = prefs.getFloat("distance_tolerance", d.distanceTolerance),
            maxSpeed = prefs.getFloat("max_speed", d.maxSpeed),
            allowReverse = prefs.getBoolean("allow_reverse", d.allowReverse),
            maxTurn = prefs.getFloat("max_turn", d.maxTurn),
            distanceGain = prefs.getFloat("distance_gain", d.distanceGain),
            turnGain = prefs.getFloat("turn_gain", d.turnGain),
            angleDeadbandDeg = prefs.getFloat("angle_deadband", d.angleDeadbandDeg),
            tagId = prefs.getInt("tag_id", d.tagId),
            lostTimeoutMs = prefs.getInt("lost_timeout_ms", d.lostTimeoutMs),
            maxAccel = prefs.getFloat("max_accel", d.maxAccel),
            maxTurnAccel = prefs.getFloat("max_turn_accel", d.maxTurnAccel),
        )
    }

    fun save(s: FollowSettings) = prefs.edit {
        putFloat("target_distance", s.targetDistance)
        putFloat("distance_tolerance", s.distanceTolerance)
        putFloat("max_speed", s.maxSpeed)
        putBoolean("allow_reverse", s.allowReverse)
        putFloat("max_turn", s.maxTurn)
        putFloat("distance_gain", s.distanceGain)
        putFloat("turn_gain", s.turnGain)
        putFloat("angle_deadband", s.angleDeadbandDeg)
        putInt("tag_id", s.tagId)
        putInt("lost_timeout_ms", s.lostTimeoutMs)
        putFloat("max_accel", s.maxAccel)
        putFloat("max_turn_accel", s.maxTurnAccel)
    }
}

/** Values the camera thread reads every frame; written from the UI. */
internal class FollowRuntime {
    @Volatile var following = false
    @Volatile var drive: DriveController? = null
    @Volatile var turnSign = 1f
}

/**
 * If no camera frame produces a command for this long, the drive loop sends stop frames
 * (e.g. if the phone stalls).
 */
internal const val CAMERA_STALL_TIMEOUT_MS = 500L

@Composable
fun FollowModeScreen(onBack: () -> Unit) {
    CameraScreenFrame("Follow Mode", onBack) { FollowModeContent() }
}

@Composable
private fun ColumnScope.FollowModeContent() {
    val context = LocalContext.current
    val host = rememberCameraHost()
    val robotStore = remember { RobotSettingsStore(context) }
    var robotSettings by remember { mutableStateOf(robotStore.load()) }
    val followStore = remember { FollowSettingsStore(context) }
    var settings by remember { mutableStateOf(followStore.load()) }
    val tagSettings = remember { TagSettingsStore(context).load() }
    val calibrationStore = remember { CalibrationStore(context) }

    val conn = rememberRobotConnection(robotSettings.baud, commandTimeoutMs = CAMERA_STALL_TIMEOUT_MS)
    val stats by conn.collectStats()
    var following by remember { mutableStateOf(false) }
    val follow = remember { FollowController(settings) }
    val runtime = remember { FollowRuntime() }
    val output = remember { MutableStateFlow(FollowOutput()) }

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

    // Camera frames -> tag detection -> follow logic -> drive loop, all on the camera thread.
    val pipeline = remember { TagPipeline() }
    DisposableEffect(host.session) {
        pipeline.onResult = { r ->
            val target = selectTarget(r.detections, r.rotationDegrees, follow.settings.tagId)
            val out = follow.update(target, System.nanoTime())
            output.value = out
            val drive = runtime.drive
            if (drive != null) {
                // Zero when not following; either way the command stays fresh so the stall timeout only
                // fires if frames really stop.
                if (runtime.following) drive.setCommand(out.v, out.w * runtime.turnSign) else drive.setCommand(0f, 0f)
            }
        }
        host.session.frameListener = { image ->
            val y = image.planes[0]
            if (y.pixelStride == 1) {
                pipeline.process(y.buffer, image.width, image.height, y.rowStride, image.imageInfo.rotationDegrees)
            }
        }
        onDispose {
            host.session.frameListener = null
            pipeline.onResult = null
            pipeline.close()
        }
    }
    LaunchedEffect(Unit) {
        pipeline.detectorSettings = DetectorSettings(family = tagSettings.family, decimate = tagSettings.decimate)
        pipeline.tagSizeMeters = tagSettings.tagSizeMeters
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
    val out by output.collectAsStateWithLifecycle()

    Row(Modifier.weight(1f).fillMaxWidth()) {
        // --- Left: camera with tag outline and follow status ---
        Box(Modifier.fillMaxHeight().weight(0.58f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            TagOverlay(result, mirror = host.camera?.facing == "front", modifier = Modifier.matchParentSize())
            FollowStatusOverlay("Tag", following, conn.connected, out, stats.v, stats.w, result.rateHz, Modifier.align(Alignment.TopStart))
        }

        // --- Right: start/stop, connection, settings ---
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
                canStart = conn.connected,
                hint = when {
                    !conn.connected -> "Connect to the robot below first."
                    following -> "Following. Tap STOP or leave the app to stop."
                    else -> "Connected. The overlay shows what it would send."
                },
                onStart = ::startFollowing,
                onStop = ::stopFollowing,
            )

            Column(Modifier.fillMaxWidth()) {
                SettingHeader("Connection")
                RobotConnectionPanel(conn, robotSettings) {
                    robotSettings = it
                    robotStore.save(it)
                }

                FollowTuningPanel(settings, ::update, lostLabel = "Stop after losing tag") {
                    SettingPicker(
                        "Tag to follow",
                        if (settings.tagId < 0) "Nearest tag (any ID)" else "ID ${settings.tagId} only",
                        listOf("Nearest tag (any ID)" to { update(settings.copy(tagId = -1)) }) +
                            (0..9).map { id -> "ID $id only" to { update(settings.copy(tagId = id)) } },
                    )
                }

                SettingHeader("Tag")
                InfoLine(
                    "${tagSettings.family.label}, %.1f cm, detection image ÷%s. Change these in Tag Detection."
                        .format(tagSettings.tagSizeMeters * 100, "%g".format(tagSettings.decimate)),
                )
                InfoLine("Camera, lens and focus come from Camera Setup. Turning direction follows \"Invert turning\" in Robot Control.")
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** Big START FOLLOWING / STOP FOLLOWING button with a one-line hint under it. */
@Composable
internal fun FollowStartStop(following: Boolean, canStart: Boolean, hint: String, onStart: () -> Unit, onStop: () -> Unit) {
    Spacer(Modifier.height(8.dp))
    if (following) {
        StopButton(enabled = true, label = "STOP FOLLOWING", onClick = onStop)
    } else {
        Button(
            onClick = onStart,
            enabled = canStart,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32), contentColor = Color.White),
            modifier = Modifier.fillMaxWidth(0.8f).height(56.dp),
        ) { Text("START FOLLOWING", style = MaterialTheme.typography.titleMedium) }
    }
    Text(hint, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
}

/**
 * "Following" and "Tuning" settings shared by tag and person following. [extraFollowing] adds
 * rows at the end of the Following section (e.g. which tag to follow).
 */
@Composable
internal fun FollowTuningPanel(
    settings: FollowSettings,
    update: (FollowSettings) -> Unit,
    lostLabel: String,
    defaults: FollowSettings = FollowSettings(),
    extraFollowing: @Composable () -> Unit = {},
) {
    SettingHeader("Following")
    SettingSlider(
        "Follow distance", "%.2f m".format(settings.targetDistance), settings.targetDistance, 0.3f..4.0f,
        { update(settings.copy(targetDistance = (it * 20).roundToInt() / 20f)) },
    )
    SettingSlider(
        "Max speed", "%.2f m/s".format(settings.maxSpeed), settings.maxSpeed, 0.05f..2.0f,
        { update(settings.copy(maxSpeed = (it * 20).roundToInt() / 20f)) },
    )
    SettingSlider(
        "Max turn rate",
        "%.2f rad/s (%.0f°/s)".format(settings.maxTurn, Math.toDegrees(settings.maxTurn.toDouble())),
        settings.maxTurn, 0.1f..6.0f,
        { update(settings.copy(maxTurn = (it * 20).roundToInt() / 20f)) },
    )
    SettingSwitch(
        "Back up when too close", settings.allowReverse, { update(settings.copy(allowReverse = it)) },
    )
    extraFollowing()

    SettingHeader("Tuning")
    SettingSlider(
        "Distance tolerance", "±%.2f m".format(settings.distanceTolerance), settings.distanceTolerance, 0f..0.3f,
        { update(settings.copy(distanceTolerance = (it * 100).roundToInt() / 100f)) },
    )
    SettingSlider(
        "Distance gain", "%.2f (m/s per m)".format(settings.distanceGain), settings.distanceGain, 0.1f..3.0f,
        { update(settings.copy(distanceGain = (it * 20).roundToInt() / 20f)) },
    )
    SettingSlider(
        "Turn gain", "%.2f (rad/s per rad)".format(settings.turnGain), settings.turnGain, 0.2f..5.0f,
        { update(settings.copy(turnGain = (it * 10).roundToInt() / 10f)) },
    )
    SettingSlider(
        "Centre deadband", "±%.1f°".format(settings.angleDeadbandDeg), settings.angleDeadbandDeg, 0f..10f,
        { update(settings.copy(angleDeadbandDeg = (it * 2).roundToInt() / 2f)) },
    )
    SettingSlider(
        "Acceleration", "%.2f m/s²".format(settings.maxAccel), settings.maxAccel, 0.1f..3.0f,
        { update(settings.copy(maxAccel = (it * 20).roundToInt() / 20f)) },
    )
    SettingSlider(
        "Turn acceleration", "%.1f rad/s²".format(settings.maxTurnAccel), settings.maxTurnAccel, 0.5f..10f,
        { update(settings.copy(maxTurnAccel = (it * 2).roundToInt() / 2f)) },
    )
    SettingSlider(
        lostLabel, "%d ms".format(settings.lostTimeoutMs), settings.lostTimeoutMs.toFloat(), 100f..2000f,
        { update(settings.copy(lostTimeoutMs = ((it / 50).roundToInt() * 50))) },
    )
    InfoLine(
        "Gains: speed = distance gain × (distance error − tolerance); turn rate = turn gain × angle. " +
            "Raise a gain if the robot reacts too slowly, lower it if it overshoots or wobbles. " +
            "Beyond ${FollowController.ALIGN_ANGLE_DEG.roundToInt()}° off-centre it turns without driving.",
    )
    OutlinedButton(onClick = { update(defaults) }, modifier = Modifier.padding(top = 8.dp)) {
        Text("Reset following settings to defaults")
    }
}

/** Follow state, target, wanted and sent command, over the camera view. [targetName] e.g. "Tag", "Person". */
@Composable
internal fun FollowStatusOverlay(
    targetName: String,
    following: Boolean,
    connected: Boolean,
    out: FollowOutput,
    sentV: Float,
    sentW: Float,
    detectHz: Float,
    modifier: Modifier,
) {
    val banner = when {
        following -> "FOLLOWING"
        connected -> "STOPPED (preview)"
        else -> "NOT CONNECTED (preview)"
    }
    val bannerColor = when {
        following && out.state == FollowState.LOST -> Color(0xFFFFA000)
        following -> Color(0xFF43A047)
        else -> Color(0xFF9E9E9E)
    }
    Column(
        modifier
            .padding(6.dp)
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(8.dp),
    ) {
        val white = MaterialTheme.typography.bodyMedium.copy(color = Color.White)
        Text(banner, style = MaterialTheme.typography.titleMedium.copy(color = bannerColor))
        Text(out.state.label, style = white)
        out.target?.let { t ->
            val err = out.distanceError ?: 0f
            Text(
                "$targetName ${t.id}: %.2f m (%s%.2f) · %.0f° %s".format(
                    t.distance, if (err >= 0) "+" else "−", abs(err), abs(t.bearingDeg),
                    if (t.bearingDeg >= 0) "right" else "left",
                ),
                style = white,
            )
        }
        Text("Wants  v %+.2f m/s  w %+.2f rad/s".format(out.v, out.w), style = white)
        if (connected) Text("Sending v %+.2f m/s  w %+.2f rad/s".format(sentV, sentW), style = white)
        Text("Detection %.1f Hz".format(detectHz), style = MaterialTheme.typography.bodySmall.copy(color = Color.White))
    }
}
