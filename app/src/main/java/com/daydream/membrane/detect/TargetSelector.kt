package com.daydream.membrane.detect

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** How the target is chosen. */
enum class TargetMode(val title: String) {
    /** Always identify whatever is under the center reticle. */
    CENTER("Center"),
    /** Identify only what you tap; nothing runs until you tap. */
    TAP("Tap"),
    /** Center by default; a tap locks onto the tapped object. */
    BOTH("Both"),
}

/**
 * The square region of the upright frame given to the detector, in frame-normalized units.
 * [cu], [cv] is its center; [su], [sv] its width and height as fractions of the frame.
 */
class CropWindow {
    var cu = 0.5f
    var cv = 0.5f
    var su = 0.7f
    var sv = 0.7f

    /** Centers the crop on ([u], [v]) but keeps it inside the frame. */
    fun centerOn(u: Float, v: Float, sizeU: Float, sizeV: Float) {
        su = sizeU
        sv = sizeV
        cu = if (su >= 1f) 0.5f else u.coerceIn(su / 2f, 1f - su / 2f)
        cv = if (sv >= 1f) 0.5f else v.coerceIn(sv / 2f, 1f - sv / 2f)
    }

    fun toFrameU(cropU: Float) = cu + (cropU - 0.5f) * su
    fun toFrameV(cropV: Float) = cv + (cropV - 0.5f) * sv
}

/**
 * Decides which detection is "the target" for the current frame: the object under the
 * center reticle, the object the user tapped, or the tapped object as it moves (tracking).
 *
 * Runs on the detector thread. [requestTap], [requestReset] and [mode] may be called or set
 * from any thread. Pure Kotlin so it can be unit tested.
 */
class TargetSelector {
    @Volatile var mode = TargetMode.BOTH
        set(value) {
            field = value
            if (value == TargetMode.CENTER) requestReset()
        }

    /** Where the next crop should be centered (frame-normalized). */
    var focusU = 0.5f
        private set
    var focusV = 0.5f
        private set

    /** True while following an object that was selected by a tap. */
    var tracking = false
        private set

    /** Tap sequence number of the most recent tap this selector has handled. */
    var handledTapSeq = 0
        private set

    /** Set for the one frame on which a tap found nothing. */
    var lastTapMissed = false
        private set

    /** Set for the one frame on which a tap locked onto a new object. */
    var justLocked = false
        private set

    /** Selected box in frame coordinates (left, top, right, bottom); valid when [select] returns non-null. */
    val box = FloatArray(4)

    @Volatile private var pendingTap: FloatArray? = null
    @Volatile private var pendingReset = false
    private var awaitingTap = false
    private val tracked = FloatArray(4)
    private var trackedClass = -1
    private var lastHitNs = 0L

