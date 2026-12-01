package com.daydream.membrane

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.daydream.membrane.detect.CenterAnalyzer
import com.daydream.membrane.gl.CameraRenderer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity(), CameraRenderer.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CameraRenderer
    private lateinit var analyzer: CenterAnalyzer
    private lateinit var analysisExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null

    private val displayManager by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else showPermissionMessage()
        }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) = updateRotation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        renderer = CameraRenderer(this)
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        val settingsButton = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings)
            contentDescription = "Settings"
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            val p = dp(10)
            setPadding(p, p, p, p)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x66082630)
                setStroke(dp(1), 0xB35AEBFF.toInt())
            }
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        setContentView(android.widget.FrameLayout(this).apply {
            addView(glView)
            addView(settingsButton, android.widget.FrameLayout.LayoutParams(dp(48), dp(48),
                Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(16), 0, 0, dp(16)) })
        })
        renderer.hud.density = resources.displayMetrics.density
        setUpTouch()

        analysisExecutor = Executors.newSingleThreadExecutor { r ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
                r.run()
            }, "detector")
        }
        analyzer = CenterAnalyzer(applicationContext) { renderer.latestDetection = it }

        displayManager.registerDisplayListener(displayListener, null)
        updateRotation()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        renderer.hud.panelScale = HudSettings.panelScale(this)
        val mode = HudSettings.targetMode(this)
        analyzer.selector.mode = mode
        analyzer.modelId = HudSettings.modelId(this)
        glView.queueEvent { renderer.aim.mode = mode }
        glView.onResume()
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        displayManager.unregisterDisplayListener(displayListener)
        cameraProvider?.unbindAll()
        analysisExecutor.execute { analyzer.close() }
        analysisExecutor.shutdown()
        glView.queueEvent { renderer.release() }
        super.onDestroy()
    }

    override fun onSurfaceTextureReady(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
        bindUseCases()
    }

    override fun onRendererError(error: Throwable) {
        showMessage("GPU setup failed on this device:\n${error.message?.lineSequence()?.firstOrNull() ?: error}")
    }

    /**
     * Tap: identify the object under the finger (Tap / Both modes). Tapping empty space ends the
     * lock because the detector reports a miss. Long-press: drop the lock and go back to center.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setUpTouch() {
        val frameXY = FloatArray(2)
        val detector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true

            override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
                val x = e.x
                val y = e.y
                glView.queueEvent {
                    val seq = renderer.aim.onTap(x, y, android.os.SystemClock.elapsedRealtimeNanos())
                    if (seq >= 0) {
                        renderer.screenToFrame(x, y, frameXY)
                        analyzer.selector.requestTap(frameXY[0], frameXY[1], seq)
                    }
                }
                return true
            }

            override fun onLongPress(e: android.view.MotionEvent) {
                analyzer.selector.requestReset()
                glView.queueEvent { renderer.aim.reset() }
                glView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        })
        glView.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun displayRotation(): Int {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display
        else @Suppress("DEPRECATION") windowManager.defaultDisplay
        return display?.rotation ?: Surface.ROTATION_0
    }

    private fun updateRotation() {
        val rot = displayRotation()
        renderer.displayRotationDeg = when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        preview?.targetRotation = rot
        analysis?.targetRotation = rot
    }

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        val st = surfaceTexture ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return

        val rotation = displayRotation()
        // Preview and analysis share a 4:3 aspect ratio so they see the same field of view
        // and detector boxes line up with the rendered feed.
        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
        val analysisSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()

        val newPreview = Preview.Builder()
            .setResolutionSelector(previewSelector)
            .setTargetRotation(rotation)
            .build()
        val mainExecutor = ContextCompat.getMainExecutor(this)
        newPreview.setSurfaceProvider(mainExecutor) { request ->
            val res = request.resolution
            st.setDefaultBufferSize(res.width, res.height)
            renderer.setBufferSize(res.width, res.height)
            val surface = Surface(st)
            request.provideSurface(surface, mainExecutor) { surface.release() }
        }

        val newAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setTargetRotation(rotation)
            .build()
        newAnalysis.setAnalyzer(analysisExecutor, analyzer)

        try {
            provider.unbindAll()
            val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, newPreview, newAnalysis)
            preview = newPreview
            analysis = newAnalysis
            readFieldOfView(camera.cameraInfo)
        } catch (e: Exception) {
            Log.e(TAG, "Camera bind failed", e)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readFieldOfView(info: CameraInfo) {
        val c2 = Camera2CameraInfo.from(info)
        val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (focal == null || sensor == null || focal <= 0f) return
        val long = max(sensor.width, sensor.height)
        val short = min(sensor.width, sensor.height)
        analyzer.fovLongRad = 2f * atan(long / (2f * focal))
        // 4:3 output uses the full sensor height on 4:3 sensors; good enough for 16:9 sensors too.
        analyzer.fovShortRad = 2f * atan(min(short, long * 0.75f) / (2f * focal))
    }

    private fun showPermissionMessage() = showMessage(getString(R.string.camera_permission_needed))

    private fun showMessage(message: String) {
        setContentView(TextView(this).apply {
            text = message
            setTextColor(0xFF5AEBFF.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
        })
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "MainActivity"
    }
}
