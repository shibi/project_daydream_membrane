package com.daydream.membrane.detect

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * LiteRT (TensorFlow Lite) wrapper around EfficientDet-Lite0 (int8, COCO, 320x320, with the
 * TFLite_Detection_PostProcess op so NMS happens inside the model).
 *
 * Backend order: GPU delegate → NNAPI (Android 9–14) → XNNPACK CPU. The GPU delegate binds
 * to the thread that creates it, so create and use this object on one thread only.
 * All buffers are allocated once; [detect] does not allocate.
 */
class ObjectDetector private constructor(
    @Suppress("unused") private val model: MappedByteBuffer, // must outlive the interpreter
    private val interpreter: Interpreter,
    private val gpu: GpuDelegate?,
    val backend: String,
    private val labels: List<String>,
) : Closeable {

    val inputWidth: Int
    val inputHeight: Int
    private val quantized: Boolean
    private val input: ByteBuffer
    private val pixels: IntArray

    private val outBoxes: ByteBuffer
    private val outClasses: ByteBuffer
    private val outScores: ByteBuffer
    private val outCount: ByteBuffer
    private val boxesF: FloatBuffer
    private val classesF: FloatBuffer
    private val scoresF: FloatBuffer
    private val countF: FloatBuffer
    private val outputs: HashMap<Int, Any>
    private val inputs: Array<Any>
    private val maxDetections: Int

    private val results = Array(MAX_RESULTS) { RawDetection() }
    var lastInferenceMs = 0f
        private set

    init {
        val inT = interpreter.getInputTensor(0)
        val shape = inT.shape() // [1, h, w, 3]
        inputHeight = shape[1]
        inputWidth = shape[2]
        quantized = inT.dataType() == DataType.UINT8 || inT.dataType() == DataType.INT8
        input = ByteBuffer.allocateDirect(inT.numBytes()).order(ByteOrder.nativeOrder())
        pixels = IntArray(inputWidth * inputHeight)

        fun out(i: Int) = ByteBuffer.allocateDirect(interpreter.getOutputTensor(i).numBytes())
            .order(ByteOrder.nativeOrder())
        // Output order of the post-processed EfficientDet-Lite export:
        // 0 = boxes [1,N,4] (ymin,xmin,ymax,xmax), 1 = classes [1,N], 2 = scores [1,N], 3 = count [1].
        outBoxes = out(0)
        outClasses = out(1)
        outScores = out(2)
        outCount = out(3)
        boxesF = outBoxes.asFloatBuffer()
        classesF = outClasses.asFloatBuffer()
        scoresF = outScores.asFloatBuffer()
        countF = outCount.asFloatBuffer()
        maxDetections = interpreter.getOutputTensor(1).shape().last()
        outputs = hashMapOf(0 to outBoxes, 1 to outClasses, 2 to outScores, 3 to outCount)
        inputs = arrayOf(input)
    }

    /**
     * Runs the model on [bitmap] (must be inputWidth x inputHeight, ARGB_8888).
     * Returns how many entries of [results] are valid (score >= [minScore]).
     */
    fun detect(bitmap: Bitmap, minScore: Float): Int {
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        input.rewind()
        if (quantized) {
            for (p in pixels) {
                input.put((p shr 16 and 0xFF).toByte())
                input.put((p shr 8 and 0xFF).toByte())
                input.put((p and 0xFF).toByte())
            }
        } else {
            for (p in pixels) {
                input.putFloat(((p shr 16 and 0xFF) - 127.5f) / 127.5f)
                input.putFloat(((p shr 8 and 0xFF) - 127.5f) / 127.5f)
                input.putFloat(((p and 0xFF) - 127.5f) / 127.5f)
            }
        }
        input.rewind()
        outBoxes.rewind(); outClasses.rewind(); outScores.rewind(); outCount.rewind()

        val t0 = SystemClock.elapsedRealtimeNanos()
        interpreter.runForMultipleInputsOutputs(inputs, outputs)
        lastInferenceMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f

        // Absolute reads through views created once in init; no allocation per frame.
        val boxes = boxesF
        val classes = classesF
        val scores = scoresF
        val count = minOf(countF.get(0).toInt(), maxDetections)

        var n = 0
        for (i in 0 until count) {
            val score = scores.get(i)
            if (score < minScore || n >= MAX_RESULTS) continue
            val cls = classes.get(i).toInt()
            if (cls < 0 || cls >= labels.size || labels[cls] == "???") continue
            val r = results[n++]
            r.classIndex = cls
            r.score = score
            r.top = boxes.get(i * 4).coerceIn(0f, 1f)
            r.left = boxes.get(i * 4 + 1).coerceIn(0f, 1f)
            r.bottom = boxes.get(i * 4 + 2).coerceIn(0f, 1f)
            r.right = boxes.get(i * 4 + 3).coerceIn(0f, 1f)
        }
        return n
    }

    fun result(i: Int): RawDetection = results[i]
    fun label(classIndex: Int): String = labels[classIndex]

    override fun close() {
        interpreter.close()
        gpu?.close()
    }

    companion object {
        private const val TAG = "ObjectDetector"
        private const val MODEL = "efficientdet_lite0.tflite"
        private const val LABELS = "labels.txt"
        private const val MAX_RESULTS = 25

        fun create(context: Context): ObjectDetector {
            val model = loadModel(context)
            val labels = context.assets.open(LABELS).bufferedReader().use { it.readLines() }

            // 1. GPU delegate (OpenCL/OpenGL compute) when the device is on the allowlist.
            try {
                val compat = CompatibilityList()
                val supported = compat.isDelegateSupportedOnThisDevice
                if (supported) {
                    val delegate = GpuDelegate(compat.bestOptionsForThisDevice)
                    try {
                        val interp = Interpreter(model, Interpreter.Options().addDelegate(delegate))
                        compat.close()
                        return ObjectDetector(model, interp, delegate, "GPU", labels)
                    } catch (t: Throwable) {
                        Log.w(TAG, "GPU delegate failed, falling back", t)
                        delegate.close()
                    }
                }
                compat.close()
            } catch (t: Throwable) {
                Log.w(TAG, "GPU delegate unavailable", t)
            }

            // 2. NNAPI (deprecated in Android 15, so only try it on 9–14).
            if (Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    @Suppress("DEPRECATION")
                    val interp = Interpreter(model, Interpreter.Options().setUseNNAPI(true))
                    return ObjectDetector(model, interp, null, "NNAPI", labels)
                } catch (t: Throwable) {
                    Log.w(TAG, "NNAPI failed, falling back to CPU", t)
                }
            }

            // 3. XNNPACK on CPU.
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val interp = Interpreter(model, Interpreter.Options().setNumThreads(threads))
            return ObjectDetector(model, interp, null, "CPU", labels)
        }

        private fun loadModel(context: Context): MappedByteBuffer =
            context.assets.openFd(MODEL).use { fd ->
                FileInputStream(fd.fileDescriptor).use { stream ->
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
    }
}
