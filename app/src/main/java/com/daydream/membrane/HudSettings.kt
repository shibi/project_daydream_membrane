package com.daydream.membrane

import android.content.Context
import com.daydream.membrane.hud.HudPainter

/** Persisted HUD preferences. */
object HudSettings {
    private const val PREFS = "hud_settings"
    private const val KEY_PANEL_SCALE = "panel_scale"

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
}
