package com.cvfollow.android.control

import com.cvfollow.android.vision.TagDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowControllerTest {
    private val s = FollowSettings() // target 1.0 m, max 0.15 m/s, max turn 0.6 rad/s
    private val ms = 1_000_000L

    private fun target(distance: Float, bearing: Float = 0f) = FollowTarget(0, distance, bearing)

    @Test
    fun atTargetAndCentredMeansStill() {
        val (v, w) = FollowController.desired(target(1.02f, 1f), s)
        assertEquals(0f, v, 0f)
        assertEquals(0f, w, 0f)
    }

    @Test
    fun tooFarDrivesForwardCappedAtMaxSpeed() {
        val (v, _) = FollowController.desired(target(3f), s)
        assertEquals(s.maxSpeed, v, 1e-6f)
        val (vSmall, _) = FollowController.desired(target(1.15f), s)
        assertEquals(0.8f * (0.15f - 0.05f), vSmall, 1e-6f) // gain × (error − tolerance)
    }

    @Test
    fun tooCloseBacksUpOnlyIfAllowed() {
        assertTrue(FollowController.desired(target(0.5f), s).first < 0f)
        assertEquals(0f, FollowController.desired(target(0.5f), s.copy(allowReverse = false)).first, 0f)
    }

    @Test
    fun tagToTheRightTurnsRight() {
        val (_, w) = FollowController.desired(target(1f, 10f), s)
        assertTrue("w=$w", w < 0f)
        val (_, wLeft) = FollowController.desired(target(1f, -10f), s)
        assertEquals(-w, wLeft, 1e-6f)
        assertEquals(-s.maxTurn, FollowController.desired(target(1f, 60f), s).second, 1e-6f)
    }

    @Test
    fun farOffToTheSideTurnsWithoutDriving() {
        val (v, w) = FollowController.desired(target(3f, 35f), s)
        assertEquals(0f, v, 0f)
        assertTrue(w < 0f)
    }

    @Test
    fun speedRampsUpAtMaxAccel() {
        val c = FollowController(s)
        c.update(target(3f), 0)
        val out = c.update(target(3f), 100 * ms) // 0.1 s at 0.5 m/s² -> 0.05 m/s
        assertEquals(0.05f, out.v, 1e-5f)
        var o = out
        for (i in 2..20) o = c.update(target(3f), i * 100 * ms)
        assertEquals(s.maxSpeed, o.v, 1e-5f)
    }

    @Test
    fun holdsBrieflyThenStopsWhenTagLost() {
        val c = FollowController(s.copy(maxAccel = 100f, maxTurnAccel = 100f))
        c.update(target(3f), 0)
        c.update(target(3f), 100 * ms)
        val holding = c.update(null, 300 * ms)
        assertEquals(FollowState.HOLDING, holding.state)
        assertEquals(s.maxSpeed, holding.v, 1e-5f)
        val lost = c.update(null, 600 * ms) // 500 ms since last seen > 400 ms timeout
        assertEquals(FollowState.LOST, lost.state)
        assertEquals(0f, lost.v, 0f)
        assertNull(lost.target)
    }

    @Test
    fun noTagEverMeansNoMotion() {
        val c = FollowController(s)
        val out = c.update(null, 0)
        assertEquals(FollowState.NO_TAG, out.state)
        assertEquals(0f, out.v, 0f)
        assertEquals(0f, out.w, 0f)
    }

    private fun detection(id: Int, tx: Float, tz: Float) = TagDetection(
        id = id, hamming = 0, decisionMargin = 50f, corners = FloatArray(8), centerX = 0f, centerY = 0f,
        rotation = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), tx = tx, ty = 0f, tz = tz, poseError = 0f,
    )

    @Test
    fun selectsNearestOrRequestedTag() {
        val dets = listOf(detection(3, 0f, 2f), detection(7, 0.5f, 1f))
        val nearest = selectTarget(dets, 0, -1)!!
        assertEquals(7, nearest.id)
        // tx 0.5, tz 1 -> about 26.6° right, horizontal distance sqrt(1.25)
        assertEquals(26.565f, nearest.bearingDeg, 0.01f)
        assertEquals(1.1180f, nearest.distance, 0.001f)
        assertEquals(3, selectTarget(dets, 0, 3)!!.id)
        assertNull(selectTarget(dets, 0, 9))
    }
}
