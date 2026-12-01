package com.daydream.membrane.gl

import kotlin.math.sqrt

/**
 * CPU-side geometry for [ShapeBatch]: signed-distance-field shape quads.
 *
 * Every primitive is a quad whose fragment shader evaluates an analytic SDF, which gives
 * resolution-independent anti-aliasing and a cheap exponential "glow" halo without any
 * offscreen blur passes. Coordinates are screen pixels, origin top-left, y down.
 * Colors are straight (non-premultiplied) RGBA 0..1; the shader premultiplies.
 *
 * Pure Kotlin (no GL calls), so the HUD layout can be exercised off-device.
 */
class ShapeGeometry(val maxQuads: Int = 2048) {
    val data = FloatArray(maxQuads * 4 * FLOATS)
    var quads = 0
        private set

    /** Multiplies the alpha of everything added until changed; used to fade HUD groups. */
    var opacity = 1f

    fun begin() { quads = 0; opacity = 1f }

    // ---- primitives -------------------------------------------------------------------

    /** Filled box with optional chamfered top-right / bottom-left corners and scanlines. */
    fun boxFill(cx: Float, cy: Float, hw: Float, hh: Float, chamfer: Float, c: Color, scanlines: Float = 0f) {
        axisQuad(cx, cy, hw + 2f, hh + 2f, c, T_BOX_FILL, hw, hh, chamfer, 0f, 0f, scanlines, 0f)
    }

    fun rectFill(x0: Float, y0: Float, x1: Float, y1: Float, c: Color) =
        boxFill((x0 + x1) / 2f, (y0 + y1) / 2f, (x1 - x0) / 2f, (y1 - y0) / 2f, 0f, c)

    /** Box outline of [width] px with a [glow] px halo. */
    fun boxStroke(cx: Float, cy: Float, hw: Float, hh: Float, chamfer: Float, width: Float, c: Color, glow: Float = 0f) {
        val m = width + glow * 3f + 2f
        axisQuad(cx, cy, hw + m, hh + m, c, T_BOX_STROKE, hw, hh, chamfer, width, glow, 0f, 0f)
    }

    /** Line segment with round caps. */
    fun line(x0: Float, y0: Float, x1: Float, y1: Float, width: Float, c: Color, glow: Float = 0f) {
        if (quads >= maxQuads) return
        var dx = x1 - x0
        var dy = y1 - y0
        val len = sqrt(dx * dx + dy * dy)
        if (len < 1e-3f) { dx = 1f; dy = 0f } else { dx /= len; dy /= len }
        val nx = -dy
        val ny = dx
        val m = width * 0.5f + glow * 3f + 2f
        val bx = x1 - x0
        val by = y1 - y0
        // Corners: a - d*m ± n*m, b + d*m ± n*m; local coordinates are relative to a.
        val ax0 = -dx * m + nx * m; val ay0 = -dy * m + ny * m
        val ax1 = -dx * m - nx * m; val ay1 = -dy * m - ny * m
        val bx0 = bx + dx * m + nx * m; val by0 = by + dy * m + ny * m
        val bx1 = bx + dx * m - nx * m; val by1 = by + dy * m - ny * m
        var o = quads * 4 * FLOATS
        o = vertex(o, x0 + ax0, y0 + ay0, ax0, ay0, c, T_SEGMENT, bx, by, width * 0.5f, glow, 0f, 0f)
        o = vertex(o, x0 + ax1, y0 + ay1, ax1, ay1, c, T_SEGMENT, bx, by, width * 0.5f, glow, 0f, 0f)
        o = vertex(o, x0 + bx0, y0 + by0, bx0, by0, c, T_SEGMENT, bx, by, width * 0.5f, glow, 0f, 0f)
        vertex(o, x0 + bx1, y0 + by1, bx1, by1, c, T_SEGMENT, bx, by, width * 0.5f, glow, 0f, 0f)
        quads++
    }

