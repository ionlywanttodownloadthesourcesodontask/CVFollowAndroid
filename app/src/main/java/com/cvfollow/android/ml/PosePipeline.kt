package com.cvfollow.android.ml

import android.content.Context
import androidx.camera.core.ImageProxy
import com.cvfollow.android.vision.ImagePrepNative
import com.cvfollow.android.vision.Letterbox
import com.cvfollow.android.vision.PoseDecoder
import com.cvfollow.android.vision.PoseDetection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface ModelStatus {
    data object NotLoaded : ModelStatus
    data object Loading : ModelStatus
    data class Ready(val backend: String, val inputWidth: Int, val inputHeight: Int, val anchors: Int, val loadMs: Long) : ModelStatus
    data class Failed(val message: String) : ModelStatus
}

data class PoseFrameResult(
    val people: List<PoseDetection> = emptyList(),
    /** Upright frame size the coordinates refer to. */
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val prepMs: Float = 0f,
    val inferMs: Float = 0f,
    val decodeMs: Float = 0f,
    /** Frames processed per second, averaged over about a second. */
    val rateHz: Float = 0f,
)

/**
 * Runs the pose model on camera frames. [process] is called on the camera's analysis thread;
 * the model is loaded there on the first frame (that takes a few seconds the first time, while
 * the NPU compiles the graph; later starts use the cache).
 */
class PosePipeline(private val context: Context, private val assetName: String) : AutoCloseable {
    private val _status = MutableStateFlow<ModelStatus>(ModelStatus.NotLoaded)
    val status: StateFlow<ModelStatus> = _status.asStateFlow()

    private val _result = MutableStateFlow(PoseFrameResult())
    val result: StateFlow<PoseFrameResult> = _result.asStateFlow()

    @Volatile var scoreThreshold = 0.5f
    @Volatile var iouThreshold = 0.6f

    @Volatile private var closed = false
    private var model: NpuPoseModel? = null
    private var windowStartNs = 0L
    private var framesInWindow = 0
    private var rateHz = 0f

    @Synchronized
    fun process(image: ImageProxy) {
        if (closed || _status.value is ModelStatus.Failed) return
        val m = model ?: load() ?: return

        val planes = image.planes
        val y = planes[0]
        val u = planes[1]
        val v = planes[2]
        if (y.pixelStride != 1) return
        val w = image.width
        val h = image.height
        val rot = ((image.imageInfo.rotationDegrees % 360) + 360) % 360
        val (uw, uh) = if (rot == 90 || rot == 270) h to w else w to h
        val lb = Letterbox.fit(uw, uh, m.inputWidth, m.inputHeight)

        val t0 = System.nanoTime()
        ImagePrepNative.yuvToRgbLetterbox(
            y.buffer, u.buffer, v.buffer, w, h, y.rowStride, u.rowStride, u.pixelStride, rot,
            m.input, m.inputWidth, m.inputHeight, lb.scale, lb.padX, lb.padY, ImagePrepNative.FILL,
        )
        val t1 = System.nanoTime()
        try {
            m.run()
        } catch (e: Throwable) {
            _status.value = ModelStatus.Failed("Inference failed: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        val t2 = System.nanoTime()
        // Ultralytics' TFLite export normally gives box/keypoint coordinates as fractions of the
        // input size; detect that rather than assume it.
        val normalized = looksNormalized(m.output, m.anchors)
        val people = PoseDecoder.decode(m.output, m.anchors, lb, normalized, scoreThreshold, iouThreshold)
        val t3 = System.nanoTime()

        if (windowStartNs == 0L) windowStartNs = t3
        framesInWindow++
        if (t3 - windowStartNs >= 1_000_000_000L) {
            rateHz = framesInWindow * 1e9f / (t3 - windowStartNs)
            framesInWindow = 0
            windowStartNs = t3
        }
        _result.value = PoseFrameResult(
            people, uw, uh, (t1 - t0) / 1e6f, (t2 - t1) / 1e6f, (t3 - t2) / 1e6f, rateHz,
        )
    }

    private fun load(): NpuPoseModel? {
        _status.value = ModelStatus.Loading
        val start = System.nanoTime()
        return try {
            NpuPoseModel(context, assetName).also {
                model = it
                _status.value = ModelStatus.Ready(
                    it.backendLabel, it.inputWidth, it.inputHeight, it.anchors, (System.nanoTime() - start) / 1_000_000,
                )
            }
        } catch (e: Throwable) {
            _status.value = ModelStatus.Failed(e.message ?: e.javaClass.simpleName)
            null
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        model?.close()
        model = null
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
