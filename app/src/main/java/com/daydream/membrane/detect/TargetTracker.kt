package com.daydream.membrane.detect

import kotlin.math.exp

/**
 * Turns ~12 Hz detector results into smooth 60 fps HUD state. Runs on the GL thread only.
 *
 * - The box eases toward the latest detection (critically damped exponential smoothing).
 * - A new label must win two detections in a row before it replaces the current one, so the
 *   panel doesn't flicker between near-tied classes.
 * - Visibility fades in on lock and fades out ~0.45 s after the target is lost.
 */
class TargetTracker {
    var label: String? = null
        private set
    var score = 0f
        private set
    /** Smoothed box, upright frame coordinates (left, top, right, bottom). */
    val box = FloatArray(4)
    var visibility = 0f
        private set
    var lockedSinceNs = 0L
        private set

    // Telemetry of the most recent detection, for the panel.
    var frameAspect = 4f / 3f
        private set
    var fovX = 1.1f
        private set
    var fovY = 0.85f
        private set
    var inferenceMs = 0f
        private set
    var backend = "--"
        private set
    var detectionHz = 0f
        private set

    /** Ring buffer of recent confidence values (0 when nothing was locked). */
    val history = FloatArray(HISTORY)
    var historyHead = 0
        private set
    var historySize = 0
        private set

    /** Incremented whenever the displayed label changes, so the UI can cache strings. */
    var labelVersion = 0
        private set

    private val target = FloatArray(4)
    private var targetScore = 0f
    private var lastSeenNs = 0L
    private var lastDetectionNs = 0L
    private var pendingLabel: String? = null
    private var pendingCount = 0

    val isLocked get() = label != null && visibility > 0.5f

    fun onDetection(f: DetectionFrame) {
        if (lastDetectionNs != 0L) {
            val dt = (f.timestampNs - lastDetectionNs) / 1e9f
            if (dt > 0f) detectionHz += (1f / dt - detectionHz) * 0.2f
        }
        lastDetectionNs = f.timestampNs
        frameAspect = f.frameAspect
        fovX = f.fovX
        fovY = f.fovY
        inferenceMs += (f.inferenceMs - inferenceMs) * 0.3f
        backend = f.backend

        val detLabel = f.label
        history[historyHead] = if (detLabel != null) f.score else 0f
        historyHead = (historyHead + 1) % HISTORY
        if (historySize < HISTORY) historySize++

        if (detLabel == null) return

        target[0] = f.left; target[1] = f.top; target[2] = f.right; target[3] = f.bottom
        lastSeenNs = f.timestampNs

        when {
            // A fresh tap lock (or reacquiring after a fade-out) switches immediately and snaps the box.
            f.newLock || label == null || visibility < 0.05f -> {
                adopt(detLabel, f.timestampNs)
                target.copyInto(box)
                score = f.score
                targetScore = f.score
            }
            detLabel == label -> {
                pendingLabel = null
                pendingCount = 0
                targetScore = f.score
            }
            else -> {
                if (detLabel == pendingLabel) pendingCount++ else {
                    pendingLabel = detLabel
                    pendingCount = 1
                }
                if (pendingCount >= 2) {
                    adopt(detLabel, f.timestampNs)
                    targetScore = f.score
                }
            }
        }
    }

    private fun adopt(newLabel: String, nowNs: Long) {
        if (newLabel != label) {
            label = newLabel
            labelVersion++
            lockedSinceNs = nowNs
        }
        pendingLabel = null
        pendingCount = 0
    }

    /** Advance smoothing by [dtSec]; [nowNs] uses the same clock as detection timestamps. */
    fun step(nowNs: Long, dtSec: Float) {
        val kBox = 1f - exp(-dtSec * BOX_RATE)
        for (i in 0 until 4) box[i] += (target[i] - box[i]) * kBox
        score += (targetScore - score) * (1f - exp(-dtSec * 6f))

        val seen = label != null && nowNs - lastSeenNs < LOST_AFTER_NS
        val goal = if (seen) 1f else 0f
        val rate = if (seen) 9f else 6f
        visibility += (goal - visibility) * (1f - exp(-dtSec * rate))
        if (!seen && visibility < 0.01f && label != null) {
            label = null
            labelVersion++
            visibility = 0f
        }
    }

    companion object {
        const val HISTORY = 64
        private const val BOX_RATE = 14f
        private const val LOST_AFTER_NS = 450_000_000L
    }
}
