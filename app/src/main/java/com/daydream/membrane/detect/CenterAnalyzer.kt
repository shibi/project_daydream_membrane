package com.daydream.membrane.detect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.io.Closeable
import kotlin.math.hypot
import kotlin.math.min

/**
 * CameraX analyzer that identifies the object at the exact center of the view.
 *
 * Each accepted frame is rotated upright and center-cropped straight into the detector's
 * 320x320 input bitmap with one filtered Canvas draw (no intermediate full-size copies).
 * Cropping the center gives the detector more pixels on the object we care about.
 * Inference is throttled to [targetHz]; with STRATEGY_KEEP_ONLY_LATEST CameraX drops frames
 * we don't consume, so the camera and the 60 fps render loop are never held up.
 */
class CenterAnalyzer(
    private val context: Context,
    private val sink: (DetectionFrame) -> Unit,
) : ImageAnalysis.Analyzer, Closeable {

    /** Field of view of the sensor's long and short sides, radians (set from camera characteristics). */
    @Volatile var fovLongRad = Math.toRadians(66.0).toFloat()
    @Volatile var fovShortRad = Math.toRadians(51.0).toFloat()

    var targetHz = 12f
    /** Side of the center crop as a fraction of the frame's short side. */
    var cropFraction = 0.7f
    var minScore = 0.35f

    private var detector: ObjectDetector? = null
    private var failed = false
    private var lastRunNs = 0L

    private var srcBitmap: Bitmap? = null
    private var inputBitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun analyze(image: ImageProxy) {
        image.use { process(it) }
    }

    private fun process(image: ImageProxy) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (failed || now - lastRunNs < (1e9f / targetHz).toLong()) return
        lastRunNs = now

        val det = detector ?: try {
            ObjectDetector.create(context).also { detector = it }
        } catch (t: Throwable) {
            Log.e(TAG, "Could not create detector", t)
            failed = true
            sink(DetectionFrame(null, 0f, 0f, 0f, 0f, 0f, 4f / 3f, fovLongRad, fovShortRad, 0f, "ERROR", now))
            return
        }

        val src = toBitmap(image)
        val rotation = image.imageInfo.rotationDegrees
        val upW = if (rotation % 180 == 0) src.width else src.height
        val upH = if (rotation % 180 == 0) src.height else src.width
        val side = min(upW, upH) * cropFraction

        val inW = det.inputWidth
        val inH = det.inputHeight
        val input = inputBitmap ?: Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888).also {
            inputBitmap = it
            canvas = Canvas(it)
        }
        matrix.reset()
        matrix.postTranslate(-src.width / 2f, -src.height / 2f)
        matrix.postRotate(rotation.toFloat())
        matrix.postScale(inW / side, inH / side)
        matrix.postTranslate(inW / 2f, inH / 2f)
        canvas!!.drawBitmap(src, matrix, paint)

        val n = det.detect(input, minScore)
        val pick = pickCenter(det, n)

        val frameAspect = upW.toFloat() / upH
        val fovX = if (upW >= upH) fovLongRad else fovShortRad
        val fovY = if (upW >= upH) fovShortRad else fovLongRad
        val frame = if (pick == null) {
            DetectionFrame(null, 0f, 0f, 0f, 0f, 0f, frameAspect, fovX, fovY, det.lastInferenceMs, det.backend, now)
        } else {
            // Crop-normalized → upright-frame-normalized.
            val sx = side / upW
            val sy = side / upH
            DetectionFrame(
                label = det.label(pick.classIndex),
                score = pick.score,
                left = 0.5f + (pick.left - 0.5f) * sx,
                top = 0.5f + (pick.top - 0.5f) * sy,
                right = 0.5f + (pick.right - 0.5f) * sx,
                bottom = 0.5f + (pick.bottom - 0.5f) * sy,
                frameAspect = frameAspect,
                fovX = fovX, fovY = fovY,
                inferenceMs = det.lastInferenceMs,
                backend = det.backend,
                timestampNs = now,
            )
        }
        sink(frame)
    }

    /**
     * The object "at the center": the highest-scoring box containing the crop center,
     * breaking near-ties in favor of the smaller (more specific) box. If none contains it,
     * accept a confident box whose center is close to the middle.
     */
    private fun pickCenter(det: ObjectDetector, n: Int): RawDetection? {
        var best: RawDetection? = null
        var bestKey = -1f
        for (i in 0 until n) {
            val r = det.result(i)
            if (!r.contains(0.5f, 0.5f)) continue
            val key = r.score - 0.15f * r.area
            if (key > bestKey) { bestKey = key; best = r }
        }
        if (best != null) return best
        var bestDist = 0.22f
        for (i in 0 until n) {
            val r = det.result(i)
            if (r.score < 0.5f) continue
            val d = hypot((r.left + r.right) / 2f - 0.5f, (r.top + r.bottom) / 2f - 0.5f)
            if (d < bestDist) { bestDist = d; best = r }
        }
        return best
    }

    /** RGBA_8888 ImageProxy → reusable Bitmap without per-frame allocation when rows are tight. */
    private fun toBitmap(image: ImageProxy): Bitmap {
        val plane = image.planes[0]
        val w = image.width
        val h = image.height
        if (plane.pixelStride == 4 && plane.rowStride == w * 4) {
            val bmp = srcBitmap?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { srcBitmap = it }
            val buf = plane.buffer
            buf.rewind()
            bmp.copyPixelsFromBuffer(buf)
            return bmp
        }
        return image.toBitmap()
    }

    override fun close() {
        detector?.close()
        detector = null
    }

    private companion object {
        const val TAG = "CenterAnalyzer"
    }
}
