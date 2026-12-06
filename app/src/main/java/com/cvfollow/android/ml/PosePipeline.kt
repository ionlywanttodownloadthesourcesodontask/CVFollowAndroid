package com.cvfollow.android.ml

import android.content.Context
import androidx.camera.core.ImageProxy
import com.cvfollow.android.vision.GallerySettings
import com.cvfollow.android.vision.ImagePrepNative
import com.cvfollow.android.vision.Letterbox
import com.cvfollow.android.vision.PersonGallery
import com.cvfollow.android.vision.PersonId
import com.cvfollow.android.vision.PoseDecoder
import com.cvfollow.android.vision.PoseDetection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.min

sealed interface ModelStatus {
    data object NotLoaded : ModelStatus
    data object Loading : ModelStatus
    data class Ready(val backend: String, val description: String, val loadMs: Long) : ModelStatus
    data class Failed(val message: String) : ModelStatus
}

data class PoseFrameResult(
    val people: List<PoseDetection> = emptyList(),
    /** One entry per person in [people]. */
    val ids: List<PersonId> = emptyList(),
    /** Upright frame size the coordinates refer to. */
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val prepMs: Float = 0f,
    val inferMs: Float = 0f,
    val decodeMs: Float = 0f,
    /** Re-identification time for all people in the frame (crop + NPU + matching). */
    val reidMs: Float = 0f,
    /** Frames processed per second, averaged over about a second. */
    val rateHz: Float = 0f,
)

/**
 * Runs pose detection, then person re-identification, on camera frames. [process] is called on
 * the camera's analysis thread; the models are loaded there on the first frame (a few seconds
 * the first time while the NPU compiles them; later starts use the cache).
 */
class PosePipeline(
    private val context: Context,
    private val poseAsset: String,
    private val reidAsset: String,
) : AutoCloseable {
    private val _status = MutableStateFlow<ModelStatus>(ModelStatus.NotLoaded)
    val status: StateFlow<ModelStatus> = _status.asStateFlow()

    private val _result = MutableStateFlow(PoseFrameResult())
    val result: StateFlow<PoseFrameResult> = _result.asStateFlow()

    @Volatile var scoreThreshold = 0.5f
    @Volatile var iouThreshold = 0.6f

    /** People shorter than this (frame pixels) aren't re-identified: too few pixels to be reliable. */
    @Volatile var minReidHeightPx = 80f

    val gallery = PersonGallery()

    var gallerySettings: GallerySettings
        get() = gallery.settings
        set(value) { gallery.settings = value }

    @Volatile private var closed = false
    private var pose: NpuModel? = null
    private var reid: NpuModel? = null
    private var windowStartNs = 0L
    private var framesInWindow = 0
    private var rateHz = 0f

    @Synchronized
    fun process(image: ImageProxy) {
        if (closed || _status.value is ModelStatus.Failed) return
        if (pose == null && !load()) return
        val pm = pose!!
        val rm = reid!!

        val planes = image.planes
        val y = planes[0]
        val u = planes[1]
        val v = planes[2]
        if (y.pixelStride != 1) return
        val w = image.width
        val h = image.height
        val rot = ((image.imageInfo.rotationDegrees % 360) + 360) % 360
        val (uw, uh) = if (rot == 90 || rot == 270) h to w else w to h
        val lb = Letterbox.fit(uw, uh, pm.inputWidth, pm.inputHeight)
        val anchors = pm.outputShape[2]

        val t0 = System.nanoTime()
        ImagePrepNative.yuvToRgbLetterbox(
            y.buffer, u.buffer, v.buffer, w, h, y.rowStride, u.rowStride, u.pixelStride, rot,
            pm.input, pm.inputWidth, pm.inputHeight, lb.scale, lb.padX, lb.padY, ImagePrepNative.FILL,
        )
        val t1 = System.nanoTime()
        try {
            pm.run()
        } catch (e: Throwable) {
            _status.value = ModelStatus.Failed("Pose model failed: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        val t2 = System.nanoTime()
        val people = PoseDecoder.decode(pm.output, anchors, lb, looksNormalized(pm.output, anchors), scoreThreshold, iouThreshold)
        val t3 = System.nanoTime()

        // Appearance features for each person big enough to recognise.
        val boxes = people.map { p ->
            floatArrayOf(max(0f, p.x1), max(0f, p.y1), min(uw.toFloat(), p.x2), min(uh.toFloat(), p.y2))
        }
        val features = boxes.map { b ->
            if (b[3] - b[1] < minReidHeightPx || b[2] - b[0] < 8f) return@map null
            ImagePrepNative.yuvCropToRgb(
                y.buffer, u.buffer, v.buffer, w, h, y.rowStride, u.rowStride, u.pixelStride, rot,
                rm.input, rm.inputWidth, rm.inputHeight, b[0], b[1], b[2], b[3], ImagePrepNative.IMAGENET_MEAN_STD,
            )
            try {
                rm.run()
            } catch (e: Throwable) {
                _status.value = ModelStatus.Failed("Re-identification model failed: ${e.message ?: e.javaClass.simpleName}")
                return
            }
            rm.output.copyOf()
        }
        val ids = gallery.assign(boxes, features)
        val t4 = System.nanoTime()

        if (windowStartNs == 0L) windowStartNs = t4
        framesInWindow++
        if (t4 - windowStartNs >= 1_000_000_000L) {
            rateHz = framesInWindow * 1e9f / (t4 - windowStartNs)
            framesInWindow = 0
            windowStartNs = t4
        }
        _result.value = PoseFrameResult(
            people, ids, uw, uh, (t1 - t0) / 1e6f, (t2 - t1) / 1e6f, (t3 - t2) / 1e6f, (t4 - t3) / 1e6f, rateHz,
        )
    }

    private fun load(): Boolean {
        _status.value = ModelStatus.Loading
        val start = System.nanoTime()
        return try {
            val p = NpuModel(context, poseAsset)
            val r = try {
                NpuModel(context, reidAsset)
            } catch (e: Throwable) {
                p.close()
                throw e
            }
            pose = p
            reid = r
            _status.value = ModelStatus.Ready(
                p.backendLabel,
                "Pose ${p.inputWidth}×${p.inputHeight} · re-ID ${r.inputWidth}×${r.inputHeight} → ${r.output.size} features",
                (System.nanoTime() - start) / 1_000_000,
            )
            true
        } catch (e: Throwable) {
            _status.value = ModelStatus.Failed(e.message ?: e.javaClass.simpleName)
            false
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        pose?.close()
        reid?.close()
        pose = null
        reid = null
    }

    private companion object {
        /** True if the x centres (channel 0) are all within 0..~1. */
        fun looksNormalized(out: FloatArray, anchors: Int): Boolean {
            var maxX = 0f
            for (i in 0 until anchors) if (out[i] > maxX) maxX = out[i]
            return maxX <= 2f
        }
    }
}
