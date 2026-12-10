package com.cvfollow.android.control

import com.cvfollow.android.robot.BeaconHeading
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Who is steering the robot in the combined camera + microphone demo. */
enum class DemoMode(val label: String, val detail: String) {
    STOPPED("STOPPED", "Not moving"),
    MIC_ORIENT("MICROPHONE", "Turning to face the sound"),
    CAMERA("CAMERA", "Following the target"),
    MIC_REACQUIRE("MICROPHONE", "Target lost: turning to the sound to find them"),
}

data class DemoStatus(
    val mode: DemoMode = DemoMode.STOPPED,
    /** Last command, before any turn inversion: m/s and rad/s (positive = left). */
    val v: Float = 0f,
    val w: Float = 0f,
)

/**
 * Switches between following a person by camera and turning towards a sound by microphone, and is
 * the only thing that commands the robot in the demo.
 *
 *  - [startOrient]: microphone only, spin in place towards the sound (before a target is chosen).
 *  - [startFollowing]: follow the target by camera. Once the camera has had no usable target for
 *    longer than the camera settings' lostTimeoutMs, the microphone takes over: the robot stops
 *    driving and spins towards the sound until the camera has the target again.
 *
 * Camera control uses the camera settings, microphone control the (gentler) audio settings.
 * [onCameraFrame] and [onHeading] come from different threads; everything, including [send], runs
 * under one lock, so no command computed before [stop] can be sent after it.
 */
class DemoController(private val send: (v: Float, w: Float) -> Unit) {
    private val camera = FollowController()
    private val mic = FollowController()
    private var audioSettings = AudioFollowSettings()

    private var mode = DemoMode.STOPPED
    private var v = 0f
    private var w = 0f
    private var heading: BeaconHeading? = null
    private var headingAtNs = 0L
    private var frameAtNs: Long? = null

    private val _status = MutableStateFlow(DemoStatus())
    val status: StateFlow<DemoStatus> = _status.asStateFlow()

    @Synchronized
    fun configure(cameraSettings: FollowSettings, audio: AudioFollowSettings) {
        camera.settings = cameraSettings
        audioSettings = audio
        // Any forward speed left over from camera driving ramps down at the camera's own rate.
        mic.settings = audio.toFollowSettings().copy(maxAccel = cameraSettings.maxAccel)
    }

    /** Spin in place towards the sound; never drives. */
    @Synchronized
    fun startOrient() {
        mic.startFrom(v, w)
        mode = DemoMode.MIC_ORIENT
        publish()
    }

    /** Follow the target by camera, falling back to the microphone when it is lost. */
    @Synchronized
    fun startFollowing() {
        camera.startFrom(v, w)
        mode = DemoMode.CAMERA
        publish()
    }

    @Synchronized
    fun stop() {
        mode = DemoMode.STOPPED
        camera.reset()
        mic.reset()
        command(0f, 0f)
    }

    /** A processed camera frame; [target] is null if the chosen person has no usable position in it. */
    @Synchronized
    fun onCameraFrame(target: FollowTarget?, nowNs: Long) {
        frameAtNs = nowNs
        when (mode) {
            DemoMode.STOPPED -> command(0f, 0f)
            DemoMode.MIC_ORIENT -> steerByMic(nowNs)
            DemoMode.CAMERA -> steerByCamera(target, nowNs)
            DemoMode.MIC_REACQUIRE -> if (target != null) {
                camera.startFrom(v, w)
                mode = DemoMode.CAMERA
                steerByCamera(target, nowNs)
            } else {
                steerByMic(nowNs)
            }
        }
    }

    /** A heading packet from the microphone array. */
    @Synchronized
    fun onHeading(h: BeaconHeading, nowNs: Long) {
        heading = h
        headingAtNs = nowNs
        // While the camera steers (or the robot is stopped) headings are only remembered. Not
        // sending anything here also lets the drive loop's timeout stop the robot if frames stall.
        if (mode == DemoMode.MIC_ORIENT || mode == DemoMode.MIC_REACQUIRE) steerByMic(nowNs)
    }

    private fun steerByCamera(target: FollowTarget?, nowNs: Long) {
        val o = camera.update(target, nowNs)
        if (o.state == FollowState.LOST || o.state == FollowState.NO_TAG) {
            mic.startFrom(v, w)
            mode = DemoMode.MIC_REACQUIRE
            steerByMic(nowNs)
        } else {
            command(o.v, o.w)
        }
    }

    private fun steerByMic(nowNs: Long) {
        // Searching only makes sense while the camera is running and could recognise the target.
        val frame = frameAtNs
        val cameraAlive = frame != null && nowNs - frame <= CAMERA_ALIVE_NS
        val h = heading?.takeIf { nowNs - headingAtNs <= HEADING_FRESH_NS }
        val usable = h != null && (mode == DemoMode.MIC_ORIENT || cameraAlive)
        val o = mic.update(if (usable) AudioAlign.target(h!!, audioSettings) else null, nowNs)
        command(o.v, o.w)
    }

    private fun command(newV: Float, newW: Float) {
        v = newV
        w = newW
        send(v, w)
        publish()
    }

    private fun publish() {
        _status.value = DemoStatus(mode, v, w)
    }

    companion object {
        /** Heading packets arrive every 100 ms; older than this means they have stopped. */
        const val HEADING_FRESH_NS = 300_000_000L
        const val CAMERA_ALIVE_NS = 500_000_000L
    }
}
