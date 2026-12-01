package com.daydream.membrane.gl

/** Layout of the glyph atlas. All sizes are atlas pixels at [fontPx]. */
class GlyphMetrics(
    val fontPx: Float,
    val pad: Int,
    val cols: Int,
    val cellW: Int,
    val cellH: Int,
    val advance: Float,
    val atlasW: Int,
    val atlasH: Int,
) {
    // Atlas order: ASCII 32..126 followed by EXTRA_CHARS.
    private val ascii = IntArray(128) { -1 }

    init {
        for (c in 32..126) ascii[c] = c - 32
    }

    fun indexOf(ch: Char): Int {
        val code = ch.code
        if (code < 128) return ascii[code].let { if (it < 0) ascii['?'.code] else it }
        val e = EXTRA_CHARS.indexOf(ch)
        return if (e >= 0) 95 + e else ascii['?'.code]
    }

    companion object {
        const val EXTRA_CHARS = "·▸•°×"
        const val GLYPH_COUNT = 95 + EXTRA_CHARS.length
    }
}

/**
 * CPU-side quads for [TextBatch]. Monospace makes layout a multiply. Pure Kotlin.
 * Vertex layout: pos(2) uv(2) rgba(4) glow(1).
 */
class TextGeometry(val metrics: GlyphMetrics, val maxGlyphs: Int = 4096) {
    val data = FloatArray(maxGlyphs * 4 * FLOATS)
    var glyphs = 0
        private set

    /** Global alpha multiplier, like [ShapeGeometry.opacity]. */
    var opacity = 1f

    fun begin() { glyphs = 0; opacity = 1f }

    /** Width in px of [len] characters at [sizePx] with extra [spacing] px between glyphs. */
    fun width(len: Int, sizePx: Float, spacing: Float = 0f): Float =
        if (len == 0) 0f else len * metrics.advance * sizePx / metrics.fontPx + (len - 1) * spacing

    /**
     * Draws [text] with its top-left at ([x], [y]). [sizePx] is the font size (em height).
     * [glow] 0..1 scales the blurred halo. Returns the x just past the last glyph.
     */
    fun draw(text: CharSequence, x: Float, y: Float, sizePx: Float, c: Color,
             glow: Float = 0.5f, spacing: Float = 0f): Float {
        val m = metrics
        val k = sizePx / m.fontPx
        val adv = m.advance * k + spacing
        val w = m.cellW * k
        val h = m.cellH * k
        val pad = m.pad * k
        var pen = x
        val top = y - pad
        val alpha = c.a * opacity
        val du = m.cellW.toFloat() / m.atlasW
        val dv = m.cellH.toFloat() / m.atlasH
        for (i in text.indices) {
            val ch = text[i]
            if (ch != ' ' && glyphs < maxGlyphs) {
                val gi = m.indexOf(ch)
                val u0 = ((gi % m.cols) * m.cellW).toFloat() / m.atlasW
                val v0 = ((gi / m.cols) * m.cellH).toFloat() / m.atlasH
                val x0 = pen - pad
                var o = glyphs * 4 * FLOATS
                o = put(o, x0, top, u0, v0, c, alpha, glow)
                o = put(o, x0, top + h, u0, v0 + dv, c, alpha, glow)
                o = put(o, x0 + w, top, u0 + du, v0, c, alpha, glow)
                put(o, x0 + w, top + h, u0 + du, v0 + dv, c, alpha, glow)
                glyphs++
            }
            pen += adv
        }
        return pen - spacing
    }

    /** Right-aligned variant: the text ends at [right]. */
    fun drawRight(text: CharSequence, right: Float, y: Float, sizePx: Float, c: Color,
                  glow: Float = 0.5f, spacing: Float = 0f) {
        draw(text, right - width(text.length, sizePx, spacing), y, sizePx, c, glow, spacing)
    }

    private fun put(o: Int, x: Float, y: Float, u: Float, v: Float, c: Color, alpha: Float, glow: Float): Int {
        val a = data
        a[o] = x; a[o + 1] = y; a[o + 2] = u; a[o + 3] = v
        a[o + 4] = c.r; a[o + 5] = c.g; a[o + 6] = c.b; a[o + 7] = alpha
        a[o + 8] = glow
        return o + FLOATS
    }

    companion object {
        const val FLOATS = 9
    }
}
