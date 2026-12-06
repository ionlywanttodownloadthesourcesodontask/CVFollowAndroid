package com.cvfollow.android.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TargetRangerTest {

    /** A person whose left and right torso sides are [left] and [right] px long, centred at [cx]. */
    private fun person(left: Float, right: Float, cx: Float = 640f, conf: Float = 0.9f): PoseDetection {
        val kp = FloatArray(3 * Coco.NUM_KEYPOINTS)
        fun set(i: Int, x: Float, y: Float) { kp[3 * i] = x; kp[3 * i + 1] = y; kp[3 * i + 2] = conf }
        set(Coco.LEFT_SHOULDER, cx - 20, 100f)
        set(Coco.LEFT_HIP, cx - 20, 100f + left)
        set(Coco.RIGHT_SHOULDER, cx + 20, 100f)
        set(Coco.RIGHT_HIP, cx + 20, 100f + right)
        return PoseDetection(cx - 50, 50f, cx + 50, 500f, 0.9f, kp)
    }

    @Test
    fun usesTheLongerTorsoSide() {
        assertEquals(120f, Torso.lengthPx(person(100f, 120f))!!, 1e-4f)
        assertNull(Torso.lengthPx(person(100f, 120f, conf = 0.2f)))
    }

    @Test
    fun distanceScalesInverselyWithTorsoSize() {
        val r = TargetRanger(referencePx = 150f, referenceDistance = 1.5f, window = 1)
        assertEquals(1.5f, r.update(person(150f, 150f), 1000f, 640f)!!.distance, 1e-4f)
        assertEquals(3.0f, r.update(person(75f, 75f), 1000f, 640f)!!.distance, 1e-4f)
        assertEquals(1.0f, r.update(person(225f, 200f), 1000f, 640f)!!.distance, 1e-4f)
    }

    @Test
    fun headingAndOffsets() {
        val r = TargetRanger(referencePx = 100f, referenceDistance = 2f, window = 1)
        // Torso centre one focal length right of the optical centre -> 45° right.
        val p = r.update(person(100f, 100f, cx = 1640f), 1000f, 640f)!!
        assertEquals(45f, p.headingDeg, 1e-3f)
        assertEquals(2f * 0.70711f, p.forward, 1e-3f)
        assertEquals(2f * 0.70711f, p.lateral, 1e-3f)
        val left = r.update(person(100f, 100f, cx = 140f), 1000f, 640f)!!
        assertEquals(-26.565f, left.headingDeg, 1e-2f)
        assertEquals(true, left.lateral < 0f)
    }

    @Test
    fun medianRejectsASingleBadFrame() {
        val r = TargetRanger(referencePx = 100f, referenceDistance = 2f, window = 5)
        repeat(4) { r.update(person(100f, 100f), 1000f, 640f) }
        val spike = r.update(person(20f, 20f), 1000f, 640f)!! // one frame reading 10 m
        assertEquals(2f, spike.distance, 1e-4f)
    }
}
