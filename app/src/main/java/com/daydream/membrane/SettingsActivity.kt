package com.daydream.membrane

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.daydream.membrane.detect.ModelSpec
import com.daydream.membrane.detect.ObjectDetector
import com.daydream.membrane.detect.TargetMode
import com.daydream.membrane.hud.HudPainter
import kotlin.math.roundToInt

/** HUD settings, styled to match the cyan HUD. Changes are saved immediately. */
class SettingsActivity : ComponentActivity() {

    private val cyan = 0xFF5AEBFF.toInt()
    private val cyanBright = 0xFFBEFAFF.toInt()
    private val panelBg = 0xFF082630.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(24)

        val title = text("SETTINGS", 22f, cyanBright, bold = true)
        val sectionLabel = text("INFO PANEL SIZE", 14f, cyan)
        val value = text("", 28f, cyanBright, bold = true)
        val hint = text("Makes the Target Analysis panel and its text bigger or smaller.", 13f, cyan)

        val steps = ((HudSettings.MAX_PANEL_SCALE - HudSettings.MIN_PANEL_SCALE) / STEP).roundToInt()
        fun toScale(progress: Int) = HudSettings.MIN_PANEL_SCALE + progress * STEP
        fun toProgress(scale: Float) = ((scale - HudSettings.MIN_PANEL_SCALE) / STEP).roundToInt()
        fun show(scale: Float) { value.text = "${(scale * 100).roundToInt()}%" }

        val seek = SeekBar(this).apply {
            max = steps
            progress = toProgress(HudSettings.panelScale(this@SettingsActivity))
            progressTintList = android.content.res.ColorStateList.valueOf(cyan)
            thumbTintList = android.content.res.ColorStateList.valueOf(cyanBright)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, p: Int, fromUser: Boolean) {
                    val scale = toScale(p)
                    show(scale)
                    if (fromUser) HudSettings.setPanelScale(this@SettingsActivity, scale)
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        show(toScale(seek.progress))

        val reset = Button(this).apply {
            text = "RESET TO DEFAULT"
            setTextColor(cyanBright)
            typeface = Typeface.MONOSPACE
            background = GradientDrawable().apply {
                setStroke(dp(2), cyan)
                cornerRadius = dp(4).toFloat()
                setColor(0x00000000)
            }
            setOnClickListener {
                HudSettings.setPanelScale(this@SettingsActivity, HudPainter.DEFAULT_PANEL_SCALE)
                seek.progress = toProgress(HudPainter.DEFAULT_PANEL_SCALE)
            }
        }
        val done = Button(this).apply {
            text = "DONE"
            setTextColor(0xFF04161C.toInt())
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = GradientDrawable().apply { setColor(cyan); cornerRadius = dp(4).toFloat() }
            setOnClickListener { finish() }
        }

        // Target mode: Center / Tap / Both.
        val modeLabel = text("TARGET MODE", 14f, cyan)
        val modeHint = text("", 13f, cyan)
        fun modeHintFor(m: TargetMode) = when (m) {
            TargetMode.CENTER -> "Identifies whatever is under the center reticle. Taps are ignored."
            TargetMode.TAP -> "Identifies only what you tap. Nothing runs until you tap."
            TargetMode.BOTH -> "Center by default. Tap an object to lock onto it; hold to go back."
        }
        val modeGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            val current = HudSettings.targetMode(this@SettingsActivity)
            for (m in TargetMode.entries) {
                addView(android.widget.RadioButton(this@SettingsActivity).apply {
                    id = android.view.View.generateViewId()
                    tag = m
                    text = m.title.uppercase()
                    setTextColor(cyanBright)
                    typeface = Typeface.MONOSPACE
                    buttonTintList = android.content.res.ColorStateList.valueOf(cyan)
                    isChecked = m == current
                }, android.widget.RadioGroup.LayoutParams(0, dp(48), 1f))
            }
            modeHint.text = modeHintFor(current)
            setOnCheckedChangeListener { group, checkedId ->
                val m = group.findViewById<android.view.View>(checkedId)?.tag as? TargetMode ?: return@setOnCheckedChangeListener
                HudSettings.setTargetMode(this@SettingsActivity, m)
                modeHint.text = modeHintFor(m)
            }
        }

