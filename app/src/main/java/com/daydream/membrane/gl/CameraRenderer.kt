package com.daydream.membrane.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.daydream.membrane.detect.DetectionFrame
import com.daydream.membrane.detect.FillCrop
import com.daydream.membrane.detect.TargetTracker
import com.daydream.membrane.hud.AimState
import com.daydream.membrane.hud.HudPainter
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min

/**
 * The single GL pass: camera OES texture → HUD shapes → scan thumbnail → HUD overlay → text.
 *
 * Runs continuously at display refresh (vsync). Camera frames arrive asynchronously through
 * the SurfaceTexture and are latched with updateTexImage() at the start of each frame, so the
 * camera never blocks rendering and the HUD animates at full rate even if the camera drops to
 * 30 fps. Detection results are handed over through a volatile field.
 */
class CameraRenderer(private val listener: Listener) : GLSurfaceView.Renderer,
    SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        /** Called on the main thread whenever a new camera SurfaceTexture exists (incl. after GL context loss). */
        fun onSurfaceTextureReady(surfaceTexture: SurfaceTexture)

        /** Called on the main thread if GPU setup failed; the renderer then draws nothing. */
        fun onRendererError(error: Throwable)
    }

    /** Latest detection, written by the analyzer thread. */
    @Volatile var latestDetection: DetectionFrame? = null

    /** Display rotation in degrees (0/90/180/270), written by the main thread. */
    @Volatile var displayRotationDeg = 0

    @Volatile private var bufferW = 0
    @Volatile private var bufferH = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameAvailable = AtomicBoolean(false)
    private var surfaceTexture: SurfaceTexture? = null
    private var oesTex = 0
    private val stMatrix = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    private lateinit var cameraQuad: CameraQuad
    private lateinit var shapes: ShapeBatch
    private lateinit var text: TextBatch
    /** HUD layout; its settings fields are volatile and may be set from the main thread. */
    val hud = HudPainter()
    private val tracker = TargetTracker()
    /** Reticle / tap-lock state; touched only on the GL thread. */
    val aim = AimState()

    /** Last screen and preview aspect, for converting taps to frame coordinates on any thread. */
    @Volatile private var lastScreenAspect = 16f / 9f
    @Volatile private var lastPreviewAspect = 4f / 3f

    /** Screen px → upright frame coordinates (inverse of the center-crop fill). */
    fun screenToFrame(x: Float, y: Float, out: FloatArray) {
        out[0] = FillCrop.screenToFrameX(x / width, lastPreviewAspect, lastScreenAspect)
        out[1] = FillCrop.screenToFrameY(y / height, lastPreviewAspect, lastScreenAspect)
    }
    private var lastDetectionTs = 0L

    /** Set when GL setup failed, so we don't crash the GL thread on every frame. */
    private var initFailed = false

    private var width = 1
    private var height = 1
    private var lastFrameNs = 0L
    private val startNs = SystemClock.elapsedRealtimeNanos()
    private var fps = 60f
    private var frameMs = 16.6f

    fun setBufferSize(w: Int, h: Int) {
        bufferW = w
        bufferH = h
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        try {
            setUpGl()
            initFailed = false
        } catch (t: Throwable) {
            Log.e(TAG, "GL setup failed", t)
            initFailed = true
            mainHandler.post { listener.onRendererError(t) }
        }
    }

    private fun setUpGl() {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        oesTex = ids[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        surfaceTexture?.release()
        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener(this)
        surfaceTexture = st

        cameraQuad = CameraQuad()
        shapes = ShapeBatch()
        text = TextBatch()

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GlUtil.checkError("onSurfaceCreated")
        mainHandler.post { listener.onSurfaceTextureReady(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = max(1, w)
        height = max(1, h)
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onFrameAvailable(st: SurfaceTexture) {
        frameAvailable.set(true)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (initFailed) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        val now = SystemClock.elapsedRealtimeNanos()
        val dt = if (lastFrameNs == 0L) 1f / 60f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 0.1f)
        lastFrameNs = now
        if (dt > 0f) {
            fps += (1f / dt - fps) * 0.05f
            frameMs += (dt * 1000f - frameMs) * 0.05f
        }
        val timeSec = (now - startNs) / 1e9f

        val st = surfaceTexture
        if (st != null && frameAvailable.getAndSet(false)) {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        }

        val det = latestDetection
        if (det != null && det.timestampNs != lastDetectionTs) {
            lastDetectionTs = det.timestampNs
            tracker.onDetection(det)
            aim.onDetection(det, now)
        }
        tracker.step(now, dt)

        val rot = displayRotationDeg
        val screenAspect = width.toFloat() / height
        val bw = bufferW
        val bh = bufferH
        val previewAspect = if (bw > 0 && bh > 0) {
            val long = max(bw, bh).toFloat()
            val short = min(bw, bh).toFloat()
            if (width >= height) long / short else short / long
        } else 4f / 3f

        lastScreenAspect = screenAspect
        lastPreviewAspect = previewAspect
        val tcx = FillCrop.frameToScreenX((tracker.box[0] + tracker.box[2]) * 0.5f, previewAspect, screenAspect) * width
        val tcy = FillCrop.frameToScreenY((tracker.box[1] + tracker.box[3]) * 0.5f, previewAspect, screenAspect) * height
        aim.step(dt, width.toFloat(), height.toFloat(), tcx, tcy)

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // 1. Camera background, center-cropped to fill the screen. Opaque, so no blending.
        GLES30.glDisable(GLES30.GL_BLEND)
        if (bw > 0) {
            val vx = FillCrop.visibleX(previewAspect, screenAspect)
            val vy = FillCrop.visibleY(previewAspect, screenAspect)
            cameraQuad.draw(
                oesTex, stMatrix, rot,
                -1f, -1f, 1f, 1f,
                0.5f - vx / 2f, 0.5f - vy / 2f, 0.5f + vx / 2f, 0.5f + vy / 2f,
            )
        }

        // 2. HUD base layer (premultiplied alpha).
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        shapes.geo.begin()
        text.geo.begin()
        hud.paintBase(shapes.geo, text.geo, tracker, aim, width, height, now, timeSec, fps, frameMs,
            max(bw, bh), min(bw, bh), previewAspect)
        shapes.flush(width, height)

        // 3. Scan thumbnail of the target, sampled straight from the camera texture.
        if (bw > 0) {
            val r = hud.thumbRect
            val uv = hud.thumbUv
            val tw = r[2] - r[0]
            val th = r[3] - r[1]
            cameraQuad.draw(
                oesTex, stMatrix, rot,
                r[0] / width * 2f - 1f, 1f - r[3] / height * 2f,
                r[2] / width * 2f - 1f, 1f - r[1] / height * 2f,
                uv[0], uv[1], uv[2], uv[3],
                scan = true,
                texelU = (uv[2] - uv[0]) / tw, texelV = (uv[3] - uv[1]) / th,
                alpha = 0.35f + 0.65f * hud.thumbVisible,
            )
        }

        // 4. Thumbnail overlay + all text.
        hud.paintOverlay(shapes.geo, text.geo, timeSec)
        shapes.flush(width, height)
        text.flush(width, height)
    }

    /** Must be called on the GL thread (queueEvent) before the context goes away. */
    private companion object {
        const val TAG = "CameraRenderer"
    }

    fun release() {
        surfaceTexture?.release()
        surfaceTexture = null
    }
}
