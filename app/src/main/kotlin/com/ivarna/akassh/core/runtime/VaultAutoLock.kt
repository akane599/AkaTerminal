package com.ivarna.akassh.core.runtime

import android.os.SystemClock
import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The app lock's clock: locks the vault once the app has been out of sight for [graceMs], so that its
 * secrets don't stay in memory. Shorter absences are file pickers and the like.
 *
 * Belongs to the process, as the vault does: an activity may be destroyed and come back in between.
 *
 * @param scope runs on the main thread
 * @param activeTransfers locking would end them, so it waits until there are none
 */
@MainThread
class VaultAutoLock internal constructor(
    private val scope: CoroutineScope,
    private val activeTransfers: StateFlow<Int>,
    private val lockVault: () -> Unit,
    private val graceMs: Long = GRACE_MS,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val isLockEnabled: () -> Boolean = { true },
) {
    @Volatile
    private var leftAtMs: Long? = null
    private var timer: Job? = null

    private val _isUnlockDue = MutableStateFlow(false)

    /**
     * The user was away for too long, but a transfer keeps the vault open: nothing in it may be shown
     * before [onAuthenticated].
     */
    val isUnlockDue: StateFlow<Boolean> = _isUnlockDue.asStateFlow()

    /**
     * Thread-safe check: true when unlock is already due, or the app has been in the background for
     * at least [graceMs] while app lock is enabled (even before [onForeground] or the timer fires).
     */
    fun isLockedOrGraceExpired(): Boolean {
        if (_isUnlockDue.value) return true
        val leftAt = leftAtMs ?: return false
        return isLockEnabled() && (elapsedRealtimeMs() - leftAt) >= graceMs
    }

    /** Call when the app leaves the screen, if the app lock is on. */
    fun onBackground() {
        leftAtMs = elapsedRealtimeMs()
        lockAfterTransfers(delayMs = if (isUnlockDue.value) 0L else graceMs)
    }

    /** Call when the app is back, before it shows anything. */
    fun onForeground() {
        val leftAt = leftAtMs ?: return
        timer?.cancel()
        // Asked here too, as the timer stands still while the device sleeps.
        val wasAwayTooLong = elapsedRealtimeMs() - leftAt >= graceMs
        when {
            !wasAwayTooLong && !isUnlockDue.value -> Unit
            activeTransfers.value == 0 -> lock()
            else -> {
                _isUnlockDue.value = true
                lockAfterTransfers()
            }
        }
        // Clear only after lock() or _isUnlockDue = true has transitioned state so background threads
        // calling isLockedOrGraceExpired() never see a transient fail-open window.
        if (leftAtMs == leftAt) {
            leftAtMs = null
        }
    }

    /** The user proved to be who they are. */
    fun onAuthenticated() {
        leftAtMs = null
        _isUnlockDue.value = false
        timer?.cancel()
    }

    private fun lockAfterTransfers(delayMs: Long = 0) {
        timer?.cancel()
        timer = scope.launch {
            delay(delayMs)
            activeTransfers.first { it == 0 }
            lock()
        }
    }

    private fun lock() {
        lockVault()
        // Opening the vault again asks for it anyway.
        _isUnlockDue.value = false
    }

    private companion object {
        const val GRACE_MS = 30_000L
    }
}
