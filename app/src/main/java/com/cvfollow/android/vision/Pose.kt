package com.cvfollow.android.vision

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** COCO body keypoints, in the order YOLO-pose outputs them. */
object Coco {
    const val NUM_KEYPOINTS = 17
    val NAMES = listOf(
        "nose", "left eye", "right eye", "left ear", "right ear",
        "left shoulder", "right shoulder", "left elbow", "right elbow", "left wrist", "right wrist",
        "left hip", "right hip", "left knee", "right knee", "left ankle", "right ankle",
    )
    const val LEFT_SHOULDER = 5
    const val RIGHT_SHOULDER = 6
    const val LEFT_HIP = 11
    const val RIGHT_HIP = 12

    /** Bones to draw (same as Ultralytics' skeleton, 0-based). */
    val SKELETON = listOf(
        15 to 13, 13 to 11, 16 to 14, 14 to 12, 11 to 12, 5 to 11, 6 to 12, 5 to 6,
        5 to 7, 6 to 8, 7 to 9, 8 to 10, 1 to 2, 0 to 1, 0 to 2, 1 to 3, 2 to 4, 3 to 5, 4 to 6,
    )
}

/**
 * How a frame was fitted into the model input: scaled by [scale] (keeping aspect ratio) and
 * centred with padding [padX], [padY]. Frame = upright camera frame.
 */
data class Letterbox(
    val inputWidth: Int,
    val inputHeight: Int,
    val frameWidth: Int,
    val frameHeight: Int,
    val scale: Float,
    val padX: Float,
    val padY: Float,
) {
    fun toFrameX(inputX: Float) = (inputX - padX) / scale
    fun toFrameY(inputY: Float) = (inputY - padY) / scale

    companion object {
        fun fit(frameWidth: Int, frameHeight: Int, inputWidth: Int, inputHeight: Int): Letterbox {
            val s = min(inputWidth.toFloat() / frameWidth, inputHeight.toFloat() / frameHeight)
            val w = (frameWidth * s).roundToInt()
            val h = (frameHeight * s).roundToInt()
            return Letterbox(inputWidth, inputHeight, frameWidth, frameHeight, s, (inputWidth - w) / 2f, (inputHeight - h) / 2f)
        }
    }
}

/** One person. Coordinates are pixels in the upright camera frame. */
data class PoseDetection(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val score: Float,
    /** x, y, confidence for each of the 17 [Coco] keypoints. */
    val keypoints: FloatArray,
) {
    fun kx(i: Int) = keypoints[3 * i]
    fun ky(i: Int) = keypoints[3 * i + 1]
    fun kc(i: Int) = keypoints[3 * i + 2]
}

/**
 * Decodes YOLO-pose output: one tensor [1, 56, N] (channels first) holding for each of N
 * candidate boxes cx, cy, w, h, person score, then 17 × (x, y, visibility). Coordinates are
 * either in input pixels or normalised to 0..1 by the input size ([normalized]).
 */
object PoseDecoder {
    const val CHANNELS = 5 + 3 * Coco.NUM_KEYPOINTS

    fun decode(
        output: FloatArray,
        anchors: Int,
        letterbox: Letterbox,
        normalized: Boolean,
        scoreThreshold: Float,
        iouThreshold: Float,
        maxDetections: Int = 20,
    ): List<PoseDetection> {
        require(output.size >= CHANNELS * anchors) { "Output too small" }
        val sx = if (normalized) letterbox.inputWidth.toFloat() else 1f
        val sy = if (normalized) letterbox.inputHeight.toFloat() else 1f
        fun at(c: Int, i: Int) = output[c * anchors + i]

        val candidates = ArrayList<PoseDetection>()
        for (i in 0 until anchors) {
            val score = at(4, i)
            if (score < scoreThreshold) continue
            val cx = at(0, i) * sx
            val cy = at(1, i) * sy
            val w = at(2, i) * sx
            val h = at(3, i) * sy
            val kp = FloatArray(3 * Coco.NUM_KEYPOINTS)
            for (k in 0 until Coco.NUM_KEYPOINTS) {
                kp[3 * k] = letterbox.toFrameX(at(5 + 3 * k, i) * sx)
                kp[3 * k + 1] = letterbox.toFrameY(at(6 + 3 * k, i) * sy)
                kp[3 * k + 2] = at(7 + 3 * k, i)
            }
            candidates += PoseDetection(
                letterbox.toFrameX(cx - w / 2), letterbox.toFrameY(cy - h / 2),
                letterbox.toFrameX(cx + w / 2), letterbox.toFrameY(cy + h / 2),
                score, kp,
            )
        }
        return nms(candidates, iouThreshold, maxDetections)
    }

    fun nms(dets: List<PoseDetection>, iouThreshold: Float, maxDetections: Int): List<PoseDetection> {
        val kept = ArrayList<PoseDetection>()
        for (d in dets.sortedByDescending { it.score }) {
            if (kept.size >= maxDetections) break
            if (kept.none { iou(it, d) > iouThreshold }) kept += d
        }
        return kept
    }

    fun iou(a: PoseDetection, b: PoseDetection): Float {
        val ix = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
        val iy = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
        val inter = ix * iy
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (union <= 0f) 0f else inter / union
    }
}

/** Native YUV -> letterboxed RGB float conversion (image_prep.c). */
object ImagePrepNative {
    init {
        System.loadLibrary("cvfollow_native")
    }

    /** Ultralytics pads with grey 114. */
    const val FILL = 114f / 255f

    @JvmStatic
    external fun yuvToRgbLetterbox(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int, yRowStride: Int, uvRowStride: Int, uvPixelStride: Int,
        rotationDegrees: Int,
        out: ByteBuffer, inputWidth: Int, inputHeight: Int,
        scale: Float, padX: Float, padY: Float, fill: Float,
    )

    /** ImageNet mean and std (RGB), as used to train OSNet. */
    val IMAGENET_MEAN_STD = floatArrayOf(0.485f, 0.456f, 0.406f, 0.229f, 0.224f, 0.225f)

    /** Stretches the upright-frame box (x1, y1)-(x2, y2) to outputWidth × outputHeight, normalised. */
    @JvmStatic
    external fun yuvCropToRgb(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int, yRowStride: Int, uvRowStride: Int, uvPixelStride: Int,
        rotationDegrees: Int,
        out: ByteBuffer, outputWidth: Int, outputHeight: Int,
        x1: Float, y1: Float, x2: Float, y2: Float, meanStd: FloatArray,
    )
}
