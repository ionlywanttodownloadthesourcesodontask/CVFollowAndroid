package com.cvfollow.android.control

import com.cvfollow.android.robot.BeaconHeading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DemoControllerTest {
    private val cam = FollowSettings(
        targetDistance = 1.5f, maxSpeed = 0.5f, maxTurn = 2f, turnGain = 3f, lostTimeoutMs = 600, maxAccel = 1f, maxTurnAccel = 10f,
    )
    private val audio = AudioFollowSettings(maxTurn = 0.4f, turnGain = 1f, maxTurnAccel = 10f)

    private val sent = ArrayList<Pair<Float, Float>>()
    private val demo = DemoController { v, w -> sent += v to w }.apply { configure(cam, audio) }
    private val mode get() = demo.status.value.mode
    private val last get() = sent.last()

    /** Simulated time, ms. */
    private var t = 0L
    private val now get() = t * 1_000_000L

    private val locked = BeaconHeading.HAS_FIX or BeaconHeading.NEW or BeaconHeading.LOCKED
    private fun sound(deg: Float, flags: Int = locked) = BeaconHeading(1, flags, deg, deg, 0.9f, 20, 20, 800)
    private fun person(distance: Float, bearing: Float = 0f) = FollowTarget(1, distance, bearing)

    /** Runs [ms] of 30 Hz-ish frames and 10 Hz headings; null heading = no packets, frames = false = camera stalled. */
    private fun run(ms: Int, target: FollowTarget?, heading: BeaconHeading?, frames: Boolean = true) {
        repeat(ms / 25) { i ->
            t += 25
            if (heading != null && i % 4 == 0) demo.onHeading(heading, now)
            if (frames) demo.onCameraFrame(target, now)
        }
    }

    @Test
    fun stoppedNeverMoves() {
        run(1000, person(4f, 20f), sound(90f))
        assertEquals(DemoMode.STOPPED, mode)
        assertTrue(sent.all { it == 0f to 0f })
    }

    @Test
    fun orientSpinsTowardsTheSoundAndNeverDrives() {
        demo.startOrient()
        run(1000, person(4f), sound(90f)) // someone is visible, but nobody was chosen to follow
        assertEquals(DemoMode.MIC_ORIENT, mode)
        assertTrue(sent.all { it.first == 0f })
        assertEquals(-audio.maxTurn, last.second, 1e-4f) // right, at the microphone settings' limit
        run(1000, null, sound(1f)) // now facing it
        assertEquals(0f, last.second, 0f)
    }

    @Test
    fun cameraFollowsWithCameraSettingsAndIgnoresTheSound() {
        demo.startFollowing()
        run(1500, person(4f, 10f), sound(270f)) // person ahead-right, sound to the left
        assertEquals(DemoMode.CAMERA, mode)
        val (v, w) = FollowController.desired(person(4f, 10f), cam)
        assertEquals(v, last.first, 1e-4f)
        assertEquals(w, last.second, 1e-4f)
    }

    @Test
    fun losingTheTargetHandsOverToTheMicrophoneThenBack() {
        demo.startFollowing()
        run(1500, person(4f), sound(90f))
        val cruising = last.first
        assertTrue(cruising > 0.4f)

        run(500, null, sound(90f)) // shorter than the 600 ms timeout: hold
        assertEquals(DemoMode.CAMERA, mode)

        sent.clear()
        run(1500, null, sound(90f))
        assertEquals(DemoMode.MIC_REACQUIRE, mode)
        // Forward speed only ramps down, without jumps, and reaches zero; then it just spins right, gently.
        val speeds = sent.map { it.first }
        assertTrue(speeds.zipWithNext().all { (a, b) -> b <= a + 1e-5f && a - b < 0.05f })
        assertEquals(0f, last.first, 0f)
        assertEquals(-audio.maxTurn, last.second, 1e-4f)
        assertTrue(sent.all { abs(it.second) <= audio.maxTurn + 1e-5f })

        run(25, person(3f, -5f), sound(90f)) // seen again: the camera takes over at once
        assertEquals(DemoMode.CAMERA, mode)
        run(1500, person(3f, -5f), sound(90f))
        assertTrue(last.first > 0f && last.second > 0f)
    }

    @Test
    fun fastCameraTurnIsCutToTheMicrophoneLimitOnHandover() {
        demo.startFollowing()
        run(1000, person(1.5f, 35f), null)
        assertTrue(last.second < -1f)
        run(1000, null, sound(90f))
        assertEquals(DemoMode.MIC_REACQUIRE, mode)
        assertEquals(-audio.maxTurn, last.second, 1e-4f)
    }

    @Test
    fun reacquireStaysStillWithoutAUsableSound() {
        demo.startFollowing()
        run(1000, person(4f), sound(90f))
        run(2500, null, null) // target gone and no heading packets
        assertEquals(DemoMode.MIC_REACQUIRE, mode)
        assertEquals(0f to 0f, last)
        run(1500, null, sound(90f, flags = BeaconHeading.HAS_FIX)) // packets, but not locked
        assertEquals(0f to 0f, last)
    }

    @Test
    fun headingsDontKeepCommandsAliveWhenTheCameraStalls() {
        demo.startFollowing()
        run(1000, person(4f), sound(90f))
        sent.clear()
        run(1000, null, sound(90f), frames = false)
        assertTrue(sent.isEmpty()) // nothing sent -> the drive loop's 500 ms timeout stops the robot
    }

    @Test
    fun reacquireStopsSpinningIfTheCameraStalls() {
        demo.startFollowing()
        run(1000, person(4f), sound(90f))
        run(1500, null, sound(90f))
        assertTrue(last.second < 0f)
        run(2500, null, sound(90f), frames = false)
        assertEquals(0f to 0f, last)
    }

    @Test
    fun stopIsImmediateAndSticks() {
        demo.startFollowing()
        run(1000, person(4f), sound(90f))
        demo.stop()
        assertEquals(0f to 0f, last)
        sent.clear()
        run(500, person(4f), sound(90f))
        assertEquals(DemoMode.STOPPED, mode)
        assertTrue(sent.all { it == 0f to 0f })
    }
}
