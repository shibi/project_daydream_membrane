package com.daydream.membrane.hud

import com.daydream.membrane.detect.DetectionFrame
import com.daydream.membrane.detect.TargetMode
import org.junit.Assert.assertEquals
import org.junit.Test

class AimStateTest {
    private fun frame(seq: Int, locked: Boolean = false, missed: Boolean = false) =
        DetectionFrame("cup", 0.8f, 0.4f, 0.4f, 0.6f, 0.6f, 4f / 3f, 1f, 0.8f, 20f, "GPU", 0,
            tapLocked = locked, tapMissed = missed, tapSeq = seq)

    @Test
    fun tapThenLockThenLose() {
        val aim = AimState()
        val seq = aim.onTap(100f, 200f, 0)
        assertEquals(AimState.Phase.TAP_PENDING, aim.phase)
        aim.onDetection(frame(seq - 1), 0) // stale frame from before the tap is ignored
        assertEquals(AimState.Phase.TAP_PENDING, aim.phase)
        aim.onDetection(frame(seq, locked = true), 0)
        assertEquals(AimState.Phase.LOCKED, aim.phase)
        aim.onDetection(frame(seq, locked = false), 0)
        assertEquals(AimState.Phase.CENTER, aim.phase)
    }

    @Test
    fun missInTapModeGoesIdle() {
        val aim = AimState()
        aim.mode = TargetMode.TAP
        assertEquals(AimState.Phase.IDLE, aim.phase)
        val seq = aim.onTap(10f, 10f, 0)
        aim.onDetection(frame(seq, missed = true), 5)
        assertEquals(AimState.Phase.IDLE, aim.phase)
        assertEquals(5L, aim.missTimeNs)
    }

    @Test
    fun reticleJumpsToTapAndAnimates() {
        val aim = AimState()
        aim.step(0.016f, 1000f, 500f, 0f, 0f)
        assertEquals(500f, aim.reticleX, 1e-3f)
        aim.onTap(800f, 100f, 1_000_000_000)
        repeat(30) { aim.step(0.016f, 1000f, 500f, 0f, 0f) }
        assertEquals(800f, aim.reticleX, 1f)
        assertEquals(2.2f, aim.reticleScale(1_000_000_000), 1e-3f)
        assertEquals(1f, aim.reticleScale(1_400_000_000), 1e-3f)
        assertEquals(-1, AimState().apply { mode = TargetMode.CENTER }.onTap(1f, 1f, 0))
    }
}
