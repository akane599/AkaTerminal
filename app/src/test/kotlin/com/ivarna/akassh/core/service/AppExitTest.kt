package com.ivarna.akassh.core.service

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppExitTest {

    @After
    fun tearDown() {
        AppExit.resetRuntimeHandlerForTest()
    }

    private class Recorder(private val failing: Set<String> = emptySet()) : AppExit.Actions {
        val calls = mutableListOf<String>()

        override fun releaseWakeLock() = record("wakelock")
        override fun stopTunnels() = record("tunnels")
        override fun closeSessions() = record("sessions")
        override fun closeConnections() = record("connections")
        override fun lockVault() = record("vault")
        override fun finishUi() = record("finish")

        private fun record(name: String) {
            calls += name
            if (name in failing) throw IllegalStateException(name)
        }
    }

    private val steps = listOf("wakelock", "tunnels", "sessions", "connections", "vault", "finish")

    @Test
    fun `exit ends the connections, then closes the UI`() {
        val recorder = Recorder()
        AppExit.run(recorder)
        assertEquals(steps, recorder.calls)
    }

    @Test
    fun `exit locks the vault after closing connections and before finishing UI`() {
        val recorder = Recorder(failing = setOf("connections"))
        AppExit.run(recorder)
        assertEquals(steps, recorder.calls)
    }

    @Test
    fun `a failing step doesn't leave the others undone`() {
        for (failing in steps.map { setOf(it) } + listOf(steps.toSet())) {
            val recorder = Recorder(failing)
            AppExit.run(recorder)
            assertEquals("failing: $failing", steps, recorder.calls)
        }
    }

    @Test
    fun `exitAll delegates to registered runtime handler without requiring AppRuntime`() = runTest {
        val calls = mutableListOf<String>()
        var capturedContext: Context? = null
        val appContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        AppExit.registerRuntimeHandler(
            object : AppExit.RuntimeHandler {
                override fun releaseWakeLock() { calls += "wakelock" }
                override fun stopTunnels() { calls += "tunnels" }
                override fun closeSessions(app: Context) {
                    capturedContext = app
                    calls += "sessions"
                }
                override fun closeConnections() { calls += "connections" }
                override fun lockVault() { calls += "vault" }
            },
        )
        val finishDeferred = async(UnconfinedTestDispatcher(testScheduler)) { AppExit.finishRequests.first() }

        AppExit.exitAll(appContext)

        finishDeferred.await()
        assertEquals(listOf("wakelock", "tunnels", "sessions", "connections", "vault"), calls)
        assertSame(appContext, capturedContext)
    }

    @Test
    fun `exitAll before handler registration is safe and still requests UI finish`() = runTest {
        AppExit.resetRuntimeHandlerForTest()
        val finishDeferred = async(UnconfinedTestDispatcher(testScheduler)) { AppExit.finishRequests.first() }

        AppExit.exitAll(ContextWrapper(null))

        finishDeferred.await()
    }

    @Test
    fun `beginExit runs first before teardown steps and isolates failures`() {
        val calls = mutableListOf<String>()
        val actions = object : AppExit.Actions {
            override fun beginExit() {
                calls += "beginExit"
                throw IllegalStateException("simulated beginExit failure")
            }
            override fun releaseWakeLock() { calls += "wakelock" }
            override fun stopTunnels() { calls += "tunnels" }
            override fun closeSessions() { calls += "sessions" }
            override fun closeConnections() { calls += "connections" }
            override fun lockVault() { calls += "vault" }
            override fun finishUi() { calls += "finish" }
        }
        AppExit.run(actions)
        assertEquals(listOf("beginExit") + steps, calls)
    }
}
