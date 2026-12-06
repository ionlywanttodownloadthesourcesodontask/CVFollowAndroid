package com.cvfollow.android.vision

import org.junit.Assert.assertEquals
import org.junit.Test

class PoseDecoderTest {

    @Test
    fun letterboxFor720pInto640x384() {
        val lb = Letterbox.fit(1280, 720, 640, 384)
        assertEquals(0.5f, lb.scale, 1e-6f)
        assertEquals(0f, lb.padX, 0f)
        assertEquals(12f, lb.padY, 0f) // 360 high, centred in 384
        assertEquals(640f, lb.toFrameX(320f), 1e-4f)
        assertEquals(0f, lb.toFrameY(12f), 1e-4f)
    }

    /** Builds a [56][anchors] channels-first output with the given candidates. */
    private fun output(anchors: Int, vararg cands: Pair<Int, FloatArray>): FloatArray {
        val out = FloatArray(PoseDecoder.CHANNELS * anchors)
        for ((i, values) in cands) values.forEachIndexed { c, v -> out[c * anchors + i] = v }
        return out
    }

    private fun candidate(cx: Float, cy: Float, w: Float, h: Float, score: Float): FloatArray {
        val v = FloatArray(PoseDecoder.CHANNELS)
        v[0] = cx; v[1] = cy; v[2] = w; v[3] = h; v[4] = score
        for (k in 0 until 17) {
            v[5 + 3 * k] = cx
            v[6 + 3 * k] = cy
            v[7 + 3 * k] = 0.9f
        }
        return v
    }

    @Test
    fun decodesNormalisedCoordinatesBackToFramePixels() {
        val lb = Letterbox.fit(1280, 720, 640, 384)
        // Box centred in the input: 0.5, 0.5 normalised -> input (320, 192) -> frame (640, 360).
        val out = output(10, 3 to candidate(0.5f, 0.5f, 0.25f, 0.5f, 0.9f))
        val people = PoseDecoder.decode(out, 10, lb, normalized = true, scoreThreshold = 0.5f, iouThreshold = 0.6f)
        assertEquals(1, people.size)
        val p = people[0]
        assertEquals(640f - 160f, p.x1, 1e-3f) // input w 160 -> frame 320
        assertEquals(640f + 160f, p.x2, 1e-3f)
        assertEquals(360f - 192f, p.y1, 1e-3f) // input h 192 -> frame 384
        assertEquals(640f, p.kx(0), 1e-3f)
        assertEquals(360f, p.ky(16), 1e-3f)
        assertEquals(0.9f, p.kc(5), 1e-6f)
    }

    @Test
    fun pixelCoordinatesAreNotRescaled() {
        val lb = Letterbox.fit(1280, 720, 640, 384)
        val out = output(4, 0 to candidate(320f, 192f, 100f, 200f, 0.8f))
        val p = PoseDecoder.decode(out, 4, lb, normalized = false, scoreThreshold = 0.5f, iouThreshold = 0.6f).single()
        assertEquals(640f, (p.x1 + p.x2) / 2, 1e-3f)
        assertEquals(200f, p.x2 - p.x1, 1e-3f)
    }

    @Test
    fun thresholdAndNonMaximumSuppression() {
        val lb = Letterbox.fit(640, 384, 640, 384)
        val out = output(
            8,
            0 to candidate(100f, 100f, 50f, 100f, 0.9f),
            1 to candidate(102f, 101f, 50f, 100f, 0.8f), // overlaps #0 -> suppressed
            2 to candidate(400f, 200f, 50f, 100f, 0.7f), // separate person
            3 to candidate(500f, 200f, 50f, 100f, 0.3f), // below threshold
        )
        val people = PoseDecoder.decode(out, 8, lb, normalized = false, scoreThreshold = 0.5f, iouThreshold = 0.6f)
        assertEquals(listOf(0.9f, 0.7f), people.map { it.score })
    }
}
