package com.daydream.membrane

import android.content.Context
import com.daydream.membrane.detect.ModelSpec
import com.daydream.membrane.detect.TargetMode
import com.daydream.membrane.hud.HudPainter

/** Persisted HUD preferences. */
object HudSettings {
    private const val PREFS = "hud_settings"
    private const val KEY_PANEL_SCALE = "panel_scale"
    private const val KEY_TARGET_MODE = "target_mode"
    private const val KEY_MODEL = "model_id"

    const val MIN_PANEL_SCALE = 0.8f
    const val MAX_PANEL_SCALE = 1.8f

    fun panelScale(context: Context): Float =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY_PANEL_SCALE, HudPainter.DEFAULT_PANEL_SCALE)
            .coerceIn(MIN_PANEL_SCALE, MAX_PANEL_SCALE)

    fun setPanelScale(context: Context, scale: Float) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_PANEL_SCALE, scale.coerceIn(MIN_PANEL_SCALE, MAX_PANEL_SCALE))
            .apply()
    }

    fun targetMode(context: Context): TargetMode {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TARGET_MODE, TargetMode.BOTH.name)
        return TargetMode.entries.firstOrNull { it.name == name } ?: TargetMode.BOTH
    }

    fun setTargetMode(context: Context, mode: TargetMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TARGET_MODE, mode.name)
            .apply()
    }

    fun modelId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODEL, null) ?: ModelSpec.find(context, null).id

    fun setModelId(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODEL, id).apply()
    }
}
