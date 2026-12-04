package com.cvfollow.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.cvfollow.android.robot.RobotProtocol
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun RobotControlScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { RobotSettingsStore(context) }
    var settings by remember { mutableStateOf(store.load()) }
    val conn = rememberRobotConnection(settings.baud)
    val stats by conn.collectStats()
    var stick by remember { mutableStateOf(Offset.Zero) }
    conn.onDisconnected = { stick = Offset.Zero }

    // Joystick position -> drive command. y up = forward; x right = turn right (negative w).
    fun applyStick(s: Offset) {
        stick = s
        val x = if (abs(s.x) < DEADZONE) 0f else s.x
        val y = if (abs(s.y) < DEADZONE) 0f else s.y
        val turnSign = if (settings.invertTurn) 1f else -1f
        conn.controller?.setCommand(y * settings.maxSpeed, x * settings.maxTurn * turnSign)
    }

    fun updateSettings(s: RobotSettings) {
        settings = s
        store.save(s)
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text("Robot Control", style = MaterialTheme.typography.titleLarge)
        }
        Row(Modifier.weight(1f).fillMaxWidth()) {
            // --- Left: connection, link status and limits ---
            Column(
                Modifier
                    .weight(0.45f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                SettingHeader("Connection")
                RobotConnectionPanel(conn, settings, ::updateSettings)
                InfoLine(
                    "Frames go out every 50 ms (20 Hz), even when stopped; the robot stops by itself if they " +
                        "stop for ${RobotProtocol.FIRMWARE_WATCHDOG_MS} ms.",
                )

                SettingHeader("Speed limits")
                SettingSlider(
                    "Max forward speed",
                    "%.2f m/s".format(settings.maxSpeed),
                    settings.maxSpeed,
                    0.05f..2.0f,
                    { updateSettings(settings.copy(maxSpeed = (it * 20).roundToInt() / 20f)) },
                )
                SettingSlider(
                    "Max turn rate",
                    "%.2f rad/s (%.0f°/s)".format(settings.maxTurn, Math.toDegrees(settings.maxTurn.toDouble())),
                    settings.maxTurn,
                    0.1f..6.0f,
                    { updateSettings(settings.copy(maxTurn = (it * 20).roundToInt() / 20f)) },
                )
                SettingSwitch(
                    "Invert turning",
                    settings.invertTurn,
                    { updateSettings(settings.copy(invertTurn = it)) },
                    note = "Use this if the robot turns the opposite way to the joystick (also applies to Follow Mode)",
                )
                Spacer(Modifier.height(24.dp))
            }

            // --- Right: joystick and STOP ---
            Column(
                Modifier.weight(0.55f).fillMaxHeight().padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly,
            ) {
                Text(
                    "v %+.2f m/s   w %+.2f rad/s".format(stats.v, stats.w),
                    style = MaterialTheme.typography.titleMedium,
                )
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Joystick(
                        enabled = conn.connected,
                        knob = stick,
                        onChange = { applyStick(it) },
                        modifier = Modifier.size(240.dp),
                    )
                }
                Text(
                    if (conn.connected) "Hold and drag to drive. Let go to stop." else "Connect to drive.",
                    style = MaterialTheme.typography.bodySmall,
                )
                StopButton(enabled = conn.connected) {
                    conn.controller?.stop()
                    conn.disconnect("STOP pressed: disconnected")
                }
            }
        }
    }
}

/** Big red button. */
@Composable
fun StopButton(enabled: Boolean, label: String = "STOP", onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F), contentColor = Color.White),
        modifier = Modifier.fillMaxWidth(0.8f).height(56.dp),
    ) { Text(label, style = MaterialTheme.typography.titleLarge) }
}

private const val DEADZONE = 0.08f

/**
 * Touch joystick. Reports the knob position with x right and y up, each -1..1 (clamped to the
 * circle). Lifting the finger, or the gesture being cancelled, reports (0, 0).
 */
@Composable
private fun Joystick(enabled: Boolean, knob: Offset, onChange: (Offset) -> Unit, modifier: Modifier) {
    val ring = MaterialTheme.colorScheme.outline
    val knobColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Canvas(
        modifier.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                fun report(p: Offset) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val radius = min(size.width, size.height) / 2f * KNOB_TRAVEL
                    var d = (p - center) / radius
                    val len = d.getDistance()
                    if (len > 1f) d /= len
                    onChange(Offset(d.x, -d.y))
                }
                try {
                    report(down.position)
                    down.consume()
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        report(change.position)
                        change.consume()
                    }
                } finally {
                    onChange(Offset.Zero)
                }
            }
        },
    ) {
        val r = min(size.width, size.height) / 2f
        drawCircle(ring, radius = r * KNOB_TRAVEL, style = Stroke(width = 3f))
        drawCircle(ring.copy(alpha = 0.4f), radius = r * KNOB_TRAVEL * DEADZONE, style = Stroke(width = 2f))
        drawLine(ring.copy(alpha = 0.4f), Offset(center.x, center.y - r * KNOB_TRAVEL), Offset(center.x, center.y + r * KNOB_TRAVEL))
        drawLine(ring.copy(alpha = 0.4f), Offset(center.x - r * KNOB_TRAVEL, center.y), Offset(center.x + r * KNOB_TRAVEL, center.y))
        val k = Offset(center.x + knob.x * r * KNOB_TRAVEL, center.y - knob.y * r * KNOB_TRAVEL)
        drawCircle(knobColor, radius = r * 0.2f, center = k)
    }
}

private const val KNOB_TRAVEL = 0.78f
