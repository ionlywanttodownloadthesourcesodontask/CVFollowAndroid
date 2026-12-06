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
 * A TFLite model with one NHWC float image input and one float output, running on the Qualcomm
 * NPU (Hexagon HTP) through the QNN delegate, in FP16. NPU only: if the delegate can't be
 * created this throws instead of falling back to the GPU or CPU. Not thread-safe; use from one
 * thread.
 */
class NpuModel(context: Context, val assetName: String) : AutoCloseable {
    private val delegate: QnnDelegate
    private val interpreter: Interpreter

    val inputWidth: Int
    val inputHeight: Int
    /** Output tensor shape, e.g. [1, 56, 5040] for YOLO-pose or [1, 512] for OSNet. */
    val outputShape: IntArray

    /** Model input, NHWC RGB float32. Fill it, then call [run]. */
    val input: ByteBuffer
    private val outputBuffer: ByteBuffer
    /** Model output after [run], flattened. */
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
        outputShape = interpreter.getOutputTensor(0).shape()
        val outCount = outputShape.fold(1) { a, b -> a * b }
        input = ByteBuffer.allocateDirect(4 * inputWidth * inputHeight * 3).order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(4 * outCount).order(ByteOrder.nativeOrder())
        output = FloatArray(outCount)

        val v = QnnDelegate.getVersion()
        backendLabel = "QNN ${v.joinToString(".")} · HTP (NPU) · FP16"
    }

    /** Runs the model on [input]; results land in [output]. */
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
