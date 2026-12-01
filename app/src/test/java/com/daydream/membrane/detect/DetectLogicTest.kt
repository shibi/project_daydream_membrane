package com.daydream.membrane.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectLogicTest {

    private fun frame(label: String?, ts: Long, score: Float = 0.8f, l: Float = 0.4f, t: Float = 0.4f, r: Float = 0.6f, b: Float = 0.6f) =
        DetectionFrame(label, score, l, t, r, b, 4f / 3f, 1.1f, 0.85f, 20f, "CPU", ts)

    /** Feeds a detection, then renders ~83 ms of frames like the GL thread does between detections. */
    private fun TargetTracker.feed(f: DetectionFrame) {
        onDetection(f)
        var now = f.timestampNs
        repeat(5) { now += 16_666_667; step(now, 1f / 60f) }
    }

    @Test
    fun fillCropRoundTrips() {
        for ((fa, sa) in listOf(4f / 3f to 16f / 9f, 4f / 3f to 3f / 4f, 16f / 9f to 16f / 9f)) {
            for (v in listOf(0f, 0.25f, 0.5f, 0.9f)) {
                val sx = FillCrop.frameToScreenX(v, fa, sa)
                val sy = FillCrop.frameToScreenY(v, fa, sa)
                assertEquals(v, FillCrop.screenToFrameX(sx, fa, sa), 1e-5f)
                assertEquals(v, FillCrop.screenToFrameY(sy, fa, sa), 1e-5f)
            }
        }
        // A 4:3 frame on a 16:9 screen fills the width and crops the top and bottom.
        assertEquals(1f, FillCrop.visibleX(4f / 3f, 16f / 9f), 1e-6f)
        assertEquals(0.75f, FillCrop.visibleY(4f / 3f, 16f / 9f), 1e-6f)
    }

    @Test
    fun trackerLocksImmediatelyThenNeedsTwoVotesToSwitch() {
        val tr = TargetTracker()
        tr.feed(frame("cup", 0))
        assertEquals("cup", tr.label)
        tr.feed(frame("bowl", 83_000_000))
        assertEquals("cup", tr.label)
        tr.feed(frame("bowl", 166_000_000))
        assertEquals("bowl", tr.label)
    }

    @Test
    fun trackerSmoothsBoxAndFadesOut() {
        val tr = TargetTracker()
        tr.feed(frame("cup", 0))
        tr.onDetection(frame("cup", 83_000_000, l = 0.2f, t = 0.4f, r = 0.4f, b = 0.6f))
        var now = 83_000_000L
        tr.step(now, 1f / 60f)
        assertTrue("box eases, not jumps", tr.box[0] in 0.2f..0.4f && tr.box[0] > 0.21f)
        repeat(60) { now += 16_666_667; tr.step(now, 1f / 60f) }
        assertEquals(0.2f, tr.box[0], 1e-3f)
        // No detections for ~3 s -> target fades and is dropped.
        repeat(180) { now += 16_666_667; tr.step(now, 1f / 60f) }
        assertNull(tr.label)
    }

    @Test
    fun distanceEstimateIsPlausible() {
        // A 0.10 m cup spanning 20% of a ~60° horizontal FOV is roughly 0.4 m away.
        val d = ObjectCatalog.estimateDistanceM("cup", 0.2f, 0.1f, Math.toRadians(60.0).toFloat(), Math.toRadians(47.0).toFloat())
        assertEquals(0.43f, d, 0.05f)
        assertTrue(ObjectCatalog.estimateDistanceM("unknown thing", 0.2f, 0.2f, 1f, 1f).isNaN())
    }
}
