package com.cvfollow.android.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.control.AudioAlign
import com.cvfollow.android.control.AudioFollowSettings
import com.cvfollow.android.control.FollowController
import com.cvfollow.android.control.FollowOutput
import com.cvfollow.android.robot.BeaconHeading
import com.cvfollow.android.robot.BeaconParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class AudioFollowSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("audio_follow_settings", Context.MODE_PRIVATE)

    fun load(): AudioFollowSettings {
        val d = AudioFollowSettings()
        return AudioFollowSettings(
            maxTurn = prefs.getFloat("max_turn", d.maxTurn),
            turnGain = prefs.getFloat("turn_gain", d.turnGain),
            deadbandDeg = prefs.getFloat("deadband", d.deadbandDeg),
            maxTurnAccel = prefs.getFloat("max_turn_accel", d.maxTurnAccel),
            minQuality = prefs.getFloat("min_quality", d.minQuality),
            requireLock = prefs.getBoolean("require_lock", d.requireLock),
            maxAgeMs = prefs.getInt("max_age_ms", d.maxAgeMs),
            headingOffsetDeg = prefs.getFloat("heading_offset", d.headingOffsetDeg),
            reverseDirection = prefs.getBoolean("reverse", d.reverseDirection),
            lostTimeoutMs = prefs.getInt("lost_timeout_ms", d.lostTimeoutMs),
        )
    }

    fun save(s: AudioFollowSettings) = prefs.edit {
        putFloat("max_turn", s.maxTurn)
        putFloat("turn_gain", s.turnGain)
        putFloat("deadband", s.deadbandDeg)
        putFloat("max_turn_accel", s.maxTurnAccel)
        putFloat("min_quality", s.minQuality)
        putBoolean("require_lock", s.requireLock)
        putInt("max_age_ms", s.maxAgeMs)
        putFloat("heading_offset", s.headingOffsetDeg)
        putBoolean("reverse", s.reverseDirection)
        putInt("lost_timeout_ms", s.lostTimeoutMs)
    }
}

/** What the screen shows about the beacon; written on the serial reader thread. */
internal data class BeaconView(
    val heading: BeaconHeading? = null,
    val receivedAtNs: Long = 0L,
    /** Angle to the sound relative to the robot's front (offset/reverse applied), degrees. */
    val relativeDeg: Float? = null,
    /** Why the heading isn't being acted on, or null if it is. */
    val rejectReason: String? = null,
    val packets: Long = 0,
    val badCrc: Long = 0,
    val bridgeBytes: Long = 0,
)

/** No heading packet for this long: show "no packets". (The drive loop stops on its own after 500 ms.) */
private const val NO_PACKETS_MS = 1000L

/** The screen's view of a heading packet just taken from [parser], received at [nowNs]. */
internal fun beaconView(h: BeaconHeading, s: AudioFollowSettings, parser: BeaconParser, nowNs: Long) = BeaconView(
    h, nowNs, AudioAlign.relativeAngle(h, s), AudioAlign.rejectReason(h, s),
    parser.packets, parser.badCrc, parser.bridgeBytes,
)

/** True while no heading packets are arriving. Ticks, so it changes even when nothing arrives. */
@Composable
internal fun noHeadingPackets(b: BeaconView): Boolean {
    var nowNs by remember { mutableLongStateOf(System.nanoTime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(250)
            nowNs = System.nanoTime()
        }
    }
    return b.heading == null || (nowNs - b.receivedAtNs) / 1_000_000 > NO_PACKETS_MS
}

/** One line about the beacon: lock, quality, SNR and fix age, or what's wrong. */
internal fun beaconInfoText(connected: Boolean, noPackets: Boolean, h: BeaconHeading?): String = when {
    !connected -> "Connect to the Pico bridge to receive headings."
    noPackets || h == null -> "No heading packets"
    h.micFault -> "MIC FAULT (mic array or locator failed to start)"
    !h.hasFix -> "No fix yet"
    else -> "%s  q=%.2f  snr=%d dB  age=%s  cpu=%d µs".format(
        if (h.locked) "LOCK" else "acq", h.quality, h.snrDb, h.ageMs?.let { "$it ms" } ?: "none", h.computeUs,
    )
}

