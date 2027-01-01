package com.ivarna.akassh.core.utils

import android.content.Context

/** How a Mosh session behaves while the app is in the background. */
enum class MoshBackgroundMode {
    /** Sends nothing until the app is back; Mosh resumes from the last known state. */
    ECO,

    /**
     * One packet a minute, which keeps NAT mappings open. Usually only the first screen update after each one
     * is shown, and the rest when the app is back. The timer stands still while the phone sleeps.
     */
    NAT_KEEPALIVE_60S,

    /** Keeps the foreground heartbeat running. */
    ALWAYS_ACTIVE,
}

/** What connections may cost in battery, and what happens when the app returns to the foreground. */
object BatteryPreferences {

    private const val PREFS_NAME = "akassh_battery_prefs"
    private const val KEY_MOSH_BACKGROUND_MODE = "mosh_background_mode"
    private const val KEY_SSH_KEEP_ALIVE_SECONDS = "ssh_keep_alive_seconds"
    private const val KEY_SSH_BACKGROUND_KEEP_ALIVE_SECONDS = "ssh_background_keep_alive_seconds"
    private const val KEY_AUTO_RECONNECT_FOREGROUND = "auto_reconnect_foreground"
    private const val KEY_BIOMETRIC_LOCK_ENABLED = "biometric_lock_enabled"

    const val SSH_KEEP_ALIVE_DEFAULT_SECONDS = 45

    /** 0 sends no SSH keepalives: only the kernel's TCP SO_KEEPALIVE watches the connection. */
    const val SSH_BACKGROUND_KEEP_ALIVE_DEFAULT_SECONDS = 0

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getMoshBackgroundMode(context: Context): MoshBackgroundMode {
        val stored = prefs(context).getString(KEY_MOSH_BACKGROUND_MODE, null)
        return MoshBackgroundMode.entries.firstOrNull { it.name == stored } ?: MoshBackgroundMode.ECO
    }

    fun setMoshBackgroundMode(context: Context, mode: MoshBackgroundMode) {
        prefs(context).edit().putString(KEY_MOSH_BACKGROUND_MODE, mode.name).apply()
    }

    /** Seconds between SSH keepalives while the app is in the foreground; 0 turns them off. */
    fun getSshKeepAliveSeconds(context: Context): Int =
        prefs(context).getInt(KEY_SSH_KEEP_ALIVE_SECONDS, SSH_KEEP_ALIVE_DEFAULT_SECONDS).coerceAtLeast(0)

    fun setSshKeepAliveSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_SSH_KEEP_ALIVE_SECONDS, seconds.coerceAtLeast(0)).apply()
    }

    /**
     * Seconds between SSH keepalives in the background; see [SSH_BACKGROUND_KEEP_ALIVE_DEFAULT_SECONDS].
     * Only exact while the phone is awake: the timer stands still while it sleeps.
     */
    fun getSshBackgroundKeepAliveSeconds(context: Context): Int =
        prefs(context)
            .getInt(KEY_SSH_BACKGROUND_KEEP_ALIVE_SECONDS, SSH_BACKGROUND_KEEP_ALIVE_DEFAULT_SECONDS)
            .coerceAtLeast(0)

    fun setSshBackgroundKeepAliveSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_SSH_BACKGROUND_KEEP_ALIVE_SECONDS, seconds.coerceAtLeast(0)).apply()
    }

    /** Reconnect dropped sessions when the app comes back to the foreground. */
    fun isAutoReconnectForeground(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_RECONNECT_FOREGROUND, true)

    fun setAutoReconnectForeground(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_RECONNECT_FOREGROUND, enabled).apply()
    }

    /** Ask for a fingerprint, face or the device credential before showing the app. */
    fun isBiometricLockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BIOMETRIC_LOCK_ENABLED, false)

    fun setBiometricLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BIOMETRIC_LOCK_ENABLED, enabled).apply()
    }
}
