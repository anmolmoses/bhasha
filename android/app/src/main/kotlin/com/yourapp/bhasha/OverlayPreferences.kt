package com.yourapp.bhasha

import android.content.Context

/** Native state needed before Flutter is available, including after a reboot. */
object OverlayPreferences {
    private const val PREFS = "bhasha_native_preferences"
    private const val ENABLED = "overlay_enabled"
    private const val POSITION_X = "overlay_position_x"
    private const val POSITION_Y = "overlay_position_y"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(ENABLED, false)

    fun hasEnabledChoice(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .contains(ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ENABLED, enabled)
            .apply()
    }

    fun position(context: Context): Pair<Int, Int>? {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!preferences.contains(POSITION_X) || !preferences.contains(POSITION_Y)) {
            return null
        }
        return preferences.getInt(POSITION_X, 0) to preferences.getInt(POSITION_Y, 0)
    }

    fun setPosition(context: Context, x: Int, y: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(POSITION_X, x)
            .putInt(POSITION_Y, y)
            .apply()
    }
}
