package com.cvfollow.android.ml

import android.content.Context
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * A YOLO-pose TFLite model running on the Qualcomm NPU (Hexagon HTP) through the QNN delegate,
 * in FP16. NPU only: if the delegate can't be created this throws instead of falling back to
 * the GPU or CPU. Not thread-safe; use from one thread.
 */
class NpuPoseModel(context: Context, val assetName: String) : AutoCloseable {
    private val delegate: QnnDelegate
    private val interpreter: Interpreter

    val inputWidth: Int
    val inputHeight: Int
    /** Number of candidate boxes the model outputs. */
    val anchors: Int
    val channels: Int

    /** Model input, NHWC RGB float32 in 0..1. Fill it, then call [run]. */
    val input: ByteBuffer
    private val outputBuffer: ByteBuffer
    val output: FloatArray

    /** e.g. "QNN 2.52.0 · HTP (NPU) · FP16". */
    val backendLabel: String

    init {
        if (!QnnDelegate.checkCapability(QnnDelegate.Capability.HTP_RUNTIME_FP16)) {
            throw UnsupportedOperationException(
                "This phone's NPU can't run FP16 models (needs a Snapdragon 8 Gen 1 or newer HTP)",
            )
        }
        val options = QnnDelegate.Options().apply {
            setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND)
            // The NPU loads its "skeleton" libraries from this folder (extracted on install).
            setSkelLibraryDir(context.applicationInfo.nativeLibraryDir)
            setHtpPrecision(QnnDelegate.Options.HtpPrecision.HTP_PRECISION_FP16)
            setHtpPerformanceMode(QnnDelegate.Options.HtpPerformanceMode.HTP_PERFORMANCE_BURST)
            // Cache the compiled NPU graph so later starts are fast.
            val cache = context.cacheDir.resolve("qnn").apply { mkdirs() }
            setCacheDir(cache.absolutePath)
            setModelToken(assetName.replace(Regex("[^A-Za-z0-9_]"), "_"))
        }
        delegate = QnnDelegate(options)
        try {
            val interpreterOptions = Interpreter.Options().apply {
                addDelegate(delegate)
                // Anything the NPU can't take would run here; keep it on one plain CPU thread.
                setNumThreads(1)
            }
            interpreter = Interpreter(loadAsset(context, assetName), interpreterOptions)
        } catch (e: Throwable) {
            delegate.close()
            throw e
        }

        val inShape = interpreter.getInputTensor(0).shape() // [1, H, W, 3]
        inputHeight = inShape[1]
        inputWidth = inShape[2]
        val outShape = interpreter.getOutputTensor(0).shape() // [1, 56, N]
        channels = outShape[1]
        anchors = outShape[2]
        input = ByteBuffer.allocateDirect(4 * inputWidth * inputHeight * 3).order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(4 * channels * anchors).order(ByteOrder.nativeOrder())
        output = FloatArray(channels * anchors)

        val v = QnnDelegate.getVersion()
        backendLabel = "QNN ${v.joinToString(".")} · HTP (NPU) · FP16"
    }

    /** Runs the model on [input]; results land in [output] (channels-first, [channels][anchors]). */
    fun run() {
        input.rewind()
        outputBuffer.rewind()
        interpreter.run(input, outputBuffer)
        outputBuffer.rewind()
        outputBuffer.asFloatBuffer().get(output)
    }

    override fun close() {
        interpreter.close()
        delegate.close()
    }

    private companion object {
        fun loadAsset(context: Context, name: String): MappedByteBuffer {
            context.assets.openFd(name).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    return ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        }
    }
}