        // Detection model + on-device speed test.
        val modelLabel = text("DETECTION MODEL", 14f, cyan)
        val models = ModelSpec.all(this)
        val currentModel = HudSettings.modelId(this)
        val modelGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
            for (m in models) {
                addView(android.widget.RadioButton(this@SettingsActivity).apply {
                    id = android.view.View.generateViewId()
                    tag = m.id
                    text = "${m.title.uppercase()}\n${m.license}"
                    setTextColor(cyanBright)
                    typeface = Typeface.MONOSPACE
                    buttonTintList = android.content.res.ColorStateList.valueOf(cyan)
                    isChecked = m.id == currentModel
                    setPadding(0, dp(6), 0, dp(6))
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                val id = group.findViewById<android.view.View>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
                HudSettings.setModelId(this@SettingsActivity, id)
            }
        }
        val benchResult = text("Measures how long one detection takes on this phone for each model.", 13f, cyan)
        val bench = Button(this).apply {
            text = "RUN SPEED TEST"
            setTextColor(cyanBright)
            typeface = Typeface.MONOSPACE
            background = GradientDrawable().apply {
                setStroke(dp(2), cyan)
                cornerRadius = dp(4).toFloat()
                setColor(0x00000000)
            }
            setOnClickListener { runBenchmark(models, this, benchResult) }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(panelBg)
                setStroke(dp(2), cyan)
                cornerRadius = dp(6).toFloat()
            }
            addView(title)
            addView(space(16))
            addView(sectionLabel)
            addView(value)
            addView(seek, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))
            addView(hint)
            addView(space(24))
            addView(modeLabel)
            addView(modeGroup)
            addView(modeHint)
            addView(space(24))
            addView(modelLabel)
            addView(modelGroup)
            addView(space(8))
            addView(bench, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
            addView(benchResult)
            addView(space(20))
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(reset, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply { marginEnd = dp(12) })
                addView(done, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
            })
        }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            isFillViewport = true
            addView(LinearLayout(this@SettingsActivity).apply {
                gravity = Gravity.CENTER
                setPadding(pad, pad, pad, pad)
                addView(card, LinearLayout.LayoutParams(dp(560), WRAP_CONTENT))
            })
        })
    }

    /**
     * Runs each model on a synthetic frame on a background thread (GPU first, then the usual
     * fallbacks) and reports the mean inference time. The camera is stopped while Settings is open.
     */
    private fun runBenchmark(models: List<ModelSpec>, button: Button, out: TextView) {
        button.isEnabled = false
        out.text = "Running..."
        Thread({
            val bmp = android.graphics.Bitmap.createBitmap(320, 320, android.graphics.Bitmap.Config.ARGB_8888)
            val rnd = java.util.Random(1)
            val px = IntArray(320 * 320) { 0xFF000000.toInt() or rnd.nextInt(0xFFFFFF) }
            val lines = StringBuilder()
            for (m in models) {
                val line = try {
                    ObjectDetector.create(this, m).use { d ->
                        val input = if (d.inputWidth == 320 && d.inputHeight == 320) bmp.also { it.setPixels(px, 0, 320, 0, 0, 320, 320) }
                        else android.graphics.Bitmap.createScaledBitmap(bmp, d.inputWidth, d.inputHeight, true)
                        val ms = d.benchmark(input)
                        String.format(java.util.Locale.US, "%-34s %s %6.1f ms", m.title.uppercase(), d.backend, ms)
                    }
                } catch (t: Throwable) {
                    "${m.title.uppercase()}  FAILED: ${t.message?.take(80)}"
                }
                lines.appendLine(line)
                runOnUiThread { out.text = lines.toString().trim() + "\n..." }
            }
            runOnUiThread {
                out.text = lines.toString().trim()
                button.isEnabled = true
            }
        }, "benchmark").start()
    }

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
        letterSpacing = 0.05f
    }

    private fun space(dp: Int) = android.view.View(this).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(dp))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val STEP = 0.05f
    }
}
