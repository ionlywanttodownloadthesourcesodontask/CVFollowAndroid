package com.cvfollow.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.robot.DriveController
import com.cvfollow.android.robot.DriveStats
import com.cvfollow.android.robot.FakeRobotLink
import com.cvfollow.android.robot.RobotLink
import com.cvfollow.android.robot.RobotProtocol
import com.cvfollow.android.robot.UsbSerialDeviceInfo
import com.cvfollow.android.robot.UsbSerialLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Manual driving choices, saved on the phone. */
data class RobotSettings(
    val baud: Int = RobotProtocol.DEFAULT_BAUD,
    /** Full joystick forward = this speed, m/s. */
    val maxSpeed: Float = 0.10f,
    /** Full joystick sideways = this turn rate, rad/s. */
    val maxTurn: Float = 0.50f,
    /** Flip turning if the robot turns the opposite way to the joystick. */
    val invertTurn: Boolean = false,
)

class RobotSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("robot_settings", Context.MODE_PRIVATE)

    fun load(): RobotSettings {
        val d = RobotSettings()
        return RobotSettings(
            baud = prefs.getInt("baud", d.baud),
            maxSpeed = prefs.getFloat("max_speed", d.maxSpeed),
            maxTurn = prefs.getFloat("max_turn", d.maxTurn),
            invertTurn = prefs.getBoolean("invert_turn", d.invertTurn),
        )
    }

    fun save(s: RobotSettings) = prefs.edit {
        putInt("baud", s.baud)
        putFloat("max_speed", s.maxSpeed)
        putFloat("max_turn", s.maxTurn)
        putBoolean("invert_turn", s.invertTurn)
    }
}

private val BAUD_RATES = listOf(9_600, 19_200, 38_400, 57_600, 115_200, 230_400, 460_800, 921_600)

