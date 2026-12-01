package com.daydream.membrane.hud

import com.daydream.membrane.detect.DetectionFrame
import com.daydream.membrane.detect.TargetMode
import kotlin.math.exp

/**
 * Where the reticle is and what it is doing: sitting at the center, jumping to a tap and
 * waiting for the detector, or locked onto a tapped object. GL thread only (taps are
 * forwarded with GLSurfaceView.queueEvent).
 */
class AimState {
    enum class Phase { CENTER, IDLE, TAP_PENDING, LOCKED }

    var mode = TargetMode.BOTH
        set(value) {
            if (field != value) {
                field = value
                phase = basePhase()
            }
        }

    var phase = Phase.CENTER
        private set

    /** Sequence number of the latest tap; sent along with the tap to the detector. */
    var tapSeq = 0
        private set

    var tapX = 0f
        private set
    var tapY = 0f
        private set
    var tapTimeNs = 0L
        private set
    var lockTimeNs = 0L
        private set
    var missTimeNs = 0L
        private set

    /** Smoothed reticle position in screen px. NaN until the first frame. */
    var reticleX = Float.NaN
        private set
    var reticleY = Float.NaN
        private set

    /** Registers a tap at screen ([x], [y]). Returns the tap's sequence number, or -1 if taps are off. */
    fun onTap(x: Float, y: Float, nowNs: Long): Int {
        if (mode == TargetMode.CENTER) return -1
        tapSeq++
        tapX = x
        tapY = y
        tapTimeNs = nowNs
        phase = Phase.TAP_PENDING
        return tapSeq
    }

    fun reset() {
        phase = basePhase()
    }

    fun onDetection(f: DetectionFrame, nowNs: Long) {
        if (f.tapSeq < tapSeq) return // detector hasn't seen the latest tap yet
        when {
            f.tapMissed -> {
                missTimeNs = nowNs
                phase = basePhase()
            }
            f.tapLocked -> {
                if (phase != Phase.LOCKED) lockTimeNs = nowNs
                phase = Phase.LOCKED
            }
            phase == Phase.LOCKED || phase == Phase.TAP_PENDING -> phase = basePhase()
        }
    }

    /** Moves the reticle toward its target. [targetX]/[targetY] is the locked object's center. */
    fun step(dtSec: Float, screenW: Float, screenH: Float, targetX: Float, targetY: Float) {
        val (tx, ty) = when (phase) {
            Phase.CENTER, Phase.IDLE -> screenW / 2f to screenH / 2f
            Phase.TAP_PENDING -> tapX to tapY
            Phase.LOCKED -> targetX to targetY
        }
        if (reticleX.isNaN()) {
            reticleX = tx; reticleY = ty
            return
        }
        // Fast jump to a tap, gentler follow otherwise.
        val rate = if (phase == Phase.TAP_PENDING) 30f else 12f
        val k = 1f - exp(-dtSec * rate)
        reticleX += (tx - reticleX) * k
        reticleY += (ty - reticleY) * k
    }

    /** Lock-on animation: ring scale that shrinks from 2.2x to 1x over 350 ms after a tap. */
    fun reticleScale(nowNs: Long): Float {
        val t = ((nowNs - tapTimeNs) / 350_000_000f).coerceIn(0f, 1f)
        val e = 1f - (1f - t) * (1f - t) * (1f - t)
        return if (tapTimeNs == 0L) 1f else 1f + 1.2f * (1f - e)
    }

    private fun basePhase() = if (mode == TargetMode.TAP) Phase.IDLE else Phase.CENTER
}
