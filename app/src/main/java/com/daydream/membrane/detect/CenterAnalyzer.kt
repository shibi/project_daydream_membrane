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
import kotlin.math.min

/**
 * CameraX analyzer that identifies the object at the center of the view, or the one the user tapped.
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

    /** Chooses center / tapped / tracked target. Tap requests go straight to it from the UI. */
    val selector = TargetSelector()
    private val crop = CropWindow()
    private val getResult: (Int) -> RawDetection = { i -> detector!!.result(i) }

    /** Id of the model to use (see [ModelSpec]); null = default. Applied on the next frame. */
    @Volatile var modelId: String? = null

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

        // (Re)load the detector when the selected model changes in Settings.
        val wanted = modelId
        detector?.let { if (wanted != null && it.spec.id != wanted) { it.close(); detector = null; inputBitmap = null } }
        val det = detector ?: try {
            ObjectDetector.create(context, ModelSpec.find(context, wanted)).also { detector = it }
        } catch (t: Throwable) {
            Log.e(TAG, "Could not create detector for $wanted", t)
            if (wanted != FALLBACK_MODEL) {
                modelId = FALLBACK_MODEL // try the bundled EfficientDet next frame
                return
            }
            failed = true
            sink(DetectionFrame(null, 0f, 0f, 0f, 0f, 0f, 4f / 3f, fovLongRad, fovShortRad, 0f, "ERROR", now))
            return
        }

        val src = toBitmap(image)
        val rotation = image.imageInfo.rotationDegrees
        val upW = if (rotation % 180 == 0) src.width else src.height
        val upH = if (rotation % 180 == 0) src.height else src.width
        val frameAspect = upW.toFloat() / upH
        val fovX = if (upW >= upH) fovLongRad else fovShortRad
        val fovY = if (upW >= upH) fovShortRad else fovLongRad

        val sel = selector
        if (!sel.beginFrame()) {
            // TAP mode with nothing tapped: skip inference entirely.
            sink(DetectionFrame(null, 0f, 0f, 0f, 0f, 0f, frameAspect, fovX, fovY, det.lastInferenceMs,
                det.backend, now, tapSeq = sel.handledTapSeq, active = false))
            return
        }

        // Square crop around the focus point (center, tap, or tracked object), kept inside the frame.
        val side = min(upW, upH) * cropFraction
        crop.centerOn(sel.focusU, sel.focusV, side / upW, side / upH)

        val inW = det.inputWidth
        val inH = det.inputHeight
        val input = inputBitmap ?: Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888).also {
            inputBitmap = it
            canvas = Canvas(it)
        }
        matrix.reset()
        matrix.postTranslate(-src.width / 2f, -src.height / 2f)
        matrix.postRotate(rotation.toFloat())
        // Image is now upright and centered on the origin; move the crop center there.
        matrix.postTranslate(-(crop.cu - 0.5f) * upW, -(crop.cv - 0.5f) * upH)
        matrix.postScale(inW / side, inH / side)
        matrix.postTranslate(inW / 2f, inH / 2f)
        canvas!!.drawBitmap(src, matrix, paint)

        val n = det.detect(input, minScore,
            (sel.focusU - crop.cu) / crop.su + 0.5f, (sel.focusV - crop.cv) / crop.sv + 0.5f)
        val pick = sel.select(n, getResult, crop, now)
        val b = sel.box
        sink(DetectionFrame(
            label = pick?.let { det.label(it.classIndex) },
            score = pick?.score ?: 0f,
            left = if (pick != null) b[0] else 0f,
            top = if (pick != null) b[1] else 0f,
            right = if (pick != null) b[2] else 0f,
            bottom = if (pick != null) b[3] else 0f,
            frameAspect = frameAspect,
            fovX = fovX, fovY = fovY,
            inferenceMs = det.lastInferenceMs,
            backend = det.backend,
            timestampNs = now,
            focusU = sel.focusU,
            focusV = sel.focusV,
            tapLocked = sel.tracking,
            newLock = sel.justLocked,
            tapMissed = sel.lastTapMissed,
            tapSeq = sel.handledTapSeq,
        ))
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
        const val FALLBACK_MODEL = "efficientdet_lite0"
    }
}
