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
 * LiteRT (TensorFlow Lite) detector for any bundled [ModelSpec].
 *
 * Backend order: GPU delegate → NNAPI (Android 9–14) → XNNPACK CPU. The GPU delegate binds
 * to the thread that creates it, so create and use this object on one thread only.
 * Buffers are allocated once; [detect] does not allocate.
 */
class ObjectDetector private constructor(
    val spec: ModelSpec,
    @Suppress("unused") private val model: MappedByteBuffer, // must outlive the interpreter
    private val interpreter: Interpreter,
    private val gpu: GpuDelegate?,
    val backend: String,
    private val labels: List<String>,
) : Closeable {

    val inputWidth: Int
    val inputHeight: Int
    private val inputType: DataType
    private val input: ByteBuffer
    private val pixels: IntArray
    private val inputs: Array<Any>
    private val outputs = HashMap<Int, Any>()
    private val outBuffers: Array<ByteBuffer>
    private val outFloats: Array<FloatBuffer>

    // YOLO layout: value(channel, anchor) = data[channel * chStride + anchor * anStride].
    private var yoloOut = -1
    private var anchors = 0
    private var chStride = 0
    private var anStride = 0
    private var normalizedBoxes = true

    private val results = Array(MAX_RESULTS) { RawDetection() }
    private val candidates = Array(MAX_CANDIDATES) { RawDetection() }
    private val order = IntArray(MAX_CANDIDATES)

    var lastInferenceMs = 0f
        private set

    init {
        val inT = interpreter.getInputTensor(0)
        val shape = inT.shape() // [1, h, w, 3]
        inputHeight = shape[1]
        inputWidth = shape[2]
        inputType = inT.dataType()
        input = ByteBuffer.allocateDirect(inT.numBytes()).order(ByteOrder.nativeOrder())
        pixels = IntArray(inputWidth * inputHeight)
        inputs = arrayOf(input)

        val n = interpreter.outputTensorCount
        outBuffers = Array(n) { i ->
            ByteBuffer.allocateDirect(interpreter.getOutputTensor(i).numBytes()).order(ByteOrder.nativeOrder())
        }
        outFloats = Array(n) { outBuffers[it].asFloatBuffer() }
        for (i in 0 until n) outputs[i] = outBuffers[i]

        if (spec.format == ModelSpec.Format.YOLO) {
            // Find the detection head: [1, C, N] or [1, N, C] with C = 4 + classes (+ 32 mask coefficients).
            val nc = labels.size
            for (i in 0 until n) {
                val s = interpreter.getOutputTensor(i).shape()
                if (s.size != 3) continue
                if (s[1] == 4 + nc || s[1] == 4 + nc + 32) {
                    yoloOut = i; anchors = s[2]; chStride = s[2]; anStride = 1
                } else if (s[2] == 4 + nc || s[2] == 4 + nc + 32) {
                    yoloOut = i; anchors = s[1]; chStride = 1; anStride = s[2]
                }
            }
            require(yoloOut >= 0) { "No YOLO detection output for ${spec.id} with $nc classes" }
        }
    }

    /**
     * Runs the model on [bitmap] (inputWidth x inputHeight, ARGB_8888) and returns how many
     * entries of [result] are valid. For YOLO models only boxes that contain, or lie near,
     * ([focusX], [focusY]) (crop-normalized) are decoded: that's all the HUD can use, and it
     * keeps decoding of a 1,000+ class head cheap.
     */
    fun detect(bitmap: Bitmap, minScore: Float, focusX: Float = 0.5f, focusY: Float = 0.5f): Int {
        fillInput(bitmap)
        for (b in outBuffers) b.rewind()
        val t0 = SystemClock.elapsedRealtimeNanos()
        interpreter.runForMultipleInputsOutputs(inputs, outputs)
        lastInferenceMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
        return when (spec.format) {
            ModelSpec.Format.SSD -> decodeSsd(minScore)
            ModelSpec.Format.YOLO -> decodeYolo(minScore, focusX, focusY)
        }
    }

    /** Times [runs] inferences after [warmup] runs on [bitmap]; returns the mean in ms. */
    fun benchmark(bitmap: Bitmap, warmup: Int = 3, runs: Int = 20): Float {
        repeat(warmup) { detect(bitmap, 0.5f) }
        var total = 0f
        repeat(runs) { detect(bitmap, 0.5f); total += lastInferenceMs }
        return total / runs
    }

    fun result(i: Int): RawDetection = results[i]
    /** Display name; LVIS labels list synonyms ("bow/bow decorative ribbons"), keep the first. */
    fun label(classIndex: Int): String = labels[classIndex].substringBefore('/').trim()

    private fun fillInput(bitmap: Bitmap) {
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        input.rewind()
        when (inputType) {
            DataType.UINT8, DataType.INT8 -> for (p in pixels) {
                input.put((p shr 16 and 0xFF).toByte())
                input.put((p shr 8 and 0xFF).toByte())
                input.put((p and 0xFF).toByte())
            }
            else -> if (spec.format == ModelSpec.Format.YOLO) {
                for (p in pixels) {
                    input.putFloat((p shr 16 and 0xFF) / 255f)
                    input.putFloat((p shr 8 and 0xFF) / 255f)
                    input.putFloat((p and 0xFF) / 255f)
                }
            } else {
                for (p in pixels) {
                    input.putFloat(((p shr 16 and 0xFF) - 127.5f) / 127.5f)
                    input.putFloat(((p shr 8 and 0xFF) - 127.5f) / 127.5f)
                    input.putFloat(((p and 0xFF) - 127.5f) / 127.5f)
                }
            }
        }
        input.rewind()
    }

    /** TFLite_Detection_PostProcess: 0 = boxes (ymin,xmin,ymax,xmax), 1 = classes, 2 = scores, 3 = count. */
    private fun decodeSsd(minScore: Float): Int {
        val boxes = outFloats[0]
        val classes = outFloats[1]
        val scores = outFloats[2]
        val maxDet = interpreter.getOutputTensor(1).shape().last()
        val count = minOf(outFloats[3].get(0).toInt(), maxDet)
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

    private fun decodeYolo(minScore: Float, fx: Float, fy: Float): Int {
        val out = outFloats[yoloOut]
        val nc = labels.size
        val cs = chStride
        val st = anStride
        // Ultralytics TFLite exports normalize boxes to 0..1; older ones use input pixels.
        val scale = if (normalizedBoxes) 1f else 1f / inputWidth
        var nCand = 0
        for (a in 0 until anchors) {
            val base = a * st
            val cx = out.get(base) * scale
            val cy = out.get(base + cs) * scale
            val w = out.get(base + 2 * cs) * scale
            val h = out.get(base + 3 * cs) * scale
            if (a == 0 && (cx > 2f || cy > 2f || w > 2f)) {
                normalizedBoxes = false
                return decodeYolo(minScore, fx, fy)
            }
            val l = cx - w / 2f
            val t = cy - h / 2f
            val r = cx + w / 2f
            val b = cy + h / 2f
            val near = (fx in l..r && fy in t..b) ||
                ((cx - fx) * (cx - fx) + (cy - fy) * (cy - fy) < NEAR_RADIUS * NEAR_RADIUS)
            if (!near) continue
            var best = -1
            var bestScore = minScore
            var off = base + 4 * cs
            for (c in 0 until nc) {
                val s = out.get(off)
                if (s > bestScore) { bestScore = s; best = c }
                off += cs
            }
            if (best < 0 || nCand >= MAX_CANDIDATES) continue
            val d = candidates[nCand++]
            d.classIndex = best
            d.score = bestScore
            d.left = l.coerceIn(0f, 1f)
            d.top = t.coerceIn(0f, 1f)
            d.right = r.coerceIn(0f, 1f)
            d.bottom = b.coerceIn(0f, 1f)
        }
        return nms(nCand)
    }

    /** Greedy class-aware NMS on the first [n] candidates into [results]. */
    private fun nms(n: Int): Int {
        for (i in 0 until n) order[i] = i
        // Insertion sort by score, descending (n is small).
        for (i in 1 until n) {
            val k = order[i]
            var j = i - 1
            while (j >= 0 && candidates[order[j]].score < candidates[k].score) { order[j + 1] = order[j]; j-- }
            order[j + 1] = k
        }
        var kept = 0
        for (i in 0 until n) {
            val c = candidates[order[i]]
            var suppressed = false
            for (j in 0 until kept) {
                val r = results[j]
                if (r.classIndex == c.classIndex && iou(r, c) > NMS_IOU) { suppressed = true; break }
            }
            if (suppressed) continue
            val r = results[kept++]
            r.classIndex = c.classIndex; r.score = c.score
            r.left = c.left; r.top = c.top; r.right = c.right; r.bottom = c.bottom
            if (kept >= MAX_RESULTS) break
        }
        return kept
    }

    private fun iou(a: RawDetection, b: RawDetection): Float {
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        return inter / (a.area + b.area - inter)
    }

    override fun close() {
        interpreter.close()
        gpu?.close()
    }

    companion object {
        private const val TAG = "ObjectDetector"
        private const val MAX_RESULTS = 25
        private const val MAX_CANDIDATES = 512
        private const val NEAR_RADIUS = 0.3f
        private const val NMS_IOU = 0.5f

        fun create(context: Context, spec: ModelSpec, allowGpu: Boolean = true): ObjectDetector {
            val model = loadModel(context, spec.modelPath)
            val labels = context.assets.open(spec.labelsPath).bufferedReader().use { r -> r.readLines().filter { it.isNotBlank() } }

            // 1. GPU delegate (OpenCL/OpenGL compute) when the device is on the allowlist.
            if (allowGpu) try {
                val compat = CompatibilityList()
                val supported = compat.isDelegateSupportedOnThisDevice
                if (supported) {
                    val delegate = GpuDelegate(compat.bestOptionsForThisDevice)
                    try {
                        val interp = Interpreter(model, Interpreter.Options().addDelegate(delegate))
                        compat.close()
                        return ObjectDetector(spec, model, interp, delegate, "GPU", labels)
                    } catch (t: Throwable) {
                        Log.w(TAG, "GPU delegate failed for ${spec.id}, falling back", t)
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
                    return ObjectDetector(spec, model, interp, null, "NNAPI", labels)
                } catch (t: Throwable) {
                    Log.w(TAG, "NNAPI failed, falling back to CPU", t)
                }
            }

            // 3. XNNPACK on CPU.
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val interp = Interpreter(model, Interpreter.Options().setNumThreads(threads))
            return ObjectDetector(spec, model, interp, null, "CPU", labels)
        }

        private fun loadModel(context: Context, path: String): MappedByteBuffer =
            context.assets.openFd(path).use { fd ->
                FileInputStream(fd.fileDescriptor).use { stream ->
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
    }
}
