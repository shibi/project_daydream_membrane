package com.daydream.membrane.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetSelectorTest {

    private fun det(cls: Int, l: Float, t: Float, r: Float, b: Float, score: Float = 0.8f) = RawDetection().apply {
        classIndex = cls; this.score = score; left = l; top = t; right = r; bottom = b
    }

    /** A crop covering the whole frame, so crop and frame coordinates are the same. */
    private fun full() = CropWindow().apply { centerOn(0.5f, 0.5f, 1f, 1f) }

    @Test
    fun cropStaysInsideFrame() {
        val c = CropWindow()
        c.centerOn(0.95f, 0.05f, 0.5f, 0.6f)
        assertEquals(0.75f, c.cu, 1e-6f)
        assertEquals(0.3f, c.cv, 1e-6f)
        assertEquals(0.5f, c.toFrameU(0f), 1e-6f)
        assertEquals(1.0f, c.toFrameU(1f), 1e-6f)
    }

    @Test
    fun tapPicksSmallestBoxUnderFinger() {
        val sel = TargetSelector()
        val table = det(60, 0f, 0f, 1f, 1f)
        val cup = det(41, 0.6f, 0.6f, 0.8f, 0.8f, score = 0.5f)
        val dets = listOf(table, cup)
        sel.requestTap(0.7f, 0.7f, 1)
        assertTrue(sel.beginFrame())
        assertSame(cup, sel.select(dets.size, dets::get, full(), 0))
        assertTrue(sel.tracking)
        assertTrue(sel.justLocked)
        assertEquals(1, sel.handledTapSeq)
        assertEquals(0.7f, sel.focusU, 1e-6f) // next crop centers on the cup
    }

    @Test
    fun trackingFollowsTheObjectByOverlap() {
        val sel = TargetSelector()
        val cup = det(41, 0.6f, 0.6f, 0.8f, 0.8f)
        sel.requestTap(0.7f, 0.7f, 1)
        sel.beginFrame()
        sel.select(1, listOf(cup)::get, full(), 0)

        // Camera moved: the cup shifted left, a bigger bowl appeared at the center.
        val moved = det(41, 0.5f, 0.6f, 0.7f, 0.8f)
        val bowl = det(45, 0.3f, 0.3f, 0.7f, 0.7f, score = 0.95f)
        sel.beginFrame()
        assertSame(moved, sel.select(2, listOf(bowl, moved)::get, full(), 80_000_000))
        assertFalse(sel.justLocked)
        assertEquals(0.6f, sel.focusU, 1e-6f)
    }

    @Test
    fun lostObjectReturnsToCenterAfterTimeout() {
        val sel = TargetSelector()
        sel.requestTap(0.7f, 0.7f, 1)
        sel.beginFrame()
        sel.select(1, listOf(det(41, 0.6f, 0.6f, 0.8f, 0.8f))::get, full(), 0)
        sel.beginFrame()
        assertNull(sel.select(0, { error("none") }, full(), 1_000_000_000))
        assertTrue(sel.tracking)
        sel.beginFrame()
        assertNull(sel.select(0, { error("none") }, full(), 1_600_000_000))
        assertFalse(sel.tracking)
        assertEquals(0.5f, sel.focusU, 1e-6f)
    }

    @Test
    fun tapOnEmptySpaceMissesAndGoesBackToCenter() {
        val sel = TargetSelector()
        sel.requestTap(0.1f, 0.1f, 3)
        sel.beginFrame()
        assertNull(sel.select(1, listOf(det(41, 0.6f, 0.6f, 0.8f, 0.8f))::get, full(), 0))
        assertTrue(sel.lastTapMissed)
        assertFalse(sel.tracking)
        assertEquals(0.5f, sel.focusU, 1e-6f)
        // Next frame is ordinary center mode again.
        sel.beginFrame()
        assertFalse(sel.lastTapMissed)
        assertNotNull(sel.select(1, listOf(det(41, 0.4f, 0.4f, 0.6f, 0.6f))::get, full(), 0))
    }

    @Test
    fun tapModeSkipsInferenceUntilTapped() {
        val sel = TargetSelector()
        sel.mode = TargetMode.TAP
        assertFalse(sel.beginFrame())
        sel.requestTap(0.5f, 0.5f, 1)
        assertTrue(sel.beginFrame())
    }

    @Test
    fun centerModeIgnoresTaps() {
        val sel = TargetSelector()
        sel.mode = TargetMode.CENTER
        sel.requestTap(0.9f, 0.9f, 1)
        assertTrue(sel.beginFrame())
        assertEquals(0.5f, sel.focusU, 1e-6f)
        assertFalse(sel.tracking)
    }
}
