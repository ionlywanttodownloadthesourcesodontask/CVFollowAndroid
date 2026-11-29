package com.cvfollow.android.vision

import java.nio.ByteBuffer
import kotlin.math.atan2
import kotlin.math.sqrt

/** Tag families compiled into the app. [nativeId] must match apriltag_jni.c. */
enum class TagFamily(val nativeId: Int, val label: String) {
    TAG36H11(0, "tag36h11 (recommended)"),
    TAG25H9(1, "tag25h9"),
    TAG16H5(2, "tag16h5 (more false detections)"),
    TAG_STANDARD_41H12(3, "tagStandard41h12"),
}

/** Camera model for one frame size: focal lengths and optical centre in pixels, plus distortion. */
data class Intrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    /** Brown-Conrady coefficients in OpenCV order: k1, k2, p1, p2, k3. All zero = ideal lens. */
    val distortion: DoubleArray = DoubleArray(5),
) {
    override fun equals(other: Any?) = other is Intrinsics && fx == other.fx && fy == other.fy &&
        cx == other.cx && cy == other.cy && distortion.contentEquals(other.distortion)

    override fun hashCode() = listOf(fx, fy, cx, cy).hashCode() * 31 + distortion.contentHashCode()
}

/**
 * One detected tag. Pixel coordinates are in the camera frame as delivered (sensor orientation).
 * Pose is in the camera frame: x right, y down, z forward (also sensor orientation).
 */
data class TagDetection(
    val id: Int,
    val hamming: Int,
    val decisionMargin: Float,
    /** Corners as x0, y0, x1, y1, x2, y2, x3, y3. */
    val corners: FloatArray,
    val centerX: Float,
    val centerY: Float,
    /** Rotation, tag frame to camera frame, row-major 3×3. */
    val rotation: FloatArray,
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val poseError: Float,
) {
    /** Straight-line distance from camera to tag centre, metres. */
    val distance: Float get() = sqrt(tx * tx + ty * ty + tz * tz)
}

/** Direction to a tag as seen on the upright screen (accounts for how the frame is rotated). */
data class Bearing(
    /** Positive = tag is to the right of the camera's centre line. */
    val horizontalDeg: Float,
    /** Positive = tag is above the centre line. */
    val verticalDeg: Float,
    /** How far the tag is turned away from facing the camera, left/right. */
    val tagYawDeg: Float,
)

/** Converts a detection's pose into screen-upright angles, given the frame's rotation. */
fun TagDetection.bearing(rotationDegrees: Int): Bearing {
    // Rotate a camera-frame vector so x is screen-right and y is screen-down.
    fun upright(x: Float, y: Float): Pair<Float, Float> = when ((rotationDegrees % 360 + 360) % 360) {
        90 -> -y to x
        180 -> -x to -y
        270 -> y to -x
        else -> x to y
    }
    val (ux, uy) = upright(tx, ty)
    // Tag's z axis (third column of R) points out of the tag's back, away from the camera.
    val (nx, _) = upright(rotation[2], rotation[5])
    val nz = rotation[8]
    return Bearing(
        horizontalDeg = Math.toDegrees(atan2(ux, tz).toDouble()).toFloat(),
        verticalDeg = Math.toDegrees(atan2(-uy, tz).toDouble()).toFloat(),
        tagYawDeg = Math.toDegrees(atan2(nx, nz).toDouble()).toFloat(),
    )
}

/** Raw JNI calls into libapriltag. Use [AprilTagDetector] instead. */
object AprilTagNative {
    const val FLOATS_PER_DETECTION = 26

    init {
        System.loadLibrary("cvfollow_native")
    }

    @JvmStatic
    external fun create(family: Int, threads: Int, decimate: Float, sigma: Float, refineEdges: Boolean): Long

    @JvmStatic
    external fun destroy(handle: Long)

    @JvmStatic
    external fun detect(
        handle: Long,
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        tagSize: Double,
        fx: Double,
        fy: Double,
        cx: Double,
        cy: Double,
        distortion: DoubleArray?,
    ): FloatArray
}

data class DetectorSettings(
    val family: TagFamily = TagFamily.TAG36H11,
    /** Detect on an image this many times smaller: faster, but shorter range. Pose still uses full res. */
    val decimate: Float = 2f,
    val threads: Int = 4,
)

/**
 * Wraps a native AprilTag detector. Not thread-safe for concurrent [detect] calls; settings
 * changes take effect on the next [detect] call, on the calling thread.
 */
class AprilTagDetector : AutoCloseable {
    private var handle = 0L
    private var builtFor: DetectorSettings? = null
    private var closed = false

    @Volatile
    var settings = DetectorSettings()

    /**
     * Detects tags in a greyscale image held in a direct [ByteBuffer] (e.g. the Y plane of a
     * YUV_420_888 frame, pixel stride 1).
     */
    @Synchronized
    fun detect(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        intrinsics: Intrinsics,
        tagSizeMeters: Double,
    ): List<TagDetection> {
        if (closed) return emptyList()
        require(yBuffer.isDirect) { "Buffer must be direct" }
        require(yBuffer.capacity() >= rowStride.toLong() * (height - 1) + width) { "Buffer too small" }
        val s = settings
        if (handle == 0L || builtFor != s) {
            if (handle != 0L) AprilTagNative.destroy(handle)
            handle = AprilTagNative.create(s.family.nativeId, s.threads, s.decimate, 0f, true)
            builtFor = s
        }
        val raw = AprilTagNative.detect(
            handle, yBuffer, width, height, rowStride, tagSizeMeters,
            intrinsics.fx, intrinsics.fy, intrinsics.cx, intrinsics.cy,
            intrinsics.distortion.takeIf { d -> d.any { it != 0.0 } },
        )
        return parse(raw)
    }

    @Synchronized
    override fun close() {
        closed = true
        if (handle != 0L) AprilTagNative.destroy(handle)
        handle = 0L
        builtFor = null
    }

    private fun parse(raw: FloatArray): List<TagDetection> {
        val n = AprilTagNative.FLOATS_PER_DETECTION
        return (0 until raw.size / n).map { i ->
            val o = i * n
            TagDetection(
                id = raw[o].toInt(),
                hamming = raw[o + 1].toInt(),
                decisionMargin = raw[o + 2],
                corners = raw.copyOfRange(o + 3, o + 11),
                centerX = raw[o + 11],
                centerY = raw[o + 12],
                rotation = raw.copyOfRange(o + 13, o + 22),
                tx = raw[o + 22],
                ty = raw[o + 23],
                tz = raw[o + 24],
                poseError = raw[o + 25],
            )
        }
    }
}
