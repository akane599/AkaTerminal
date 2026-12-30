package com.ivarna.akassh.core.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Hold wakelock" for terminal sessions, like Termux's notification action: a partial wake
 * lock keeps the CPU running with the screen off, so output from long remote jobs keeps
 * arriving. While it is held, Mosh sessions stay active in the background whatever their
 * background mode says. It is opt-in and only lives while terminal sessions do: `ConnectionService`
 * releases it when the last session closes or the service stops.
 * Toggled from the terminal notification and the terminal drawer.
 */
object TerminalWakeLock {

    /** The platform lock, behind a seam so the hold/release rules are JVM-tested. */
    internal interface Lock {
        val isHeld: Boolean
        fun acquire()
        fun release()
    }

    private val _held = MutableStateFlow(false)

    /** Whether the wake lock is held; drives the drawer switch and the notification action. */
    val held: StateFlow<Boolean> = _held.asStateFlow()

    private var lock: Lock? = null

    private val platformLockFactory: (Context) -> Lock = ::platformLock

    @VisibleForTesting
    internal var lockFactory: (Context) -> Lock = platformLockFactory

    @Synchronized
    fun acquire(ctx: Context) {
        val l = lock ?: lockFactory(ctx).also { lock = it }
        if (!l.isHeld) runCatching { l.acquire() }
        _held.value = l.isHeld
    }

    @Synchronized
    fun release() {
        lock?.let { if (it.isHeld) runCatching { it.release() } }
        _held.value = false
    }

    @Synchronized
    fun toggle(ctx: Context) {
        if (_held.value) release() else acquire(ctx)
    }

    /** Releases any held lock, drops it, and puts the platform factory back so a test's fake never leaks. */
    @VisibleForTesting
    @Synchronized
    internal fun resetForTest() {
        lock?.let { if (it.isHeld) runCatching { it.release() } }
        lock = null
        lockFactory = platformLockFactory
        _held.value = false
    }

    // No timeout on purpose (as in Termux): the user holds it for a job of unknown length and
    // releases it from the notification, and it is dropped with the last session anyway.
    @SuppressLint("WakelockTimeout")
    private fun platformLock(ctx: Context): Lock {
        val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AkaSSH:terminal").apply {
            setReferenceCounted(false)
        }
        return object : Lock {
            override val isHeld: Boolean get() = wl.isHeld
            override fun acquire() = wl.acquire()
            override fun release() = wl.release()
        }
    }
}
