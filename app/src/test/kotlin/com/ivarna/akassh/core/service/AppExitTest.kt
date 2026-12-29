package com.ivarna.akassh.core.service

import org.junit.Assert.assertEquals
import org.junit.Test

class AppExitTest {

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
}
