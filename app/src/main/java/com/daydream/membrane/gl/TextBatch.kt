package com.daydream.membrane.gl

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES30
import android.opengl.GLUtils
import kotlin.math.ceil

/**
 * Monospace glyph-atlas text renderer.
 *
 * The atlas is rasterized once at startup with the platform monospace font. Each texel holds
 * the sharp glyph coverage in R and a blurred copy in G, so the shader can add a soft glow
 * around text for free. Because the font is monospace, layout is a multiply, and all text for
 * a frame goes out in a single draw call.
 */
class TextBatch(maxGlyphs: Int = 4096) {
    private val program = GlUtil.program(VS, FS)
    private val uScreen = GLES30.glGetUniformLocation(program, "uScreen")
    private val uAtlas = GLES30.glGetUniformLocation(program, "uAtlas")
    private val vao: Int
    private val vbo: Int
    private val ibo: Int
    private val texture: Int
    val geo: TextGeometry
    private val gpu: java.nio.FloatBuffer

    init {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = FONT_PX
            color = android.graphics.Color.WHITE
        }
        val fm = paint.fontMetrics
        val advance = paint.measureText("M")
        val ascent = -fm.ascent
        val cellW = ceil(advance).toInt() + PAD * 2
        val cellH = ceil(fm.descent - fm.ascent).toInt() + PAD * 2

        val chars = StringBuilder()
        for (c in 32..126) chars.append(c.toChar())
        chars.append(GlyphMetrics.EXTRA_CHARS)
        val count = chars.length
        val rows = (count + COLS - 1) / COLS
        val atlasW = cellW * COLS
        val atlasH = cellH * rows
        geo = TextGeometry(GlyphMetrics(FONT_PX, PAD, COLS, cellW, cellH, advance, atlasW, atlasH), maxGlyphs)
        gpu = GlUtil.floatBuffer(geo.data.size)

        val sharp = Bitmap.createBitmap(atlasW, atlasH, Bitmap.Config.ARGB_8888)
        val blurred = Bitmap.createBitmap(atlasW, atlasH, Bitmap.Config.ARGB_8888)
        val cs = Canvas(sharp)
        val cb = Canvas(blurred)
        val blurPaint = Paint(paint).apply { maskFilter = BlurMaskFilter(PAD * 0.6f, BlurMaskFilter.Blur.NORMAL) }
        for (i in 0 until count) {
            val ch = chars[i]
            val x = (i % COLS) * cellW + PAD.toFloat()
            val y = (i / COLS) * cellH + PAD + ascent
            val s = ch.toString()
            cs.drawText(s, x, y, paint)
            cb.drawText(s, x, y, blurPaint)
        }
        val a = IntArray(atlasW * atlasH)
        val b = IntArray(atlasW * atlasH)
        sharp.getPixels(a, 0, atlasW, 0, 0, atlasW, atlasH)
        blurred.getPixels(b, 0, atlasW, 0, 0, atlasW, atlasH)
        for (i in a.indices) {
            val sa = a[i] ushr 24
            val ba = b[i] ushr 24
            a[i] = (0xFF shl 24) or (sa shl 16) or (ba shl 8)
        }
        sharp.setPixels(a, 0, atlasW, 0, 0, atlasW, atlasH)
        blurred.recycle()

        val ids = IntArray(4)
        GLES30.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, sharp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        sharp.recycle()

        GLES30.glGenVertexArrays(1, ids, 1)
        GLES30.glGenBuffers(2, ids, 2)
        vao = ids[1]; vbo = ids[2]; ibo = ids[3]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, geo.data.size * 4, null, GLES30.GL_STREAM_DRAW)
        val stride = TextGeometry.FLOATS * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 8)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 4, GLES30.GL_FLOAT, false, stride, 16)
        GLES30.glEnableVertexAttribArray(3)
        GLES30.glVertexAttribPointer(3, 1, GLES30.GL_FLOAT, false, stride, 32)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
        val idx = GlUtil.quadIndices(geo.maxGlyphs)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, idx.capacity() * 2, idx, GLES30.GL_STATIC_DRAW)
        GLES30.glBindVertexArray(0)
    }

    fun flush(screenW: Int, screenH: Int) {
        val glyphs = geo.glyphs
        if (glyphs == 0) return
        val n = glyphs * 4 * TextGeometry.FLOATS
        gpu.clear()
        gpu.put(geo.data, 0, n)
        gpu.flip()
        GLES30.glUseProgram(program)
        GLES30.glUniform2f(uScreen, screenW.toFloat(), screenH.toFloat())
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(uAtlas, 0)
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, geo.data.size * 4, null, GLES30.GL_STREAM_DRAW)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, n * 4, gpu)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, glyphs * 6, GLES30.GL_UNSIGNED_SHORT, 0)
        GLES30.glBindVertexArray(0)
        geo.begin()
    }

    fun release() {
        GLES30.glDeleteProgram(program)
        GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
        GLES30.glDeleteBuffers(2, intArrayOf(vbo, ibo), 0)
        GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
    }

    companion object {
        private const val FONT_PX = 48f
        private const val PAD = 8
        private const val COLS = 16

        private const val VS = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
layout(location = 2) in vec4 aColor;
layout(location = 3) in float aGlow;
uniform vec2 uScreen;
out vec2 vUv;
out vec4 vColor;
out float vGlow;
void main() {
    vUv = aUv;
    vColor = aColor;
    vGlow = aGlow;
    vec2 ndc = aPos / uScreen * 2.0 - 1.0;
    gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);
}"""

        private const val FS = """#version 300 es
precision mediump float;
uniform sampler2D uAtlas;
in vec2 vUv;
in vec4 vColor;
in float vGlow;
out vec4 fragColor;
void main() {
    vec2 s = texture(uAtlas, vUv).rg;
    float a = (s.r + s.g * vGlow * 0.6 * (1.0 - s.r)) * vColor.a;
    fragColor = vec4(vColor.rgb * a, a);
}"""
    }
}
