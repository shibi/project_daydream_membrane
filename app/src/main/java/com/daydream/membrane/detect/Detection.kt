package com.daydream.membrane.detect

/**
 * One detector result for the object at the center of the view.
 *
 * Box coordinates are normalized (0..1, y down) in the *upright analysis frame*, i.e. the
 * camera image rotated so it matches the current display orientation. The GL thread maps
 * them to screen space with [FillCrop], using the same mapping the camera background uses.
 */
class DetectionFrame(
    /** Label of the object at the center, or null when nothing confident is there. */
    val label: String?,
    val score: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Upright analysis frame width / height. */
    val frameAspect: Float,
    /** Horizontal and vertical field of view of the upright frame, radians. */
    val fovX: Float,
    val fovY: Float,
    val inferenceMs: Float,
    val backend: String,
    val timestampNs: Long,
    /** Where the detector was looking (frame-normalized): the center, a tap, or a tracked object. */
    val focusU: Float = 0.5f,
    val focusV: Float = 0.5f,
    /** True while the target is an object the user tapped (and is being tracked). */
    val tapLocked: Boolean = false,
    /** True on the frame where a tap locked onto a new object: switch label immediately. */
    val newLock: Boolean = false,
    /** True on the frame where a tap found nothing. */
    val tapMissed: Boolean = false,
    /** Sequence number of the last tap the detector has handled. */
    val tapSeq: Int = 0,
    /** False when inference was skipped (TAP mode, nothing tapped yet). */
    val active: Boolean = true,
)

/** Detector output before center selection, normalized to the detector's input crop. */
class RawDetection {
    var classIndex = 0
    var score = 0f
    var left = 0f
    var top = 0f
    var right = 0f
    var bottom = 0f

    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
    val area get() = (right - left).coerceAtLeast(0f) * (bottom - top).coerceAtLeast(0f)
}

/**
 * Center-crop "fill" mapping between a camera frame and the screen, shared by the camera
 * background shader and the HUD so that boxes line up with the pixels underneath them.
 */
object FillCrop {
    /** Fraction of the frame visible along x for a frame of [frameAspect] on a screen of [screenAspect]. */
    fun visibleX(frameAspect: Float, screenAspect: Float) = minOf(1f, screenAspect / frameAspect)
    fun visibleY(frameAspect: Float, screenAspect: Float) = minOf(1f, frameAspect / screenAspect)

    fun frameToScreenX(u: Float, frameAspect: Float, screenAspect: Float) =
        (u - 0.5f) / visibleX(frameAspect, screenAspect) + 0.5f

    fun frameToScreenY(v: Float, frameAspect: Float, screenAspect: Float) =
        (v - 0.5f) / visibleY(frameAspect, screenAspect) + 0.5f

    fun screenToFrameX(x: Float, frameAspect: Float, screenAspect: Float) =
        (x - 0.5f) * visibleX(frameAspect, screenAspect) + 0.5f

    fun screenToFrameY(y: Float, frameAspect: Float, screenAspect: Float) =
        (y - 0.5f) * visibleY(frameAspect, screenAspect) + 0.5f
}
