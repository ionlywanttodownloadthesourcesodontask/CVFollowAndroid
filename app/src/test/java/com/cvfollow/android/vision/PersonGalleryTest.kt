package com.cvfollow.android.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersonGalleryTest {
    private fun unit(vararg v: Float) = PersonGallery.normalize(v)
    private val alice = unit(1f, 0f, 0f, 0f)
    private val bob = unit(0f, 1f, 0f, 0f)
    private val aliceTurned = unit(0.85f, 0.2f, 0.4f, 0f) // similar to alice (~0.89), not to bob
    private val boxL = floatArrayOf(100f, 100f, 200f, 400f)
    private val boxR = floatArrayOf(500f, 100f, 600f, 400f)

    /** Runs [frames] frames with the same people and returns the last result. */
    private fun PersonGallery.run(frames: Int, boxes: List<FloatArray>, feats: List<FloatArray?>): List<PersonId> {
        var r = emptyList<PersonId>()
        repeat(frames) { r = assign(boxes, feats) }
        return r
    }

    @Test
    fun newPersonGetsIdAfterFiveFrames() {
        val g = PersonGallery()
        val first = g.assign(listOf(boxL), listOf(alice))
        assertNull(first[0].id)
        assertEquals(1, first[0].pendingFrames)
        val r = g.run(4, listOf(boxL), listOf(alice))
        assertEquals(1, r[0].id)
    }

    @Test
    fun personKeepsIdAfterLeavingAndComingBackElsewhere() {
        val g = PersonGallery()
        g.run(5, listOf(boxL), listOf(alice))
        g.run(5, emptyList(), emptyList()) // out of view
        val back = g.assign(listOf(boxR), listOf(aliceTurned)) // other side, slightly different view
        assertEquals(1, back[0].id)
    }

    @Test
    fun twoPeopleGetDifferentIdsAndKeepThem() {
        val g = PersonGallery()
        val r = g.run(5, listOf(boxL, boxR), listOf(alice, bob))
        assertNotEquals(r[0].id, r[1].id)
        // Swap places: identity follows appearance, not position.
        val swapped = g.assign(listOf(boxL, boxR), listOf(bob, alice))
        assertEquals(r[1].id, swapped[0].id)
        assertEquals(r[0].id, swapped[1].id)
    }

    @Test
    fun anIdGoesToAtMostOnePersonPerFrame() {
        val g = PersonGallery()
        g.run(5, listOf(boxL), listOf(alice))
        val r = g.assign(listOf(boxL, boxR), listOf(alice, aliceTurned))
        assertEquals(1, r[0].id) // exact match in the same place wins
        assertNull(r[1].id) // the look-alike waits as a pending new person
    }

    @Test
    fun tooSmallPeopleStayUnknownAndResetClears() {
        val g = PersonGallery()
        g.run(5, listOf(boxL), listOf(alice))
        assertNull(g.assign(listOf(boxL), listOf(null))[0].id)
        g.reset()
        assertEquals(emptyList<Int>(), g.knownIds)
    }
}
