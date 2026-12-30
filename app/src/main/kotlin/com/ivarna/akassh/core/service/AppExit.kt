package com.ivarna.akassh.core.service

import android.content.Context
import android.util.Log
import androidx.annotation.MainThread
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** "Exit" from the notification: ends every connection and closes the app, so that nothing keeps running. */
object AppExit {

    /** Runtime-provided teardown hooks so [AppExit] stays decoupled from `core.runtime`. */
    interface RuntimeHandler {
        fun beginExit() = Unit
        fun releaseWakeLock()
        fun stopTunnels()
        fun closeSessions(app: Context)
        fun closeConnections()
        fun lockVault()
    }

    /** The side effects, behind a seam so that their order and independence are JVM-tested. */
    internal interface Actions {
        fun beginExit() = Unit
        fun releaseWakeLock()
        fun stopTunnels()
        fun closeSessions()

        /** What is left, SFTP included. */
        fun closeConnections()
        fun lockVault()
        fun finishUi()
    }

    @Volatile
    private var runtimeHandler: RuntimeHandler? = null

    private val _finishRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** MainActivity collects this for as long as it exists, and closes its task. */
    val finishRequests: SharedFlow<Unit> = _finishRequests.asSharedFlow()

    fun registerRuntimeHandler(handler: RuntimeHandler) {
        runtimeHandler = handler
    }

    internal fun resetRuntimeHandlerForTest() {
        runtimeHandler = null
    }

    @MainThread
    fun exitAll(ctx: Context) = run(platformActions(ctx.applicationContext ?: ctx))

    internal fun run(actions: Actions) {
        // Each on its own: one that fails must not leave the others undone.
        step("mark exit in progress") { actions.beginExit() }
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
        private val handler = runtimeHandler

        override fun beginExit() {
            handler?.beginExit()
        }
        override fun releaseWakeLock() {
            handler?.releaseWakeLock()
        }
        override fun stopTunnels() {
            handler?.stopTunnels()
        }
        override fun closeSessions() {
            handler?.closeSessions(app)
        }
        override fun closeConnections() {
            handler?.closeConnections()
        }
        override fun lockVault() {
            handler?.lockVault()
        }
        override fun finishUi() {
            _finishRequests.tryEmit(Unit)
        }
    }

    private const val TAG = "AppExit"
}
