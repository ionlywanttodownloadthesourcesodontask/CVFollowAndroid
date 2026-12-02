package com.cvfollow.android.vision

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer

/** Everything known after processing one frame. */
data class TagFrameResult(
    val detections: List<TagDetection> = emptyList(),
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val rotationDegrees: Int = 0,
    /** Time spent detecting + estimating pose on the last frame. */
    val detectMs: Float = 0f,
    /** Frames processed per second, averaged over about a second. */
    val rateHz: Float = 0f,
    val intrinsics: Intrinsics? = null,
    val error: String? = null,
)

/**
 * Runs AprilTag detection on camera frames. [process] is called on the camera's analysis
 * thread; results are published to [result]. Settings can be changed from any thread.
 */
class TagPipeline : AutoCloseable {
    private val detector = AprilTagDetector()
    private val _result = MutableStateFlow(TagFrameResult())
    val result: StateFlow<TagFrameResult> = _result.asStateFlow()

    var detectorSettings: DetectorSettings
        get() = detector.settings
        set(value) { detector.settings = value }

    @Volatile
    var tagSizeMeters: Double = 0.15

    /** Camera model for a frame size. Replace it when the camera or its calibration changes. */
    @Volatile
    var intrinsicsProvider: (width: Int, height: Int) -> Intrinsics = { w, h -> defaultGuess(w, h) }

    /** Called on the analysis thread right after each frame's result is ready, e.g. to steer. */
    @Volatile
    var onResult: ((TagFrameResult) -> Unit)? = null

    @Volatile
    private var closed = false

    private var cachedKey: Triple<Int, Int, Any>? = null
    private var cachedIntrinsics: Intrinsics? = null
    private var windowStartNs = 0L
    private var framesInWindow = 0
    private var rateHz = 0f

    /** Processes one greyscale frame (pixel stride 1), e.g. the Y plane of a YUV_420_888 image. */
    fun process(yBuffer: ByteBuffer, width: Int, height: Int, rowStride: Int, rotationDegrees: Int) {
        if (closed) return
        val provider = intrinsicsProvider
        val key = Triple(width, height, provider as Any)
        val intrinsics = if (key == cachedKey) cachedIntrinsics!! else provider(width, height).also {
            cachedKey = key
            cachedIntrinsics = it
        }

        val start = System.nanoTime()
        val detections = try {
            detector.detect(yBuffer, width, height, rowStride, intrinsics, tagSizeMeters)
        } catch (e: Exception) {
            _result.value = _result.value.copy(error = "Detection failed: ${e.message}")
            return
        }
        val end = System.nanoTime()

        if (windowStartNs == 0L) windowStartNs = end
        framesInWindow++
        if (end - windowStartNs >= 1_000_000_000L) {
            rateHz = framesInWindow * 1e9f / (end - windowStartNs)
            framesInWindow = 0
            windowStartNs = end
        }

        val r = TagFrameResult(
            detections = detections,
            frameWidth = width,
            frameHeight = height,
            rotationDegrees = rotationDegrees,
            detectMs = (end - start) / 1e6f,
            rateHz = rateHz,
            intrinsics = intrinsics,
        )
        _result.value = r
        onResult?.invoke(r)
    }

    override fun close() {
        closed = true
        detector.close()
    }

    private companion object {
        fun defaultGuess(w: Int, h: Int): Intrinsics {
            val f = w / 2.0 / kotlin.math.tan(Math.toRadians(35.0))
            return Intrinsics(f, f, w / 2.0, h / 2.0)
        }
    }
}