@Composable
fun AudioFollowScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val robotStore = remember { RobotSettingsStore(context) }
    var robotSettings by remember { mutableStateOf(robotStore.load()) }
    val store = remember { AudioFollowSettingsStore(context) }
    var settings by remember { mutableStateOf(store.load()) }

    // Heading packets arrive at 10 Hz; if they stop, the drive loop sends stop frames after 500 ms.
    val conn = rememberRobotConnection(robotSettings.baud, commandTimeoutMs = CAMERA_STALL_TIMEOUT_MS)
    val stats by conn.collectStats()
    var following by remember { mutableStateOf(false) }
    val follow = remember { FollowController(settings.toFollowSettings()) }
    val runtime = remember { FollowRuntime() }
    val output = remember { MutableStateFlow(FollowOutput()) }
    val beacon = remember { MutableStateFlow(BeaconView()) }
    val liveSettings = remember { MutableStateFlow(settings) }

    SideEffect {
        runtime.following = following
        runtime.drive = conn.controller
        runtime.turnSign = if (robotSettings.invertTurn) -1f else 1f
        follow.settings = settings.toFollowSettings()
        liveSettings.value = settings
    }
    conn.onDisconnected = {
        following = false
        runtime.following = false
        follow.reset()
    }

    fun startFollowing() {
        follow.reset()
        following = true
        runtime.following = true
    }

    fun stopFollowing() {
        following = false
        runtime.following = false
        conn.controller?.stop()
        follow.reset()
    }

    fun update(s: AudioFollowSettings) {
        settings = s
        store.save(s)
    }

    // Serial bytes -> heading packets -> turn-only follow logic -> drive loop, on the reader thread.
    DisposableEffect(conn) {
        val parser = BeaconParser()
        conn.onReceive = { bytes, n ->
            for (h in parser.feed(bytes, n)) {
                val s = liveSettings.value
                val now = System.nanoTime()
                val out = follow.update(AudioAlign.target(h, s), now)
                output.value = out
                beacon.value = beaconView(h, s, parser, now)
                val drive = runtime.drive
                if (drive != null) {
                    if (runtime.following) drive.setCommand(0f, out.w * runtime.turnSign) else drive.setCommand(0f, 0f)
                }
            }
        }
        onDispose { conn.onReceive = null }
    }

    val b by beacon.collectAsStateWithLifecycle()
    val out by output.collectAsStateWithLifecycle()
    val noPackets = noHeadingPackets(b)

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text("Audio Follow", style = MaterialTheme.typography.titleLarge)
        }
        Row(Modifier.weight(1f).fillMaxWidth()) {
            // --- Left: compass and status ---
            Column(
                Modifier.weight(0.55f).fillMaxHeight().padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    when {
                        following -> "FOLLOWING SOUND"
                        conn.connected -> "STOPPED (preview)"
                        else -> "NOT CONNECTED"
                    },
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = if (following) Color(0xFF43A047) else Color(0xFF9E9E9E),
                    ),
                )
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Compass(b, noPackets, settings, Modifier.fillMaxHeight().aspectRatio(1f))
                }
                Text(beaconInfoText(conn.connected, noPackets, b.heading), style = MaterialTheme.typography.bodyMedium)
                if (!noPackets && b.rejectReason != null) {
                    Text("Not turning: ${b.rejectReason}", style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "Wants w %+.2f rad/s · sending v %+.2f w %+.2f".format(out.w, stats.v, stats.w),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "packets ${b.packets} · bad CRC ${b.badCrc} · bridged bytes ${b.bridgeBytes}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // --- Right: start/stop, connection, settings ---
            Column(
                Modifier
                    .weight(0.45f)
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
                        following -> "Turning to face the sound. It never drives forward."
                        else -> "Connected. The dial shows where it would turn."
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
                    InfoLine("Connect to the Pico: it forwards drive commands to the base and sends the heading packets back.")

                    SettingHeader("Turning")
                    SettingSlider(
                        "Max turn rate",
                        "%.2f rad/s (%.0f°/s)".format(settings.maxTurn, Math.toDegrees(settings.maxTurn.toDouble())),
                        settings.maxTurn, 0.1f..6.0f,
                        { update(settings.copy(maxTurn = (it * 20).roundToInt() / 20f)) },
                    )
                    SettingSlider(
                        "Turn gain", "%.2f (rad/s per rad)".format(settings.turnGain), settings.turnGain, 0.1f..5.0f,
                        { update(settings.copy(turnGain = (it * 20).roundToInt() / 20f)) },
                    )
                    SettingSlider(
                        "Front deadband", "±%.0f°".format(settings.deadbandDeg), settings.deadbandDeg, 0f..30f,
                        { update(settings.copy(deadbandDeg = it.roundToInt().toFloat())) },
                    )
                    SettingSlider(
                        "Turn acceleration", "%.1f rad/s²".format(settings.maxTurnAccel), settings.maxTurnAccel, 0.5f..10f,
                        { update(settings.copy(maxTurnAccel = (it * 2).roundToInt() / 2f)) },
                    )
                    SettingSlider(
                        "Stop after losing the sound", "%d ms".format(settings.lostTimeoutMs), settings.lostTimeoutMs.toFloat(), 100f..2000f,
                        { update(settings.copy(lostTimeoutMs = (it / 50).roundToInt() * 50)) },
                    )

                    SettingHeader("Beacon")
                    SettingSlider(
                        "Minimum quality", "%.2f".format(settings.minQuality), settings.minQuality, 0f..1f,
                        { update(settings.copy(minQuality = (it * 20).roundToInt() / 20f)) },
                    )
                    SettingSwitch(
                        "Only turn when locked", settings.requireLock, { update(settings.copy(requireLock = it)) },
                        note = "Ignore headings while the locator is still acquiring",
                    )
                    SettingSlider(
                        "Heading offset", "%+.0f°".format(settings.headingOffsetDeg), settings.headingOffsetDeg, -180f..180f,
                        { update(settings.copy(headingOffsetDeg = ((it / 5).roundToInt() * 5).toFloat())) },
                    )
                    SettingSwitch(
                        "Reverse direction", settings.reverseDirection, { update(settings.copy(reverseDirection = it)) },
                        note = "If the arrow turns the wrong way as the sound moves round the robot",
                    )
                    InfoLine(
                        "The mic array's 0° should be the robot's front, angles growing clockwise. If a sound straight " +
                            "ahead doesn't point to the top of the dial, set the offset; if it moves the wrong way, reverse it.",
                    )
                    OutlinedButton(onClick = { update(AudioFollowSettings()) }, modifier = Modifier.padding(top = 8.dp)) {
                        Text("Reset to defaults")
                    }
                    InfoLine("Turning direction also follows \"Invert turning\" in Robot Control.")
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

/**
 * Dial like the PC visualizer: robot front at the top, sound direction as a coloured arrow.
 * [angleTextSp] is the size of the angle readout; use a smaller one for a small dial.
 */
@Composable
internal fun Compass(
    b: BeaconView,
    noPackets: Boolean,
    settings: AudioFollowSettings,
    modifier: Modifier,
    angleTextSp: Int = 22,
) {
    val measurer = rememberTextMeasurer()
    val ring = MaterialTheme.colorScheme.outline
    val label = MaterialTheme.colorScheme.onSurfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        val r = min(size.width, size.height) / 2f * 0.78f
        fun polar(deg: Float, radius: Float): Offset {
            val a = Math.toRadians(deg.toDouble())
            return Offset(center.x + radius * sin(a).toFloat(), center.y - radius * cos(a).toFloat())
        }
        drawCircle(ring, radius = r, style = Stroke(width = 3f))
        for (deg in 0 until 360 step 30) {
            drawLine(ring, polar(deg.toFloat(), r - 8f), polar(deg.toFloat(), r + 8f), strokeWidth = 3f)
            val t = measurer.measure("$deg°", TextStyle(fontSize = 11.sp, color = label))
            val p = polar(deg.toFloat(), r + 24f)
            drawText(t, topLeft = Offset(p.x - t.size.width / 2f, p.y - t.size.height / 2f))
        }
        // Deadband wedge and robot front marker.
        drawLine(Color(0x5543A047), polar(-settings.deadbandDeg, r), center, strokeWidth = 2f)
        drawLine(Color(0x5543A047), polar(settings.deadbandDeg, r), center, strokeWidth = 2f)
        val front = measurer.measure("FRONT", TextStyle(fontSize = 12.sp, color = onSurface))
        drawText(front, topLeft = Offset(center.x - front.size.width / 2f, center.y - r * 0.55f))
        drawCircle(ring, radius = 5f, center = center)

        val h = b.heading
        val rel = b.relativeDeg
        if (h != null && h.hasFix && rel != null) {
            val color = when {
                noPackets || b.rejectReason == "fix too old" -> Color(0xFF616161)
                h.quality < settings.minQuality -> Color(0xFFE05050)
                h.locked -> Color(0xFF4CD964)
                else -> Color(0xFFF0A030)
            }
            val tip = polar(rel, r)
            drawLine(color, center, tip, strokeWidth = 8f)
            drawCircle(color, radius = 16f, center = tip)
            val big = measurer.measure(
                "%.1f° %s".format(abs(rel), if (rel >= 0) "right" else "left"),
                TextStyle(fontSize = angleTextSp.sp, color = onSurface),
            )
            drawText(big, topLeft = Offset(center.x - big.size.width / 2f, center.y + r * 0.3f))
        } else {
            val t = measurer.measure("--", TextStyle(fontSize = angleTextSp.sp, color = onSurface))
            drawText(t, topLeft = Offset(center.x - t.size.width / 2f, center.y + r * 0.3f))
        }
    }
}
