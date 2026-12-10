package com.cvfollow.android.control

import com.cvfollow.android.robot.BeaconHeading

/** Tuning for turning to face the audio beacon. Turn rates in rad/s. */
data class AudioFollowSettings(
    val maxTurn: Float = 0.6f,
    /** Turn rate per radian of angle to the sound (rad/s per rad). */
    val turnGain: Float = 1.0f,
    /** No turning while the sound is within this angle of straight ahead, degrees. */
    val deadbandDeg: Float = 5f,
    /** How fast turn rate may change, rad/s². */
    val maxTurnAccel: Float = 2.0f,
    /** Ignore headings below this quality (0..1). */
    val minQuality: Float = 0.3f,
    /** Only turn while the locator reports a stable lock. */
    val requireLock: Boolean = true,
    /** Ignore fixes older than this, ms. */
    val maxAgeMs: Int = 1000,
    /** Added to the beacon heading, degrees, to line the mic array's 0° up with the robot's front. */
    val headingOffsetDeg: Float = 0f,
    /** Flip clockwise/anticlockwise if the mic array is mounted mirrored. */
    val reverseDirection: Boolean = false,
    /** Keep turning this long after the last usable heading, then stop, ms. */
    val lostTimeoutMs: Int = 500,
) {
    /** The same controller as tag/person following, with forward speed fixed at zero: turn only. */
    fun toFollowSettings() = FollowSettings(
        targetDistance = 1f,
        distanceTolerance = 1f,
        maxSpeed = 0f,
        allowReverse = false,
        maxTurn = maxTurn,
        distanceGain = 0f,
        turnGain = turnGain,
        angleDeadbandDeg = deadbandDeg,
        tagId = -1,
        lostTimeoutMs = lostTimeoutMs,
        maxAccel = 1f,
        maxTurnAccel = maxTurnAccel,
    )
}

/** Turns beacon heading packets into turn-only targets for [FollowController]. */
object AudioAlign {

    /**
     * Angle from the robot's front to the sound, -180..180 degrees, positive = to the right.
     * The beacon's 0° is straight ahead and its angles grow clockwise (seen from above).
     */
    fun relativeAngle(h: BeaconHeading, s: AudioFollowSettings): Float {
        var a = h.headingDeg + s.headingOffsetDeg
        if (s.reverseDirection) a = -a
        a %= 360f
        if (a > 180f) a -= 360f
        if (a <= -180f) a += 360f
        return a
    }

    /** Why this heading shouldn't be acted on, or null if it's usable. */
    fun rejectReason(h: BeaconHeading, s: AudioFollowSettings): String? = when {
        h.micFault -> "mic fault (mic array or locator failed to start)"
        !h.hasFix -> "no fix yet"
        h.ageMs == null || h.ageMs > s.maxAgeMs -> "fix too old"
        h.quality < s.minQuality -> "quality too low"
        s.requireLock && !h.locked -> "not locked yet"
        else -> null
    }

    /** A target to turn towards (distance is a dummy: forward speed is zero), or null if unusable. */
    fun target(h: BeaconHeading, s: AudioFollowSettings): FollowTarget? =
        if (rejectReason(h, s) == null) FollowTarget(id = 0, distance = 1f, bearingDeg = relativeAngle(h, s)) else null
}