    /** Requests identification at ([u], [v]) in upright frame coordinates. */
    fun requestTap(u: Float, v: Float, seq: Int) {
        pendingTap = floatArrayOf(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f), seq.toFloat())
    }

    /** Drops any tap lock and returns to the center (or idle, in TAP mode). */
    fun requestReset() {
        pendingReset = true
    }

    /**
     * Call before each inference. Returns false when there is nothing to look for, which
     * happens in TAP mode before the user has tapped (inference is skipped to save power).
     */
    fun beginFrame(): Boolean {
        lastTapMissed = false
        justLocked = false
        if (pendingReset) {
            pendingReset = false
            stopTracking()
        }
        pendingTap?.let { tap ->
            pendingTap = null
            handledTapSeq = tap[2].toInt()
            if (mode != TargetMode.CENTER) {
                focusU = tap[0]
                focusV = tap[1]
                tracking = false
                awaitingTap = true
            }
        }
        return !(mode == TargetMode.TAP && !tracking && !awaitingTap)
    }

    /**
     * Chooses the target among [n] detections (crop-normalized, from [get]) found in [crop].
     * Returns the chosen detection with its frame-space box in [box], or null.
     */
    fun select(n: Int, get: (Int) -> RawDetection, crop: CropWindow, nowNs: Long): RawDetection? {
        return when {
            awaitingTap -> selectTap(n, get, crop, nowNs)
            tracking -> selectTracked(n, get, crop, nowNs)
            else -> selectCenter(n, get, crop)
        }
    }

    private fun selectTap(n: Int, get: (Int) -> RawDetection, crop: CropWindow, nowNs: Long): RawDetection? {
        awaitingTap = false
        var best: RawDetection? = null
        var bestArea = Float.MAX_VALUE
        // Smallest box under the finger: the most specific thing the user pointed at.
        for (i in 0 until n) {
            val r = get(i)
            toFrame(r, crop)
            if (focusU in box[0]..box[2] && focusV in box[1]..box[3]) {
                val area = (box[2] - box[0]) * (box[3] - box[1])
                if (area < bestArea) { bestArea = area; best = r }
            }
        }
        // Otherwise the nearest box, if it is close to the finger.
        if (best == null) {
            var bestDist = TAP_NEAR
            for (i in 0 until n) {
                val r = get(i)
                toFrame(r, crop)
                val d = hypot((box[0] + box[2]) / 2f - focusU, (box[1] + box[3]) / 2f - focusV)
                if (d < bestDist) { bestDist = d; best = r }
            }
        }
        if (best == null) {
            lastTapMissed = true
            stopTracking()
            return null
        }
        toFrame(best, crop)
        lock(best, nowNs)
        justLocked = true
        return best
    }

    private fun selectTracked(n: Int, get: (Int) -> RawDetection, crop: CropWindow, nowNs: Long): RawDetection? {
        var best: RawDetection? = null
        var bestKey = 0f
        for (i in 0 until n) {
            val r = get(i)
            toFrame(r, crop)
            val iou = iou(box, tracked)
            if (iou < MIN_IOU) continue
            val key = iou + if (r.classIndex == trackedClass) SAME_CLASS_BONUS else 0f
            if (key > bestKey) { bestKey = key; best = r }
        }
        if (best == null) {
            if (nowNs - lastHitNs > LOST_AFTER_NS) stopTracking()
            return null
        }
        toFrame(best, crop)
        lock(best, nowNs)
        return best
    }

    /** The highest-scoring box under the reticle (near-ties go to the smaller box), else a confident box nearby. */
    private fun selectCenter(n: Int, get: (Int) -> RawDetection, crop: CropWindow): RawDetection? {
        var best: RawDetection? = null
        var bestKey = -1f
        for (i in 0 until n) {
            val r = get(i)
            toFrame(r, crop)
            if (!(focusU in box[0]..box[2] && focusV in box[1]..box[3])) continue
            val key = r.score - 0.15f * r.area
            if (key > bestKey) { bestKey = key; best = r }
        }
        if (best == null) {
            var bestDist = CENTER_NEAR
            for (i in 0 until n) {
                val r = get(i)
                if (r.score < 0.5f) continue
                toFrame(r, crop)
                val d = hypot((box[0] + box[2]) / 2f - focusU, (box[1] + box[3]) / 2f - focusV)
                if (d < bestDist) { bestDist = d; best = r }
            }
        }
        if (best != null) toFrame(best, crop)
        return best
    }

    private fun lock(r: RawDetection, nowNs: Long) {
        tracking = true
        box.copyInto(tracked)
        trackedClass = r.classIndex
        lastHitNs = nowNs
        // Next crop follows the object.
        focusU = ((box[0] + box[2]) / 2f).coerceIn(0f, 1f)
        focusV = ((box[1] + box[3]) / 2f).coerceIn(0f, 1f)
    }

    private fun stopTracking() {
        tracking = false
        awaitingTap = false
        trackedClass = -1
        focusU = 0.5f
        focusV = 0.5f
    }

    private fun toFrame(r: RawDetection, crop: CropWindow) {
        box[0] = crop.toFrameU(r.left)
        box[1] = crop.toFrameV(r.top)
        box[2] = crop.toFrameU(r.right)
        box[3] = crop.toFrameV(r.bottom)
    }

    companion object {
        /** A tracked object missing for this long is dropped. */
        const val LOST_AFTER_NS = 1_500_000_000L
        private const val MIN_IOU = 0.15f
        private const val SAME_CLASS_BONUS = 0.2f
        private const val TAP_NEAR = 0.08f
        private const val CENTER_NEAR = 0.15f

        fun iou(a: FloatArray, b: FloatArray): Float {
            val iw = min(a[2], b[2]) - max(a[0], b[0])
            val ih = min(a[3], b[3]) - max(a[1], b[1])
            if (iw <= 0f || ih <= 0f) return 0f
            val inter = iw * ih
            val union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
            return if (union <= 0f) 0f else inter / union
        }
    }
}
