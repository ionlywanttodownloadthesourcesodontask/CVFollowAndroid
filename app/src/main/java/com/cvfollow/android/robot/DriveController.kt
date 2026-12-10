package com.cvfollow.android.robot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A byte sink to the robot: USB serial on the phone, or a fake for testing. */
interface RobotLink : AutoCloseable {
    /** Shown in the UI, e.g. "CP2102 (10c4:ea60)". */
    val name: String

    /** Writes all bytes or throws. Called from the drive loop thread only. */
    fun write(data: ByteArray)

    /**
     * Reads whatever has arrived into [buffer], waiting up to [timeoutMs]; returns the byte count
     * (0 on timeout). Called from one reader thread only. Links that can't read return 0.
     */
    fun read(buffer: ByteArray, timeoutMs: Int): Int = 0
}

/** Reads from a [RobotLink] on its own thread and hands every chunk to [onBytes]. */
class LinkReader(private val link: RobotLink, private val onBytes: (ByteArray, Int) -> Unit) : AutoCloseable {
    @Volatile private var running = true
    private val thread = Thread({
        val buf = ByteArray(1024)
        while (running) {
            val n = try {
                link.read(buf, 100)
            } catch (e: Exception) {
                if (running) Thread.sleep(100) // transient error; stop() ends the loop when the link closes
                0
            }
            if (n > 0 && running) onBytes(buf, n)
        }
    }, "link-reader").apply { isDaemon = true }

    fun start() = thread.start()

    override fun close() {
        running = false
        thread.join(500)
    }
}

/** Pretends to be a robot: accepts frames and remembers the last one. For testing without hardware. */
class FakeRobotLink : RobotLink {
    override val name = "Fake robot (no hardware)"

    @Volatile
    var lastFrame: ByteArray? = null
        private set

    @Volatile
    var framesWritten = 0L
        private set

    override fun write(data: ByteArray) {
        lastFrame = data.copyOf()
        framesWritten++
    }

    private var beaconSeq = 0
    private val startNs = System.nanoTime()

    /** Simulated audio beacon: a heading packet every 100 ms, sweeping slowly around the circle. */
    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        Thread.sleep(100)
        val t = (System.nanoTime() - startNs) / 1e9
        val heading = ((t * 18.0) % 360.0).toFloat() // one turn every 20 s
        val flags = BeaconHeading.HAS_FIX or BeaconHeading.NEW or BeaconHeading.LOCKED
        val packet = BeaconParser.encode(BeaconHeading(beaconSeq++ and 0xFFFF, flags, heading, heading, 0.9f, 20, 50, 900))
        packet.copyInto(buffer)
        return packet.size
    }

    override fun close() = Unit
}

data class DriveStats(
    val framesSent: Long = 0,
    val writeErrors: Long = 0,
    val lastError: String? = null,
    /** Frames actually sent per second, measured over about a second. */
    val measuredHz: Double = 0.0,
    /** The command in the last frame sent. */
    val v: Float = 0f,
    val w: Float = 0f,
    val lastFrameHex: String = "",
    val running: Boolean = false,
    /** True when stop frames are being sent because no fresh command arrived in time. */
    val commandTimedOut: Boolean = false,
)

/**
 * Streams drive frames to [link] at [rateHz] on its own thread, always, including zero
 * commands, so the firmware's watchdog stays fed. [setCommand] changes what is sent from the
 * next frame on. [close] stops the loop, sends a few stop frames and closes the link.
 *
 * With [commandTimeoutMs] set, stop frames are sent whenever [setCommand] hasn't been called for
 * that long: if whatever produces commands (e.g. the camera) stalls, the robot stops instead of
 * carrying on with the last command. Leave it null for manual driving, where a finger can hold a
 * joystick still without new events.
 */
class DriveController(
    private val link: RobotLink,
    private val rateHz: Double = RobotProtocol.SEND_RATE_HZ,
    private val commandTimeoutMs: Long? = null,
) : AutoCloseable {

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "drive-loop").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
    }

    @Volatile
    private var command = 0f to 0f

    @Volatile
    private var commandAtNs = System.nanoTime()

    @Volatile
    private var closed = false

    private val _stats = MutableStateFlow(DriveStats())
    val stats: StateFlow<DriveStats> = _stats.asStateFlow()

    private var sent = 0L
    private var errors = 0L
    private var lastError: String? = null
    private var windowStartNs = 0L
    private var framesInWindow = 0
    private var measuredHz = 0.0

    val linkName: String get() = link.name

    fun start() {
        val periodNs = (1e9 / rateHz).toLong()
        executor.scheduleAtFixedRate(::tick, 0, periodNs, TimeUnit.NANOSECONDS)
    }

    /** Forward speed in m/s and turn rate in rad/s (positive = turn left / anticlockwise). */
    fun setCommand(v: Float, w: Float) {
        command = (if (v.isFinite()) v else 0f) to (if (w.isFinite()) w else 0f)
        commandAtNs = System.nanoTime()
    }

    fun stop() = setCommand(0f, 0f)

    private fun tick() {
        if (closed) return
        val timedOut = commandTimeoutMs != null &&
            System.nanoTime() - commandAtNs > commandTimeoutMs * 1_000_000L
        val (v, w) = if (timedOut) 0f to 0f else command
        val frame = RobotProtocol.encode(v, w)
        try {
            link.write(frame)
            sent++
        } catch (e: Exception) {
            errors++
            lastError = e.message ?: e.javaClass.simpleName
        }

        val now = System.nanoTime()
        if (windowStartNs == 0L) windowStartNs = now
        framesInWindow++
        if (now - windowStartNs >= 1_000_000_000L) {
            measuredHz = framesInWindow * 1e9 / (now - windowStartNs)
            framesInWindow = 0
            windowStartNs = now
        }
        _stats.value = DriveStats(
            framesSent = sent,
            writeErrors = errors,
            lastError = lastError,
            measuredHz = measuredHz,
            v = v,
            w = w,
            lastFrameHex = RobotProtocol.toHex(frame),
            running = true,
            commandTimedOut = timedOut,
        )
    }

    override fun close() {
        if (closed) return
        command = 0f to 0f
        executor.shutdown()
        try {
            executor.awaitTermination(500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        closed = true
        // Like the PC script: a few explicit stop frames before letting go of the port.
        val stopFrame = RobotProtocol.encode(0f, 0f)
        repeat(5) {
            try {
                link.write(stopFrame)
            } catch (_: Exception) {
            }
            Thread.sleep(20)
        }
        try {
            link.close()
        } catch (_: Exception) {
        }
        _stats.value = _stats.value.copy(running = false, v = 0f, w = 0f)
    }
}
