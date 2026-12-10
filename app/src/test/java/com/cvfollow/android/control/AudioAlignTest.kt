package com.cvfollow.android.control

import com.cvfollow.android.robot.BeaconHeading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioAlignTest {
    private val s = AudioFollowSettings()
    private val good = BeaconHeading.HAS_FIX or BeaconHeading.NEW or BeaconHeading.LOCKED

    private fun h(deg: Float, flags: Int = good, q: Float = 0.9f, age: Int? = 50) =
        BeaconHeading(1, flags, deg, deg, q, 20, age, 800)

    @Test
    fun anglesAreSignedAroundTheFront() {
        assertEquals(30f, AudioAlign.relativeAngle(h(30f), s), 1e-4f)
        assertEquals(-10f, AudioAlign.relativeAngle(h(350f), s), 1e-4f)
        assertEquals(180f, AudioAlign.relativeAngle(h(180f), s), 1e-4f)
        assertEquals(-179f, AudioAlign.relativeAngle(h(181f), s), 1e-4f)
    }

    @Test
    fun offsetAndReverse() {
        assertEquals(10f, AudioAlign.relativeAngle(h(350f), s.copy(headingOffsetDeg = 20f)), 1e-4f)
        assertEquals(-30f, AudioAlign.relativeAngle(h(30f), s.copy(reverseDirection = true)), 1e-4f)
    }

    @Test
    fun unusableHeadingsAreRejected() {
        assertNull(AudioAlign.target(h(30f, flags = good or BeaconHeading.MIC_FAULT), s))
        assertNull(AudioAlign.target(h(30f, flags = BeaconHeading.NEW), s)) // no fix
        assertNull(AudioAlign.target(h(30f, age = null), s))
        assertNull(AudioAlign.target(h(30f, age = 1500), s))
        assertNull(AudioAlign.target(h(30f, q = 0.1f), s))
        assertNull(AudioAlign.target(h(30f, flags = BeaconHeading.HAS_FIX), s)) // not locked
        assertNotNull(AudioAlign.target(h(30f, flags = BeaconHeading.HAS_FIX), s.copy(requireLock = false)))
    }

    @Test
    fun turnsTowardsTheSoundWithoutDriving() {
        val c = FollowController(s.copy(maxTurnAccel = 100f).toFollowSettings())
        c.update(AudioAlign.target(h(40f), s), 0)
        val right = c.update(AudioAlign.target(h(40f), s), 100_000_000)
        assertEquals(0f, right.v, 0f)
        assertTrue("w=${right.w}", right.w < 0f) // sound on the right -> turn right (clockwise)

        val c2 = FollowController(s.copy(maxTurnAccel = 100f).toFollowSettings())
        c2.update(AudioAlign.target(h(320f), s), 0)
        val left = c2.update(AudioAlign.target(h(320f), s), 100_000_000)
        assertEquals(0f, left.v, 0f)
        assertTrue("w=${left.w}", left.w > 0f)
    }

    @Test
    fun facingTheSoundMeansStill() {
        val c = FollowController(s.toFollowSettings())
        c.update(AudioAlign.target(h(2f), s), 0)
        val out = c.update(AudioAlign.target(h(2f), s), 100_000_000) // within the 5° deadband
        assertEquals(0f, out.v, 0f)
        assertEquals(0f, out.w, 0f)
    }
}
