package com.cvfollow.android.vision

import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Where the target person is relative to the camera. Forward = 0° heading. */
data class TargetPosition(
    /** Straight-line distance, metres. */
    val distance: Float,
    /** Angle from straight ahead, degrees; positive = to the right. */
    val headingDeg: Float,
    /** Distance straight ahead, metres. */
    val forward: Float,
    /** Sideways offset, metres; positive = to the right. */
    val lateral: Float,
    /** Torso length used this frame, pixels. */
    val torsoPx: Float,
)

/** Torso measurements from pose keypoints. */
object Torso {
    /**
     * Shoulder-to-hip length in pixels: left side and right side measured separately, the longer
     * one used (turning or leaning only makes a side look shorter, i.e. farther, so the longer
     * side is the nearer, more accurate reading). Null if neither side is confidently visible.
     */
    fun lengthPx(p: PoseDetection, minConfidence: Float = 0.5f): Float? {
        fun side(shoulder: Int, hip: Int): Float? =
            if (p.kc(shoulder) >= minConfidence && p.kc(hip) >= minConfidence) {
                hypot(p.kx(shoulder) - p.kx(hip), p.ky(shoulder) - p.ky(hip))
            } else {
                null
            }
        val l = side(Coco.LEFT_SHOULDER, Coco.LEFT_HIP)
        val r = side(Coco.RIGHT_SHOULDER, Coco.RIGHT_HIP)
        return when {
            l != null && r != null -> max(l, r)
            else -> l ?: r
        }
    }

    /** Horizontal centre of the torso (mean of visible shoulders and hips), else of the box. */
    fun centerX(p: PoseDetection, minConfidence: Float = 0.5f): Float {
        val xs = listOf(Coco.LEFT_SHOULDER, Coco.RIGHT_SHOULDER, Coco.LEFT_HIP, Coco.RIGHT_HIP)
            .filter { p.kc(it) >= minConfidence }
            .map { p.kx(it) }
        return if (xs.isEmpty()) (p.x1 + p.x2) / 2 else xs.average().toFloat()
    }
}

/**
 * Distance and heading to one person, calibrated once: at selection the person stands at
 * [referenceDistance] and their torso measures [referencePx]. Afterwards
 * distance = referenceDistance × referencePx / torsoPx (apparent size is inversely proportional to
 * distance), smoothed with a median of the last few frames.
 */
class TargetRanger(val referencePx: Float, val referenceDistance: Float, private val window: Int = 5) {
    private val recent = ArrayDeque<Float>()

    /**
     * Position of [p] this frame, or null if its torso isn't visible. [fx] and [cx] are the camera's
     * focal length and optical centre (x) in the same pixels as [p].
     */
    fun update(p: PoseDetection, fx: Float, cx: Float): TargetPosition? {
        val torso = Torso.lengthPx(p) ?: return null
        recent.addLast(referenceDistance * referencePx / torso)
        while (recent.size > window) recent.removeFirst()
        val distance = recent.sorted()[recent.size / 2]

        val heading = atan((Torso.centerX(p) - cx) / fx)
        return TargetPosition(
            distance = distance,
            headingDeg = Math.toDegrees(heading.toDouble()).toFloat(),
            forward = distance * cos(heading),
            lateral = distance * sin(heading),
            torsoPx = torso,
        )
    }
}
