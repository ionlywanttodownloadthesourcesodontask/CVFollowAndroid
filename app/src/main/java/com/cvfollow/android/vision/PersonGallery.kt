package com.cvfollow.android.vision

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class GallerySettings(
    /** Appearance similarity (cosine, -1..1) needed to say "this is person N". */
    val matchThreshold: Float = 0.50f,
    /** Added to an ID's score for the box that overlaps where that ID was last frame. */
    val continuityBonus: Float = 0.10f,
    val continuityIou: Float = 0.3f,
    /** An unknown person must be seen this many frames in a row before getting a new ID. */
    val framesToCreateId: Int = 5,
    /** Appearance samples kept per ID (different angles/moments). */
    val maxSamplesPerId: Int = 20,
    /** Add a new sample to a matched ID at most this often. */
    val sampleEveryFrames: Int = 10,
)

/** The ID decision for one person in a frame. */
data class PersonId(
    /** Assigned ID, or null while unknown (pending or too small to recognise). */
    val id: Int?,
    /** Best appearance similarity to a known ID (without the continuity bonus); NaN if none. */
    val similarity: Float,
    /** Frames seen so far while waiting for a new ID; 0 once an ID is assigned. */
    val pendingFrames: Int = 0,
)

/**
 * Gives each person a lasting numeric ID from their appearance features (e.g. OSNet), so the
 * same person keeps their ID after leaving and re-entering the view. Minimal by design: no motion
 * model, just appearance matching plus a small bonus for staying in the same place.
 */
class PersonGallery(@Volatile var settings: GallerySettings = GallerySettings()) {
    private class Identity(val id: Int, first: List<FloatArray>) {
        val samples = ArrayList(first)
        var lastBox: FloatArray? = null
        var lastFrame = -1L
        var framesSinceSample = 0
    }

    private class Pending(var box: FloatArray, val samples: MutableList<FloatArray>, var lastFrame: Long)

    private val identities = ArrayList<Identity>()
    private val pending = ArrayList<Pending>()
    private var nextId = 1
    private var frame = 0L

    val knownIds: List<Int> @Synchronized get() = identities.map { it.id }

    @Synchronized
    fun reset() {
        identities.clear()
        pending.clear()
        nextId = 1
    }

    /**
     * Assigns IDs for one frame. [boxes] are (x1, y1, x2, y2); [features] are appearance vectors
     * (any scale; they are normalised here) or null for people too small to recognise.
     */
    @Synchronized
    fun assign(boxes: List<FloatArray>, features: List<FloatArray?>): List<PersonId> {
        require(boxes.size == features.size)
        val s = settings
        frame++
        val feats = features.map { it?.let(::normalize) }
        val n = boxes.size

        // Raw similarity of each person to each identity: best over that identity's samples.
        val raw = Array(n) { i -> FloatArray(identities.size) { j -> feats[i]?.let { bestSim(it, identities[j].samples) } ?: Float.NaN } }
        // Candidate pairs with the continuity bonus, best first.
        val pairs = ArrayList<Triple<Int, Int, Float>>()
        for (i in 0 until n) {
            if (feats[i] == null) continue
            for (j in identities.indices) {
                val idn = identities[j]
                var score = raw[i][j]
                val lb = idn.lastBox
                if (lb != null && idn.lastFrame == frame - 1 && iou(boxes[i], lb) > s.continuityIou) score += s.continuityBonus
                if (score >= s.matchThreshold) pairs += Triple(i, j, score)
            }
        }
        pairs.sortByDescending { it.third }

        val result = arrayOfNulls<PersonId>(n)
        val usedIdentity = BooleanArray(identities.size)
        for ((i, j, _) in pairs) {
            if (result[i] != null || usedIdentity[j]) continue
            usedIdentity[j] = true
            val idn = identities[j]
            result[i] = PersonId(idn.id, raw[i][j])
            idn.lastBox = boxes[i]
            idn.lastFrame = frame
            idn.framesSinceSample++
            // Learn new angles, but skip near-duplicates.
            if (idn.framesSinceSample >= s.sampleEveryFrames && raw[i][j] < 0.95f) {
                if (idn.samples.size >= s.maxSamplesPerId) idn.samples.removeAt(1) // keep the first sample
                idn.samples += feats[i]!!
                idn.framesSinceSample = 0
            }
        }

        // Unmatched people: wait a few frames in roughly the same place before creating an ID.
        val stillPending = ArrayList<Pending>()
        for (i in 0 until n) {
            if (result[i] != null) continue
            val best = raw[i].filter { !it.isNaN() }.maxOrNull() ?: Float.NaN
            val f = feats[i]
            if (f == null) {
                result[i] = PersonId(null, best)
                continue
            }
            val p = pending.firstOrNull { it.lastFrame == frame - 1 && it !in stillPending && iou(it.box, boxes[i]) > s.continuityIou }
                ?: Pending(boxes[i], ArrayList(), frame)
            p.box = boxes[i]
            p.lastFrame = frame
            p.samples += f
            if (p.samples.size >= s.framesToCreateId) {
                val idn = Identity(nextId++, p.samples.takeLast(s.maxSamplesPerId))
                idn.lastBox = boxes[i]
                idn.lastFrame = frame
                identities += idn
                result[i] = PersonId(idn.id, best)
            } else {
                stillPending += p
                result[i] = PersonId(null, best, p.samples.size)
            }
        }
        pending.clear()
        pending += stillPending
        return result.map { it!! }
    }

    companion object {
        fun normalize(v: FloatArray): FloatArray {
            var sum = 0.0
            for (x in v) sum += x * x
            val inv = if (sum > 0) (1.0 / sqrt(sum)).toFloat() else 0f
            return FloatArray(v.size) { v[it] * inv }
        }

        fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            for (k in a.indices) s += a[k] * b[k]
            return s
        }

        private fun bestSim(f: FloatArray, samples: List<FloatArray>): Float = samples.maxOf { dot(f, it) }

        fun iou(a: FloatArray, b: FloatArray): Float {
            val ix = max(0f, min(a[2], b[2]) - max(a[0], b[0]))
            val iy = max(0f, min(a[3], b[3]) - max(a[1], b[1]))
            val inter = ix * iy
            val union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
            return if (union <= 0f) 0f else inter / union
        }
    }
}
