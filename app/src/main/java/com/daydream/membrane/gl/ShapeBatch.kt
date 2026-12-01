package com.daydream.membrane.gl

import android.opengl.GLES30

/**
 * Uploads a [ShapeGeometry] and draws it in one call per flush with the SDF shader below.
 */
class ShapeBatch(maxQuads: Int = 2048) {
    val geo = ShapeGeometry(maxQuads)
    private val program = GlUtil.program(VS, FS)
    private val uScreen = GLES30.glGetUniformLocation(program, "uScreen")
    private val vao: Int
    private val vbo: Int
    private val ibo: Int
    private val gpu = GlUtil.floatBuffer(geo.data.size)

    init {
        val ids = IntArray(3)
        GLES30.glGenVertexArrays(1, ids, 0)
        GLES30.glGenBuffers(2, ids, 1)
        vao = ids[0]; vbo = ids[1]; ibo = ids[2]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, geo.data.size * 4, null, GLES30.GL_STREAM_DRAW)
        val stride = ShapeGeometry.FLOATS * 4
        var off = 0
        for ((loc, size) in listOf(0 to 2, 1 to 2, 2 to 4, 3 to 4, 4 to 4)) {
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, size, GLES30.GL_FLOAT, false, stride, off)
            off += size * 4
        }
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
        val idx = GlUtil.quadIndices(geo.maxQuads)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, idx.capacity() * 2, idx, GLES30.GL_STATIC_DRAW)
        GLES30.glBindVertexArray(0)
    }

    /** Draws everything queued in [geo] since the last flush, then clears it. */
    fun flush(screenW: Int, screenH: Int) {
        val quads = geo.quads
        if (quads == 0) return
        val n = quads * 4 * ShapeGeometry.FLOATS
        gpu.clear()
        gpu.put(geo.data, 0, n)
        gpu.flip()
        GLES30.glUseProgram(program)
        GLES30.glUniform2f(uScreen, screenW.toFloat(), screenH.toFloat())
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        // Orphan the previous storage so the driver never stalls on the last frame's draw.
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, geo.data.size * 4, null, GLES30.GL_STREAM_DRAW)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, n * 4, gpu)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, quads * 6, GLES30.GL_UNSIGNED_SHORT, 0)
        GLES30.glBindVertexArray(0)
        val keepOpacity = geo.opacity
        geo.begin()
        geo.opacity = keepOpacity
    }

    fun release() {
        GLES30.glDeleteProgram(program)
        GLES30.glDeleteBuffers(2, intArrayOf(vbo, ibo), 0)
        GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
    }

    companion object {
        private const val VS = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aLocal;
layout(location = 2) in vec4 aColor;
layout(location = 3) in vec4 aShape;
layout(location = 4) in vec4 aStyle;
uniform vec2 uScreen;
out vec2 vLocal;
out vec4 vColor;
out vec4 vShape;
out vec4 vStyle;
void main() {
    vLocal = aLocal;
    vColor = aColor;
    vShape = aShape;
    vStyle = aStyle;
    vec2 ndc = aPos / uScreen * 2.0 - 1.0;
    gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);
}"""

        private const val FS = """#version 300 es
// highp: distances are in pixels and dot(b, b) for a long segment (e.g. 500 px -> 250000)
// overflows mediump (fp16 max 65504) on mobile GPUs, which truncated the leader line.
precision highp float;
in vec2 vLocal;
in vec4 vColor;
in vec4 vShape;
in vec4 vStyle;
out vec4 fragColor;

const float INV_SQRT2 = 0.70710678;

float sdBox(vec2 p, vec2 b, float c) {
    vec2 q = abs(p) - b;
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0);
    if (c > 0.0) {
        float k = b.x + b.y - c;
        d = max(d, ( p.x - p.y - k) * INV_SQRT2); // top-right chamfer (y down)
        d = max(d, (-p.x + p.y - k) * INV_SQRT2); // bottom-left chamfer
    }
    return d;
}

void main() {
    int type = int(vShape.x + 0.5);
    vec2 p = vLocal;
    float glow = vStyle.y;
    float d;
    float shade = 1.0;
    if (type == 0) {
        d = sdBox(p, vShape.yz, vShape.w);
        float scan = vStyle.z;
        if (scan > 0.0) {
            shade = mix(1.12, 0.85, clamp(p.y / vShape.z * 0.5 + 0.5, 0.0, 1.0));
            shade *= 1.0 - scan * step(mod(gl_FragCoord.y, 4.0), 1.0);
        }
    } else if (type == 1) {
        d = abs(sdBox(p, vShape.yz, vShape.w)) - vStyle.x * 0.5;
    } else if (type == 2) {
        vec2 b = vShape.yz;
        float h = clamp(dot(p, b) / max(dot(b, b), 1e-4), 0.0, 1.0);
        d = length(p - b * h) - vShape.w;
    } else if (type == 3) {
        float r = length(p);
        d = abs(r - vShape.y) - vShape.z;
        float gaps = vShape.w;
        if (gaps > 0.5) {
            float a = atan(p.y, p.x) / 6.2831853 + vStyle.w;
            float t = fract(a * gaps);
            float arc = min(t, 1.0 - t) * 6.2831853 * vShape.y / gaps;
            d = max(d, vStyle.z - arc);
        }
    } else if (type == 4) {
        d = length(p) - vShape.y;
    } else {
        float s = vShape.y; // half size; tip at (+s, 0)
        vec2 n = normalize(vec2(1.2, 2.0));
        float d1 = dot(vec2(p.x - s, abs(p.y)), n);
        d = max(d1, -p.x - s);
    }
    float cover = clamp(0.5 - d, 0.0, 1.0);
    float halo = glow > 0.0 ? exp(-max(d, 0.0) / glow) * 0.55 : 0.0;
    float a = vColor.a * (cover + (1.0 - cover) * halo) * shade;
    fragColor = vec4(vColor.rgb * a, a);
}"""
    }
}

/** Mutable-free RGBA color, components 0..1. */
class Color(val r: Float, val g: Float, val b: Float, val a: Float = 1f) {
    fun alpha(k: Float) = Color(r, g, b, a * k)

    companion object {
        fun rgb(r: Int, g: Int, b: Int, a: Int = 255) = Color(r / 255f, g / 255f, b / 255f, a / 255f)
    }
}