    fun polyline(c: Color, width: Float, glow: Float, vararg xy: Float) {
        var i = 0
        while (i + 3 < xy.size) {
            line(xy[i], xy[i + 1], xy[i + 2], xy[i + 3], width, c, glow)
            i += 2
        }
    }

    /**
     * Ring of [radius] and [width]. With [gaps] > 0 the ring is broken into arcs by
     * [gaps] gaps of [gapPx] px each, rotated by [phaseTurns] (0..1).
     */
    fun ring(cx: Float, cy: Float, radius: Float, width: Float, c: Color, glow: Float = 0f,
             gaps: Int = 0, gapPx: Float = 0f, phaseTurns: Float = 0f) {
        val m = radius + width + glow * 3f + 2f
        axisQuad(cx, cy, m, m, c, T_RING, radius, width * 0.5f, gaps.toFloat(), 0f, glow, gapPx * 0.5f, phaseTurns)
    }

    fun disc(cx: Float, cy: Float, radius: Float, c: Color, glow: Float = 0f) {
        val m = radius + glow * 3f + 2f
        axisQuad(cx, cy, m, m, c, T_DISC, radius, 0f, 0f, 0f, glow, 0f, 0f)
    }

    /** Filled arrowhead with its tip at ([tipX], [tipY]) pointing right. */
    fun arrowRight(tipX: Float, tipY: Float, size: Float, c: Color, glow: Float = 0f) {
        val cx = tipX - size * 0.5f
        val m = size + glow * 3f + 2f
        axisQuad(cx, tipY, m, m, c, T_ARROW, size * 0.5f, 0f, 0f, 0f, glow, 0f, 0f)
    }

    // ---- internals --------------------------------------------------------------------

    private fun axisQuad(cx: Float, cy: Float, ex: Float, ey: Float, c: Color, type: Float,
                         s1: Float, s2: Float, s3: Float, stroke: Float, glow: Float, extra: Float, extra2: Float) {
        if (quads >= maxQuads) return
        var o = quads * 4 * FLOATS
        o = vertex(o, cx - ex, cy - ey, -ex, -ey, c, type, s1, s2, s3, stroke, glow, extra, extra2)
        o = vertex(o, cx - ex, cy + ey, -ex, ey, c, type, s1, s2, s3, stroke, glow, extra, extra2)
        o = vertex(o, cx + ex, cy - ey, ex, -ey, c, type, s1, s2, s3, stroke, glow, extra, extra2)
        vertex(o, cx + ex, cy + ey, ex, ey, c, type, s1, s2, s3, stroke, glow, extra, extra2)
        quads++
    }

    /** Segment variant: shape = (type, bx, by, halfWidth), style = (0, glow, 0, 0). */
    private fun vertex(o: Int, x: Float, y: Float, lx: Float, ly: Float, c: Color, type: Float,
                       bx: Float, by: Float, halfW: Float, glow: Float, extra: Float, extra2: Float): Int =
        vertex(o, x, y, lx, ly, c, type, bx, by, halfW, 0f, glow, extra, extra2)

    private fun vertex(o: Int, x: Float, y: Float, lx: Float, ly: Float, c: Color, type: Float,
                       s1: Float, s2: Float, s3: Float, stroke: Float, glow: Float, extra: Float, extra2: Float): Int {
        val a = data
        a[o] = x; a[o + 1] = y; a[o + 2] = lx; a[o + 3] = ly
        a[o + 4] = c.r; a[o + 5] = c.g; a[o + 6] = c.b; a[o + 7] = c.a * opacity
        a[o + 8] = type; a[o + 9] = s1; a[o + 10] = s2; a[o + 11] = s3
        a[o + 12] = stroke; a[o + 13] = glow; a[o + 14] = extra; a[o + 15] = extra2
        return o + FLOATS
    }

    companion object {
        const val FLOATS = 16
        private const val T_BOX_FILL = 0f
        private const val T_BOX_STROKE = 1f
        private const val T_SEGMENT = 2f
        private const val T_RING = 3f
        private const val T_DISC = 4f
        private const val T_ARROW = 5f
    }
}