@Composable
fun RobotControlScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val store = remember { RobotSettingsStore(context) }
    var settings by remember { mutableStateOf(store.load()) }

    var devices by remember { mutableStateOf(UsbSerialLink.list(context)) }
    var selectedName by remember { mutableStateOf(devices.firstOrNull()?.device?.deviceName) }
    var pendingPermissionFor by remember { mutableStateOf<String?>(null) }
    var controller by remember { mutableStateOf<DriveController?>(null) }
    var connectedDevice by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("Not connected") }
    var stick by remember { mutableStateOf(Offset.Zero) }

    fun refresh() {
        devices = UsbSerialLink.list(context)
        if (devices.none { it.device.deviceName == selectedName }) {
            selectedName = devices.firstOrNull()?.device?.deviceName
        }
    }

    fun disconnect(reason: String) {
        val c = controller ?: return
        controller = null
        connectedDevice = null
        stick = Offset.Zero
        status = reason
        // close() sends stop frames and waits briefly, so keep it off the UI thread.
        Thread({ c.close() }, "drive-close").start()
    }

    fun startDriving(link: RobotLink, deviceName: String?) {
        val c = DriveController(link)
        c.start()
        controller = c
        connectedDevice = deviceName
        status = "Connected: ${link.name}"
    }

    fun connect(info: UsbSerialDeviceInfo) {
        if (!UsbSerialLink.hasPermission(context, info.device)) {
            pendingPermissionFor = info.device.deviceName
            status = "Waiting for USB permission… (tap Allow)"
            UsbSerialLink.requestPermission(context, info.device)
            return
        }
        status = "Connecting…"
        scope.launch {
            try {
                val link = withContext(Dispatchers.IO) { UsbSerialLink.open(context, info, settings.baud) }
                startDriving(link, info.device.deviceName)
            } catch (e: Exception) {
                status = "Couldn't connect: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    // USB permission answers and unplug events.
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    UsbSerialLink.ACTION_USB_PERMISSION -> {
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        val wanted = pendingPermissionFor
                        pendingPermissionFor = null
                        refresh()
                        if (!granted) {
                            status = "USB permission denied"
                        } else {
                            devices.firstOrNull { it.device.deviceName == wanted }?.let { connect(it) }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        refresh()
                        if (connectedDevice != null && devices.none { it.device.deviceName == connectedDevice }) {
                            disconnect("Robot unplugged")
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbSerialLink.ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            context.unregisterReceiver(receiver)
            disconnect("Not connected")
        }
    }

    // Safety: leaving the screen or the app disconnects, which stops the robot.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { disconnect("Disconnected because the app was paused") }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    DisposableEffect(controller) {
        view.keepScreenOn = controller != null
        onDispose { view.keepScreenOn = false }
    }

    val statsFlow = remember(controller) { controller?.stats ?: MutableStateFlow(DriveStats()) }
    val stats by statsFlow.collectAsStateWithLifecycle()

    // Joystick position -> drive command. y up = forward; x right = turn right (negative w).
    fun applyStick(s: Offset) {
        stick = s
        val x = if (abs(s.x) < DEADZONE) 0f else s.x
        val y = if (abs(s.y) < DEADZONE) 0f else s.y
        val turnSign = if (settings.invertTurn) 1f else -1f
        controller?.setCommand(y * settings.maxSpeed, x * settings.maxTurn * turnSign)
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
                val connected = controller != null
                if (devices.isEmpty()) {
                    InfoLine("No USB serial adapter found. Plug the robot in (USB-C OTG adapter if needed), then tap Refresh.")
                } else {
                    SettingPicker(
                        "USB device",
                        devices.firstOrNull { it.device.deviceName == selectedName }?.label ?: "Choose…",
                        devices.map { d -> d.label to { selectedName = d.device.deviceName } },
                        enabled = !connected,
                    )
                }
                SettingPicker(
                    "Baud rate",
                    "${settings.baud}",
                    BAUD_RATES.map { b -> "$b" to { updateSettings(settings.copy(baud = b)) } },
                    enabled = !connected,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (connected) {
                        Button(onClick = { disconnect("Disconnected") }) { Text("Disconnect") }
                    } else {
                        Button(
                            onClick = { devices.firstOrNull { it.device.deviceName == selectedName }?.let { connect(it) } },
                            enabled = selectedName != null,
                        ) { Text("Connect") }
                        OutlinedButton(onClick = { refresh() }) { Text("Refresh") }
                    }
                }
                if (!connected) {
                    OutlinedButton(onClick = { startDriving(FakeRobotLink(), null) }) {
                        Text("Test without robot (fake connection)")
                    }
                }
                Text(status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp))

                SettingHeader("Link")
                InfoLine(
                    if (stats.running) {
                        "Sending at %.1f Hz · %d frames · %d errors".format(stats.measuredHz, stats.framesSent, stats.writeErrors)
                    } else {
                        "Not sending"
                    },
                )
                stats.lastError?.let { InfoLine("Last error: $it") }
                if (stats.lastFrameHex.isNotEmpty()) InfoLine("Last frame: ${stats.lastFrameHex}")
                InfoLine(
                    "Frames go out every 50 ms (20 Hz), even when stopped; the robot stops by itself if they " +
                        "stop for ${RobotProtocol.FIRMWARE_WATCHDOG_MS} ms.",
                )

                SettingHeader("Speed limits")
                SettingSlider(
                    "Max forward speed",
                    "%.2f m/s".format(settings.maxSpeed),
                    settings.maxSpeed,
                    0.05f..1.0f,
                    { updateSettings(settings.copy(maxSpeed = (it * 20).roundToInt() / 20f)) },
                )
                SettingSlider(
                    "Max turn rate",
                    "%.2f rad/s (%.0f°/s)".format(settings.maxTurn, Math.toDegrees(settings.maxTurn.toDouble())),
                    settings.maxTurn,
                    0.1f..3.0f,
                    { updateSettings(settings.copy(maxTurn = (it * 20).roundToInt() / 20f)) },
                )
                SettingSwitch(
                    "Invert turning",
                    settings.invertTurn,
                    { updateSettings(settings.copy(invertTurn = it)) },
                    note = "Use this if the robot turns the opposite way to the joystick",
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
                        enabled = controller != null,
                        knob = stick,
                        onChange = { applyStick(it) },
                        modifier = Modifier.size(240.dp),
                    )
                }
                Text(
                    if (controller != null) "Hold and drag to drive. Let go to stop." else "Connect to drive.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(
                    onClick = {
                        controller?.stop()
                        disconnect("STOP pressed: disconnected")
                    },
                    enabled = controller != null,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F), contentColor = Color.White),
                    modifier = Modifier.fillMaxWidth(0.8f).height(56.dp),
                ) { Text("STOP", style = MaterialTheme.typography.titleLarge) }
            }
        }
    }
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
