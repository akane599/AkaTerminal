package com.ivarna.akassh.core.service

import android.content.Context
import android.util.Log
import androidx.annotation.MainThread
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.terminal.TerminalWakeLock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** "Exit" from the notification: ends every connection and closes the app, so that nothing keeps running. */
object AppExit {

    /** The side effects, behind a seam so that their order and independence are JVM-tested. */
    internal interface Actions {
        fun releaseWakeLock()
        fun stopTunnels()
        fun closeSessions()

        /** What is left, SFTP included. */
        fun closeConnections()
        fun lockVault()
        fun finishUi()
    }

    private val _finishRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** MainActivity collects this for as long as it exists, and closes its task. */
    val finishRequests: SharedFlow<Unit> = _finishRequests.asSharedFlow()

    @MainThread
    fun exitAll(ctx: Context) = run(platformActions(ctx.applicationContext))

    internal fun run(actions: Actions) {
        // Each on its own: one that fails must not leave the others undone.
        step("release the wakelock") { actions.releaseWakeLock() }
        step("stop tunnels") { actions.stopTunnels() }
        step("close sessions") { actions.closeSessions() }
        step("close connections") { actions.closeConnections() }
        step("lock the vault") { actions.lockVault() }
        step("finish the UI") { actions.finishUi() }
    }

    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Exit: couldn't $name", e)
        }
    }

    private fun platformActions(app: Context) = object : Actions {
        override fun releaseWakeLock() = TerminalWakeLock.release()
        override fun stopTunnels() = AppRuntime.stopAllTunnels()
        override fun closeSessions() = AppRuntime.sessions.closeAll(app)
        override fun closeConnections() = AppRuntime.ssh.closeAll()
        override fun lockVault() = AppRuntime.vault.lock()
        override fun finishUi() {
            _finishRequests.tryEmit(Unit)
        }
    }

    private const val TAG = "AppExit"
}
