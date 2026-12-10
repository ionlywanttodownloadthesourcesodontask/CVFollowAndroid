package com.cvfollow.android.control

import com.cvfollow.android.vision.TagDetection
import com.cvfollow.android.vision.bearing
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sign

/** Tuning for tag following. Speeds in m/s, turn rates in rad/s. */
data class FollowSettings(
    /** Distance to keep from the tag, metres. */
    val targetDistance: Float = 1.0f,
    /** No forward/back motion while within this much of the target distance. */
    val distanceTolerance: Float = 0.05f,
    val maxSpeed: Float = 0.15f,
    /** Back away when the tag is closer than the target distance. */
    val allowReverse: Boolean = true,
    val maxTurn: Float = 0.6f,
    /** Forward speed per metre of distance error (m/s per m). */
    val distanceGain: Float = 0.8f,
    /** Turn rate per radian of angle to the tag (rad/s per rad). */
    val turnGain: Float = 1.5f,
    /** No turning while the tag is within this angle of centre, degrees. */
    val angleDeadbandDeg: Float = 2f,
    /** Only follow this tag ID; -1 = follow the nearest tag of any ID. */
    val tagId: Int = -1,
    /** Keep the last command this long after losing the tag, then stop, ms. */
    val lostTimeoutMs: Int = 400,
    /** How fast speed may change, m/s². Smooths starts and stops. */
    val maxAccel: Float = 0.5f,
    /** How fast turn rate may change, rad/s². */
    val maxTurnAccel: Float = 3.0f,
)

/** The tag being followed, as seen from the camera (upright landscape view). */
data class FollowTarget(
    val id: Int,
    /** Horizontal distance to the tag, metres (ignores height difference). */
    val distance: Float,
    /** Angle to the tag, degrees; positive = to the right. */
    val bearingDeg: Float,
)

enum class FollowState(val label: String) {
    NO_TAG("No tag seen yet"),
    TRACKING("Tracking"),
    HOLDING("Tag briefly lost: holding"),
    LOST("Tag lost: stopped"),
}

data class FollowOutput(
    /** Forward speed to send, m/s. */
    val v: Float = 0f,
    /** Turn rate to send, rad/s; positive = turn left. */
    val w: Float = 0f,
    val state: FollowState = FollowState.NO_TAG,
    val target: FollowTarget? = null,
    /** Measured minus target distance, metres; positive = too far. */
    val distanceError: Float? = null,
    /** Time since the tag was last seen, ms. */
    val tagAgeMs: Long? = null,
)

/** Picks the tag to follow: the nearest one, or the nearest with [tagId] if it is not -1. */
fun selectTarget(detections: List<TagDetection>, rotationDegrees: Int, tagId: Int): FollowTarget? =
    detections
        .filter { tagId < 0 || it.id == tagId }
        .map { d ->
            val b = d.bearing(rotationDegrees)
            // tz is the distance straight ahead; dividing by cos(bearing) adds the sideways part.
            val horizontal = d.tz / cos(Math.toRadians(b.horizontalDeg.toDouble())).toFloat()
            FollowTarget(d.id, horizontal, b.horizontalDeg)
        }
        .filter { it.distance.isFinite() && it.distance > 0f }
        .minByOrNull { it.distance }

/**
 * Turns tag observations into drive commands: drive to hold [FollowSettings.targetDistance],
 * turn to keep the tag centred. Call [update] once per camera frame (with null when no tag is
 * seen). Output is rate-limited so the robot starts and stops smoothly.
 */
class FollowController(@Volatile var settings: FollowSettings = FollowSettings()) {
    private var lastTarget: FollowTarget? = null
    private var lastSeenNs: Long? = null
    private var lastUpdateNs: Long? = null
    private var v = 0f
    private var w = 0f

    /** Forget everything and output zero; call when following starts or stops. */
    @Synchronized
    fun reset() = startFrom(0f, 0f)

    /**
     * Forget the target but carry on from the robot's current command, so taking over from another
     * controller ramps smoothly instead of jumping. The turn rate is kept within this controller's
     * own limit straight away.
     */
    @Synchronized
    fun startFrom(currentV: Float, currentW: Float) {
        lastTarget = null
        lastSeenNs = null
        lastUpdateNs = null
        v = currentV
        w = currentW.coerceIn(-settings.maxTurn, settings.maxTurn)
    }

    @Synchronized
    fun update(target: FollowTarget?, nowNs: Long): FollowOutput {
        val s = settings
        val dt = lastUpdateNs?.let { ((nowNs - it) / 1e9f).coerceIn(0f, 0.2f) } ?: 0f
        lastUpdateNs = nowNs
        if (target != null) {
            lastTarget = target
            lastSeenNs = nowNs
        }
        val ageMs = lastSeenNs?.let { (nowNs - it) / 1_000_000 }
        val fresh = ageMs != null && ageMs <= s.lostTimeoutMs
        val state = when {
            target != null -> FollowState.TRACKING
            fresh -> FollowState.HOLDING
            lastSeenNs != null -> FollowState.LOST
            else -> FollowState.NO_TAG
        }

        val (wantV, wantW) = if (fresh) desired(lastTarget!!, s) else 0f to 0f
        v = approach(v, wantV, s.maxAccel * dt)
        w = approach(w, wantW, s.maxTurnAccel * dt)

        val shown = if (fresh) lastTarget else null
        return FollowOutput(v, w, state, shown, shown?.let { it.distance - s.targetDistance }, ageMs)
    }

    companion object {
        /** Beyond this angle the robot only turns; forward speed fades out towards it. */
        const val ALIGN_ANGLE_DEG = 30f

        /** Command for a target, before rate limiting. */
        fun desired(t: FollowTarget, s: FollowSettings): Pair<Float, Float> {
            val err = t.distance - s.targetDistance
            var v = if (abs(err) <= s.distanceTolerance) {
                0f
            } else {
                s.distanceGain * (err - sign(err) * s.distanceTolerance)
            }
            v = v.coerceIn(if (s.allowReverse) -s.maxSpeed else 0f, s.maxSpeed)
            // Turn first when the tag is far off to the side.
            v *= (1f - abs(t.bearingDeg) / ALIGN_ANGLE_DEG).coerceIn(0f, 1f)

            val angle = t.bearingDeg
            var w = if (abs(angle) <= s.angleDeadbandDeg) {
                0f
            } else {
                // Tag to the right (positive angle) -> turn right (negative w).
                -s.turnGain * Math.toRadians((angle - sign(angle) * s.angleDeadbandDeg).toDouble()).toFloat()
            }
            w = w.coerceIn(-s.maxTurn, s.maxTurn)
            return v to w
        }

        private fun approach(current: Float, target: Float, maxStep: Float): Float =
            current + (target - current).coerceIn(-maxStep, maxStep)
    }
}
