package com.cvfollow.android.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.SystemClock
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import kotlin.math.abs

/** Measured from the frames analysis receives. */
data class FrameStats(
    val fps: Float = 0f,
    val width: Int = 0,
    val height: Int = 0,
    val rotationDegrees: Int = 0,
    /** Average brightness, 0-255. */
    val meanLuma: Float = 0f,
    /** Edge contrast in the centre of the frame. Higher = sharper; compare values, not absolutes. */
    val sharpness: Float = 0f,
)

/** What the camera reports it actually used for recent frames. */
data class CaptureStats(
    val focusDistanceDiopters: Float? = null,
    val afState: String? = null,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val aperture: Float? = null,
    val focalLengthMm: Float? = null,
    val zoomRatio: Float? = null,
    val activePhysicalId: String? = null,
    val oisOn: Boolean? = null,
    val videoStabilizationOn: Boolean? = null,
)

/**
 * Opens the camera with a [CameraConfig] and streams frames to a preview and to analysis.
 * Changing the camera, lens or resolution reopens the camera; everything else is applied live.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraSession(private val context: Context) {

    private val _frameStats = MutableStateFlow(FrameStats())
    val frameStats: StateFlow<FrameStats> = _frameStats.asStateFlow()

    private val _captureStats = MutableStateFlow(CaptureStats())
    val captureStats: StateFlow<CaptureStats> = _captureStats.asStateFlow()

    /** Camera2 id of the camera that is actually open. */
    private val _openCameraId = MutableStateFlow<String?>(null)
    val openCameraId: StateFlow<String?> = _openCameraId.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var boundKey: BindKey? = null

    /** True once a focus lock has been started on the current camera (FocusMode.LOCK). */
    private var focusLocked = false

    /** Called on the analysis thread for every frame, after stats are measured. For later stages. */
    @Volatile
    var frameListener: ((ImageProxy) -> Unit)? = null

    private data class BindKey(val cameraId: String?, val physicalId: String?, val w: Int, val h: Int)

    suspend fun provider(): ProcessCameraProvider =
        provider ?: ProcessCameraProvider.awaitInstance(context).also { provider = it }

    /** Opens or reconfigures the camera to match [config]. Call from the main thread. */
    suspend fun apply(owner: LifecycleOwner, previewView: PreviewView, config: CameraConfig) {
        val key = BindKey(
            config.cameraId, config.physicalCameraId, config.analysisWidth, config.analysisHeight,
        )
        if (key != boundKey || camera == null) {
            bind(owner, previewView, config)
            boundKey = if (camera != null) key else null
        }
        camera?.let { applyControls(it, config) }
    }

    /** In FocusMode.LOCK: autofocus again on the centre of the frame, then hold. */
    fun refocus() {
        camera?.let { startFocusLock(it) }
    }

    private fun startFocusLock(cam: Camera) {
        val centre = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        val action = FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF)
            .disableAutoCancel() // keep the lens where autofocus put it until told otherwise
            .build()
        cam.cameraControl.startFocusAndMetering(action)
        focusLocked = true
    }

    fun release() {
        provider?.unbindAll()
        camera = null
        boundKey = null
        analysisExecutor.shutdown()
    }

    private suspend fun bind(owner: LifecycleOwner, previewView: PreviewView, config: CameraConfig) {
        val p = provider()
        p.unbindAll()
        camera = null
        focusLocked = false

        val selector = config.cameraId?.let { id ->
            CameraSelector.Builder()
                .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == id } }
                .build()
        } ?: CameraSelector.DEFAULT_BACK_CAMERA

        val target = Size(config.analysisWidth, config.analysisHeight)
        val aspect = if (abs(target.width.toFloat() / target.height - 16f / 9f) < 0.05f) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }
        val analysisResolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(
                ResolutionStrategy(target, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
            )
            // Put the exact requested size first if the camera offers it.
            .setResolutionFilter { sizes, _ -> sizes.filter { it == target } + sizes.filter { it != target } }
            .build()
        val previewResolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(
                ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
            )
            .build()

        val previewBuilder = Preview.Builder().setResolutionSelector(previewResolution)
        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(analysisResolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        config.physicalCameraId?.let { pid ->
            Camera2Interop.Extender(previewBuilder).setPhysicalCameraId(pid)
            Camera2Interop.Extender(analysisBuilder).setPhysicalCameraId(pid)
        }
        Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(captureCallback)

        val preview = previewBuilder.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = analysisBuilder.build().also { it.setAnalyzer(analysisExecutor, analyzer) }

        try {
            val cam = p.bindToLifecycle(owner, selector, preview, analysis)
            camera = cam
            _openCameraId.value = Camera2CameraInfo.from(cam.cameraInfo).cameraId
            _error.value = null
        } catch (e: Exception) {
            _error.value = "Could not open camera: ${e.message}"
        }
    }

    private fun applyControls(cam: Camera, config: CameraConfig) {
        cam.cameraControl.setZoomRatio(config.zoomRatio)
        if (!config.manualExposure) {
            cam.cameraControl.setExposureCompensationIndex(config.exposureCompensation)
        }

        if (config.focusMode != FocusMode.LOCK && focusLocked) {
            cam.cameraControl.cancelFocusAndMetering()
            focusLocked = false
        }

        val o = CaptureRequestOptions.Builder()
        when (config.focusMode) {
            FocusMode.AUTO -> o.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            )
            FocusMode.MANUAL -> {
                o.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                o.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, config.focusDistanceDiopters)
            }
            // LOCK: leave the AF mode to CameraX, whose focus-and-metering call does the locking.
            FocusMode.LOCK -> Unit
        }
        if (config.manualExposure) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, config.exposureTimeNs)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, config.iso)
            o.setCaptureRequestOption(
                CaptureRequest.SENSOR_FRAME_DURATION, maxOf(config.exposureTimeNs, 33_333_333L),
            )
        }
        config.aperture?.let { o.setCaptureRequestOption(CaptureRequest.LENS_APERTURE, it) }
        if (config.stabilizationOff) {
            o.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
            o.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(o.build())

        if (config.focusMode == FocusMode.LOCK && !focusLocked) startFocusLock(cam)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastPublish = 0L

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPublish < 200) return
            lastPublish = now
            _captureStats.value = CaptureStats(
                focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                afState = result.get(CaptureResult.CONTROL_AF_STATE)?.let(::afStateName),
                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                aperture = result.get(CaptureResult.LENS_APERTURE),
                focalLengthMm = result.get(CaptureResult.LENS_FOCAL_LENGTH),
                zoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    result.get(CaptureResult.CONTROL_ZOOM_RATIO)
                } else {
                    null
                },
                activePhysicalId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                } else {
                    null
                },
                oisOn = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                    ?.let { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON },
                videoStabilizationOn = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                    ?.let { it != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF },
            )
        }
    }

    private val analyzer = object : ImageAnalysis.Analyzer {
        private var windowStart = 0L
        private var framesInWindow = 0
        private var fps = 0f
        private var lastPublish = 0L

        override fun analyze(image: ImageProxy) {
            image.use {
                val now = SystemClock.elapsedRealtime()
                if (windowStart == 0L) windowStart = now
                framesInWindow++
                if (now - windowStart >= 1000) {
                    fps = framesInWindow * 1000f / (now - windowStart)
                    framesInWindow = 0
                    windowStart = now
                }
                if (now - lastPublish >= 250) {
                    lastPublish = now
                    val (mean, sharp) = measureLuma(image)
                    _frameStats.value = FrameStats(
                        fps, image.width, image.height, image.imageInfo.rotationDegrees, mean, sharp,
                    )
                }
                frameListener?.invoke(image)
            }
        }
    }

    private companion object {
        fun afStateName(s: Int) = when (s) {
            CameraMetadata.CONTROL_AF_STATE_INACTIVE -> "inactive"
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN -> "scanning"
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "focused"
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "unfocused"
            CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN -> "scanning"
            CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> "locked"
            CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "locked, unfocused"
            else -> "?"
        }

        /** Mean brightness of the whole frame and Laplacian variance (sharpness) of its centre. */
        fun measureLuma(image: ImageProxy): Pair<Float, Float> {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width
            val h = image.height
            fun px(x: Int, y: Int) = buf.get(y * rowStride + x * pixelStride).toInt() and 0xFF

            val step = 4
            var sum = 0L
            var n = 0
            var lapSum = 0.0
            var lapSq = 0.0
            var m = 0
            var y = step
            while (y < h - step) {
                var x = step
                while (x < w - step) {
                    val c = px(x, y)
                    sum += c
                    n++
                    if (x > w / 4 && x < w * 3 / 4 && y > h / 4 && y < h * 3 / 4) {
                        val lap = 4 * c - px(x - 1, y) - px(x + 1, y) - px(x, y - 1) - px(x, y + 1)
                        lapSum += lap
                        lapSq += lap.toDouble() * lap
                        m++
                    }
                    x += step
                }
                y += step
            }
            val mean = if (n > 0) sum.toFloat() / n else 0f
            val lapMean = if (m > 0) lapSum / m else 0.0
            val variance = if (m > 0) lapSq / m - lapMean * lapMean else 0.0
            return mean to variance.toFloat()
        }
    }
}
