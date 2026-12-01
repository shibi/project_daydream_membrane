package com.daydream.membrane.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30

/**
 * Draws the camera's external OES texture. Two modes share one program:
 *  - background: fills the screen (center-crop) with the live feed;
 *  - scan: a zoomed, edge-detected, cyan-tinted view of the target for the panel thumbnail,
 *    like the mockup's "SCAN 3D" box (grid and sweep line are added by [ShapeBatch]).
 *
 * Quad vertices carry upright-frame UVs; the fragment shader rotates them into the camera's
 * natural orientation and applies the SurfaceTexture transform, so no CPU-side copy happens.
 */
class CameraQuad {
    /**
     * ESSL 3.00 needs GL_OES_EGL_image_external_essl3, which some GPUs and emulator images
     * lack. ESSL 1.00 with GL_OES_EGL_image_external works on every ES 3 context, so fall back.
     */
    private val program = try {
        GlUtil.program(VS, FS)
    } catch (e: IllegalStateException) {
        android.util.Log.w("CameraQuad", "ESSL3 external texture shader failed, using ESSL1", e)
        GlUtil.program(VS_100, FS_100)
    }
    private val aPos = GLES30.glGetAttribLocation(program, "aPos")
    private val aUv = GLES30.glGetAttribLocation(program, "aUv")
    private val uSt = GLES30.glGetUniformLocation(program, "uST")
    private val uRot = GLES30.glGetUniformLocation(program, "uRot")
    private val uTex = GLES30.glGetUniformLocation(program, "uTex")
    private val uMode = GLES30.glGetUniformLocation(program, "uMode")
    private val uTexel = GLES30.glGetUniformLocation(program, "uTexel")
    private val uAlpha = GLES30.glGetUniformLocation(program, "uAlpha")

    private val verts = GlUtil.floatBuffer(16)

    /**
     * @param x0,y0,x1,y1 destination rectangle in NDC.
     * @param u0,v0,u1,v1 source rectangle in upright frame UVs (y down).
     */
    fun draw(
        oesTex: Int, stMatrix: FloatArray, rotationDeg: Int,
        x0: Float, y0: Float, x1: Float, y1: Float,
        u0: Float, v0: Float, u1: Float, v1: Float,
        scan: Boolean = false, texelU: Float = 0f, texelV: Float = 0f,
        alpha: Float = 1f,
    ) {
        verts.clear()
        // Triangle strip: top-left, bottom-left, top-right, bottom-right (NDC y up).
        verts.put(x0).put(y1).put(u0).put(v0)
        verts.put(x0).put(y0).put(u0).put(v1)
        verts.put(x1).put(y1).put(u1).put(v0)
        verts.put(x1).put(y0).put(u1).put(v1)

        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(uTex, 0)
        GLES30.glUniformMatrix4fv(uSt, 1, false, stMatrix, 0)
        GLES30.glUniform1i(uRot, rotationDeg)
        GLES30.glUniform1i(uMode, if (scan) 1 else 0)
        GLES30.glUniform2f(uTexel, texelU, texelV)
        GLES30.glUniform1f(uAlpha, alpha)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        verts.position(0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, verts)
        GLES30.glEnableVertexAttribArray(aPos)
        verts.position(2)
        GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, 16, verts)
        GLES30.glEnableVertexAttribArray(aUv)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glDisableVertexAttribArray(aUv)
    }

    fun release() = GLES30.glDeleteProgram(program)

    companion object {
        private const val VS = """#version 300 es
in vec2 aPos;
in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val VS_100 = """attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val FS_100 = """#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uST;
uniform int uRot;
uniform int uMode;
uniform vec2 uTexel;
uniform float uAlpha;
varying vec2 vUv;

vec2 toTex(vec2 uv) {
    vec2 n = uv;
    if (uRot == 90) n = vec2(1.0 - uv.y, uv.x);
    else if (uRot == 180) n = vec2(1.0 - uv.x, 1.0 - uv.y);
    else if (uRot == 270) n = vec2(uv.y, 1.0 - uv.x);
    n.y = 1.0 - n.y;
    return (uST * vec4(n, 0.0, 1.0)).xy;
}

float luma(vec2 uv) { return dot(texture2D(uTex, toTex(uv)).rgb, vec3(0.299, 0.587, 0.114)); }

void main() {
    if (uMode == 0) {
        gl_FragColor = vec4(texture2D(uTex, toTex(vUv)).rgb, 1.0);
        return;
    }
    float c = luma(vUv);
    float l = luma(vUv - vec2(uTexel.x, 0.0));
    float r = luma(vUv + vec2(uTexel.x, 0.0));
    float t = luma(vUv - vec2(0.0, uTexel.y));
    float b = luma(vUv + vec2(0.0, uTexel.y));
    float edge = clamp((abs(r - l) + abs(b - t)) * 3.0, 0.0, 1.0);
    float metal = clamp((c - 0.35) * 2.2, 0.0, 1.0);
    vec3 col = vec3(10.0, 40.0, 52.0) / 255.0
             + vec3(90.0, 235.0, 255.0) / 255.0 * 0.28 * metal
             + vec3(190.0, 250.0, 255.0) / 255.0 * 0.9 * edge;
    col *= 1.0 - 0.18 * step(mod(gl_FragCoord.y, 3.0), 1.0);
    float a = 0.85 * uAlpha;
    gl_FragColor = vec4(col * a, a);
}"""

        private const val FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uST;
uniform int uRot;
uniform int uMode;
uniform vec2 uTexel;
uniform float uAlpha;
in vec2 vUv;
out vec4 fragColor;

// Upright (display-oriented, y down) frame UV -> SurfaceTexture coordinates.
// The SurfaceTexture transform already rotates sensor output to the device's natural
// orientation; we add the display rotation on top.
vec2 toTex(vec2 uv) {
    vec2 n = uv;
    if (uRot == 90) n = vec2(1.0 - uv.y, uv.x);
    else if (uRot == 180) n = vec2(1.0 - uv.x, 1.0 - uv.y);
    else if (uRot == 270) n = vec2(uv.y, 1.0 - uv.x);
    n.y = 1.0 - n.y;
    return (uST * vec4(n, 0.0, 1.0)).xy;
}

float luma(vec2 uv) { return dot(texture(uTex, toTex(uv)).rgb, vec3(0.299, 0.587, 0.114)); }

void main() {
    if (uMode == 0) {
        fragColor = vec4(texture(uTex, toTex(vUv)).rgb, 1.0);
        return;
    }
    // Scan mode: Sobel-ish edges + bright-metal highlight, tinted cyan.
    float c = luma(vUv);
    float l = luma(vUv - vec2(uTexel.x, 0.0));
    float r = luma(vUv + vec2(uTexel.x, 0.0));
    float t = luma(vUv - vec2(0.0, uTexel.y));
    float b = luma(vUv + vec2(0.0, uTexel.y));
    float edge = clamp((abs(r - l) + abs(b - t)) * 3.0, 0.0, 1.0);
    float metal = clamp((c - 0.35) * 2.2, 0.0, 1.0);
    vec3 col = vec3(10.0, 40.0, 52.0) / 255.0
             + vec3(90.0, 235.0, 255.0) / 255.0 * 0.28 * metal
             + vec3(190.0, 250.0, 255.0) / 255.0 * 0.9 * edge;
    col *= 1.0 - 0.18 * step(mod(gl_FragCoord.y, 3.0), 1.0); // scanlines
    // Grid, frame and sweep line are drawn on top by ShapeBatch.
    float a = 0.85 * uAlpha;
    fragColor = vec4(col * a, a); // premultiplied
}"""
    }
}
