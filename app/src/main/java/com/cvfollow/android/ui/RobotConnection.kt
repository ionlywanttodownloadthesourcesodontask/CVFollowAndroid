package com.cvfollow.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import com.cvfollow.android.robot.LinkReader
import com.cvfollow.android.robot.RobotLink
import com.cvfollow.android.robot.RobotProtocol
import com.cvfollow.android.robot.UsbSerialDeviceInfo
import com.cvfollow.android.robot.UsbSerialLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Robot link choices shared by every screen that drives. Saved on the phone. */
data class RobotSettings(
    val baud: Int = RobotProtocol.DEFAULT_BAUD,
    /** Manual driving: full joystick forward = this speed, m/s. */
    val maxSpeed: Float = 0.10f,
    /** Manual driving: full joystick sideways = this turn rate, rad/s. */
    val maxTurn: Float = 0.50f,
    /** Flip turning everywhere if the robot turns the opposite way. */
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

/**
 * The robot connection for one screen: USB device discovery, permission, connect/disconnect,
 * and the [DriveController] that streams frames while connected. Create with
 * [rememberRobotConnection]; it disconnects when the screen leaves or the app pauses.
 */
@Stable
class RobotConnection internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val commandTimeoutMs: Long?,
) {
    var devices by mutableStateOf(UsbSerialLink.list(context))
        private set
    var selectedName by mutableStateOf(devices.firstOrNull()?.device?.deviceName)
    var controller by mutableStateOf<DriveController?>(null)
        private set
    var status by mutableStateOf("Not connected")
        private set

    /** Baud rate for the next connect. */
    var baud = RobotProtocol.DEFAULT_BAUD

    /** Runs on the main thread after every disconnect, e.g. to stop following. */
    var onDisconnected: (() -> Unit)? = null

    /**
     * Bytes received from the link (e.g. audio beacon heading packets via the Pico bridge), on the
     * reader thread. The buffer is reused: copy what you need before returning.
     */
    @Volatile var onReceive: ((ByteArray, Int) -> Unit)? = null

    val connected: Boolean get() = controller != null

    private var reader: LinkReader? = null
    private var connectedDevice: String? = null
    private var pendingPermissionFor: String? = null

    fun refresh() {
        devices = UsbSerialLink.list(context)
        if (devices.none { it.device.deviceName == selectedName }) {
            selectedName = devices.firstOrNull()?.device?.deviceName
        }
    }

    fun connectSelected() {
        devices.firstOrNull { it.device.deviceName == selectedName }?.let { connect(it) }
    }

    fun connect(info: UsbSerialDeviceInfo) {
        if (connected) return
        if (!UsbSerialLink.hasPermission(context, info.device)) {
            pendingPermissionFor = info.device.deviceName
            status = "Waiting for USB permission… (tap Allow)"
            UsbSerialLink.requestPermission(context, info.device)
            return
        }
        status = "Connecting…"
        scope.launch {
            try {
                val link = withContext(Dispatchers.IO) { UsbSerialLink.open(context, info, baud) }
                start(link, info.device.deviceName)
            } catch (e: Exception) {
                status = "Couldn't connect: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    fun connectFake() {
        if (!connected) start(FakeRobotLink(), null)
    }

    fun disconnect(reason: String) {
        val c = controller ?: return
        controller = null
        connectedDevice = null
        status = reason
        onDisconnected?.invoke()
        val r = reader
        reader = null
        // Stop reading, then close() sends stop frames and waits briefly: keep it off the UI thread.
        Thread({
            r?.close()
            c.close()
        }, "drive-close").start()
    }

    private fun start(link: RobotLink, deviceName: String?) {
        val c = DriveController(link, commandTimeoutMs = commandTimeoutMs)
        c.start()
        reader = LinkReader(link) { bytes, n -> onReceive?.invoke(bytes, n) }.also { it.start() }
        controller = c
        connectedDevice = deviceName
        status = "Connected: ${link.name}"
    }

    internal fun onBroadcast(intent: Intent) {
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
                val dev = connectedDevice
                if (dev != null && devices.none { it.device.deviceName == dev }) disconnect("Robot unplugged")
            }
        }
    }
}

/**
 * A robot connection tied to the calling screen. [commandTimeoutMs]: see [DriveController];
 * set it when commands come from the camera, so a stall stops the robot.
 */
@Composable
fun rememberRobotConnection(baud: Int, commandTimeoutMs: Long? = null): RobotConnection {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val conn = remember { RobotConnection(context.applicationContext, scope, commandTimeoutMs) }
    SideEffect { conn.baud = baud }

    DisposableEffect(conn) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) = conn.onBroadcast(intent)
        }
        val filter = IntentFilter().apply {
            addAction(UsbSerialLink.ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            context.unregisterReceiver(receiver)
            conn.disconnect("Not connected")
        }
    }

    // Safety: leaving the app (or the screen turning off) disconnects, which stops the robot.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { conn.disconnect("Disconnected because the app was paused") }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { conn.refresh() }

    DisposableEffect(conn.controller) {
        view.keepScreenOn = conn.controller != null
        onDispose { view.keepScreenOn = false }
    }
    return conn
}

/** Live link statistics; zeros while disconnected. */
@Composable
fun RobotConnection.collectStats(): State<DriveStats> {
    val flow = remember(controller) { controller?.stats ?: MutableStateFlow(DriveStats()) }
    return flow.collectAsStateWithLifecycle()
}

/** Device and baud pickers, connect/disconnect buttons, status and link statistics. */
@Composable
fun RobotConnectionPanel(
    conn: RobotConnection,
    settings: RobotSettings,
    onSettingsChange: (RobotSettings) -> Unit,
) {
    val stats by conn.collectStats()
    Column {
        if (conn.devices.isEmpty()) {
            InfoLine("No USB serial adapter found. Plug the robot in (USB-C OTG adapter if needed), then tap Refresh.")
        } else {
            SettingPicker(
                "USB device",
                conn.devices.firstOrNull { it.device.deviceName == conn.selectedName }?.label ?: "Choose…",
                conn.devices.map { d -> d.label to { conn.selectedName = d.device.deviceName } },
                enabled = !conn.connected,
            )
        }
        SettingPicker(
            "Baud rate",
            "${settings.baud}",
            BAUD_RATES.map { b -> "$b" to { onSettingsChange(settings.copy(baud = b)) } },
            enabled = !conn.connected,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (conn.connected) {
                Button(onClick = { conn.disconnect("Disconnected") }) { Text("Disconnect") }
            } else {
                Button(onClick = { conn.connectSelected() }, enabled = conn.selectedName != null) { Text("Connect") }
                OutlinedButton(onClick = { conn.refresh() }) { Text("Refresh") }
            }
        }
        if (!conn.connected) {
            OutlinedButton(onClick = { conn.connectFake() }) { Text("Test without robot (fake connection)") }
        }
        Text(conn.status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp))
        InfoLine(
            if (stats.running) {
                "Sending at %.1f Hz · %d frames · %d errors".format(stats.measuredHz, stats.framesSent, stats.writeErrors) +
                    if (stats.commandTimedOut) " · no fresh command: sending stop" else ""
            } else {
                "Not sending"
            },
        )
        stats.lastError?.let { InfoLine("Last error: $it") }
        if (stats.lastFrameHex.isNotEmpty()) InfoLine("Last frame: ${stats.lastFrameHex}")
    }
}
