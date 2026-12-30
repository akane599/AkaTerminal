package com.ivarna.akassh.core.utils

import android.content.Context
import kotlin.math.roundToInt

/** Terminal UI preferences: font size, the extra-keys toolbar and its key repeat. */
object TerminalPreferences {

    internal const val PREFS_NAME = "akassh_terminal_prefs"
    private const val KEY_FONT_SIZE = "font_size_dp"

    /** What older versions stored; converted when first read. */
    private const val KEY_FONT_SIZE_PIXELS = "font_size"
    private const val KEY_SHOW_EXTRA_KEYS = "show_extra_keys"
    private const val KEY_KEY_REPEAT_ACCELERATED = "key_repeat_accelerated"

    /** Font sizes are in dp. */
    const val FONT_MIN = 6
    const val FONT_MAX = 40
    const val FONT_DEFAULT = 12

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getFontSize(context: Context): Int {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_FONT_SIZE) && prefs.contains(KEY_FONT_SIZE_PIXELS)) {
            val pixels = prefs.getInt(KEY_FONT_SIZE_PIXELS, 0)
            setFontSize(context, (pixels / context.resources.displayMetrics.density).roundToInt())
        }
        return prefs.getInt(KEY_FONT_SIZE, FONT_DEFAULT).coerceIn(FONT_MIN, FONT_MAX)
    }

    fun setFontSize(context: Context, size: Int) {
        prefs(context).edit()
            .putInt(KEY_FONT_SIZE, size.coerceIn(FONT_MIN, FONT_MAX))
            .remove(KEY_FONT_SIZE_PIXELS)
            .apply()
    }

    fun isExtraKeysEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_EXTRA_KEYS, true)

    fun setExtraKeysEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_EXTRA_KEYS, enabled).apply()
    }

    /**
     * true → held extra keys speed up (`KeyRepeat` accelerated schedule);
     * false (default) → Termux-style constant repeat speed.
     */
    fun isKeyRepeatAccelerated(context: Context): Boolean =
        prefs(context).getBoolean(KEY_KEY_REPEAT_ACCELERATED, false)

    fun setKeyRepeatAccelerated(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_KEY_REPEAT_ACCELERATED, enabled).apply()
    }
}
