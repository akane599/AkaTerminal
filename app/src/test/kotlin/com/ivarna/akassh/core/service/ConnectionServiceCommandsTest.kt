package com.ivarna.akassh.core.service

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.ivarna.akassh.core.service.ConnectionService.Companion.ACTION_EXIT
import com.ivarna.akassh.core.service.ConnectionService.Companion.ACTION_TOGGLE_WAKELOCK
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionServiceCommandsTest {

    @After
    fun tearDown() {
        ConnectionService.resetHostForTest()
    }

    private class Recorder(
        private val sessions: Int,
        private val tunnels: Int,
        private val transfers: Int,
    ) : ConnectionServiceCommands.Actions {
        val calls = mutableListOf<String>()

        override fun liveSessionCount(): Int = sessions
        override fun liveTunnelCount(): Int = tunnels
        override fun liveTransferCount(): Int = transfers
        override fun exitAll() { calls += "exitAll" }
        override fun toggleWakeLock() { calls += "toggle" }
        override fun releaseWakeLock() { calls += "release" }
        override fun stop() { calls += "stop" }
        override fun showForeground(sessions: Int, tunnels: Int, transfers: Int) {
            calls += "show $sessions+$tunnels" + if (transfers > 0) "+$transfers" else ""
        }
    }

    /** @param sent the sessions and tunnels in the command; [live] what is really open */
    private fun start(
        action: String?,
        sent: Pair<Int, Int> = 0 to 0,
        live: Pair<Int, Int> = 0 to 0,
        sentTransfers: Int = 0,
        liveTransfers: Int = 0,
    ): List<String> {
        val recorder = Recorder(live.first, live.second, liveTransfers)
        ConnectionServiceCommands.onStartCommand(action, sent.first, sent.second, sentTransfers, recorder)
        return recorder.calls
    }

    @Test
    fun `an update with open connections shows live counts`() {
        assertEquals(listOf("show 2+1"), start(null, live = 2 to 1))
        assertEquals(listOf("show 1+0"), start(null, live = 1 to 0))
        assertEquals(listOf("show 0+1"), start(null, live = 0 to 1))
        assertEquals(listOf("show 2+1"), start(null, sent = 0 to 0, live = 2 to 1))
    }

    @Test
    fun `an update without open connections releases the wakelock and stops`() {
        assertEquals(listOf("release", "stop"), start(null, sent = 2 to 2, live = 0 to 0))
    }

    @Test
    fun `a file transfer alone keeps the service going until it is over`() {
        assertEquals(listOf("show 0+0+1"), start(null, liveTransfers = 1))
        assertEquals(listOf("toggle", "show 0+0+1"), start(ACTION_TOGGLE_WAKELOCK, liveTransfers = 1))
        assertEquals(listOf("release", "stop"), start(null, sentTransfers = 1, liveTransfers = 0))
        assertEquals(listOf("release", "stop"), start(ACTION_TOGGLE_WAKELOCK, sentTransfers = 1))
    }

    @Test
    fun `the toggle goes by the live counts`() {
        assertEquals(listOf("toggle", "show 2+0"), start(ACTION_TOGGLE_WAKELOCK, live = 2 to 0))
        assertEquals(listOf("toggle", "show 0+1"), start(ACTION_TOGGLE_WAKELOCK, sent = 4 to 4, live = 0 to 1))
    }

    @Test
    fun `the toggle never acquires the wakelock without connections`() {
        assertEquals(listOf("release", "stop"), start(ACTION_TOGGLE_WAKELOCK, sent = 3 to 0))
    }

    @Test
    fun `exit closes everything, releases the wakelock and stops`() {
        assertEquals(listOf("exitAll", "release", "stop"), start(ACTION_EXIT, live = 2 to 1))
        assertEquals(listOf("exitAll", "release", "stop"), start(ACTION_EXIT))
    }

    @Test
    fun `the summary leaves out what there is none of`() {
        assertEquals("2 sessions", ConnectionServiceCommands.summary(2, 0))
        assertEquals("1 tunnel", ConnectionServiceCommands.summary(0, 1))
        assertEquals("2 sessions · 1 tunnel", ConnectionServiceCommands.summary(2, 1))
        assertEquals("1 session · 3 tunnels", ConnectionServiceCommands.summary(1, 3))
        assertEquals("1 session · 1 transfer", ConnectionServiceCommands.summary(1, 0, 1))
        assertEquals("2 transfers", ConnectionServiceCommands.summary(0, 0, 2))
    }

    @Test
    fun `notification uses private visibility and requires authentication for actions`() {
        val builder = ConnectionService.configureNotification(
            builder = NotificationCompat.Builder(ContextWrapper(null), "connections"),
            title = "AkaSSH",
            text = "1 session",
            contentIntent = null,
            exitLabel = "Exit",
            exitIntent = null,
            wakeLockLabel = "Hold wakelock",
            wakeLockIntent = null,
        )
        val visibilityField = NotificationCompat.Builder::class.java.getDeclaredField("mVisibility").apply {
            isAccessible = true
        }
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, visibilityField.getInt(builder))
        assertEquals(2, builder.mActions.size)
        assertTrue(builder.mActions.all { it.isAuthenticationRequired })
    }

    @Test
    fun `stale intent extras do not keep service alive when live counts are zero`() {
        assertEquals(listOf("release", "stop"), start(null, sent = 1 to 0, live = 0 to 0))
        assertEquals(listOf("release", "stop"), start(null, sentTransfers = 1, liveTransfers = 0))
    }

    @Test
    fun `onDestroy after a newer sync does not clobber isStarted or drop the final stop`() {
        val state = ConnectionServiceState()
        val events = mutableListOf<String>()

        fun sync(isNeeded: Boolean) = state.sync(
            isNeeded = isNeeded,
            releaseWakeLock = { events += "release" },
            startService = { events += "startService" },
            startForegroundService = { events += "startForegroundService" },
            stopService = { events += "stopService" },
        )

        // 1. Service starts for an open session, then the session closes.
        sync(isNeeded = true)
        sync(isNeeded = false)
        assertEquals(listOf("startForegroundService", "release", "startService"), events)
        events.clear()

        // 2. Old instance stops itself (stopSelfResult == true), queueing onDestroy().
        val stoppedAtSeq = state.stop { true }
        assertNotNull(stoppedAtSeq)
        assertFalse(state.isStartedForTest)

        // 3. Before onDestroy() runs, a brief session starts via sync(true).
        sync(isNeeded = true)
        assertEquals(listOf("startForegroundService"), events)
        assertTrue(state.isStartedForTest)
        events.clear()

        // 4. Old instance's onDestroy() must NOT clobber isStarted for the queued start.
        state.onDestroy(stoppedAtSeq) { events += "destroyRelease" }
        assertTrue(state.isStartedForTest)
        assertEquals(emptyList<String>(), events)

        // 5. Brief session ends: sync(false) MUST still dispatch startService to stop the new instance.
        sync(isNeeded = false)
        assertEquals(listOf("release", "startService"), events)

        // 6. Pending foreground start is tracked so the new instance satisfies startForegroundService().
        assertTrue(state.consumePendingForegroundStart())
        assertFalse(state.consumePendingForegroundStart())

        // 7. When the new instance stops with no newer start, onDestroy clears state and releases wakelock.
        val finalStoppedAt = state.stop { true }
        assertNotNull(finalStoppedAt)
        events.clear()
        state.onDestroy(finalStoppedAt) { events += "destroyRelease" }
        assertFalse(state.isStartedForTest)
        assertEquals(listOf("destroyRelease"), events)
    }

    @Test
    fun `toggle wakelock releases wakelock and stops if last connection closes during toggle`() {
        var liveSessions = 1
        val calls = mutableListOf<String>()
        val actions = object : ConnectionServiceCommands.Actions {
            override fun liveSessionCount(): Int = liveSessions
            override fun liveTunnelCount(): Int = 0
            override fun liveTransferCount(): Int = 0
            override fun exitAll() { calls += "exitAll" }
            override fun toggleWakeLock() {
                calls += "toggle"
                // Simulate the last session disconnecting concurrently while toggling.
                liveSessions = 0
            }
            override fun releaseWakeLock() { calls += "release" }
            override fun stop() { calls += "stop" }
            override fun showForeground(sessions: Int, tunnels: Int, transfers: Int) {
                calls += "show $sessions+$tunnels"
            }
        }

        ConnectionServiceCommands.onStartCommand(ACTION_TOGGLE_WAKELOCK, 0, 0, 0, actions)

        assertEquals(listOf("toggle", "release", "stop"), calls)
    }

    @Test
    fun `prepareForeground releases wakelock and refuses foreground when connections closed while not started`() {
        val state = ConnectionServiceState()
        val events = mutableListOf<String>()

        // sync(false) while isStarted == false sends no stop intent.
        state.sync(
            isNeeded = false,
            releaseWakeLock = { events += "syncRelease" },
            startService = { events += "startService" },
            startForegroundService = { events += "startForegroundService" },
            stopService = { events += "stopService" },
        )
        assertEquals(listOf("syncRelease"), events)
        events.clear()

        // Concurrent toggle enters prepareForeground after live counts dropped to 0.
        val shouldShow = state.prepareForeground(
            isStillNeeded = { false },
            releaseWakeLock = { events += "prepareRelease" },
        )
        assertFalse(shouldShow)
        assertFalse(state.isStartedForTest)
        assertEquals(listOf("prepareRelease"), events)

        // When connections ARE still live, prepareForeground sets isStarted so a later sync(false) stops it.
        events.clear()
        assertTrue(state.prepareForeground(isStillNeeded = { true }, releaseWakeLock = { events += "prepareRelease" }))
        assertTrue(state.isStartedForTest)
        state.sync(
            isNeeded = false,
            releaseWakeLock = { events += "syncRelease" },
            startService = { events += "startService" },
            startForegroundService = { events += "startForegroundService" },
            stopService = { events += "stopService" },
        )
        assertEquals(listOf("syncRelease", "startService"), events)
    }

    @Test
    fun `buildLaunchIntent delegates to ConnectionServiceHost without depending on MainActivity`() {
        var createdIntent: Intent? = null
        val host = object : ConnectionServiceHost {
            override fun liveSessionCount() = 1
            override fun liveTunnelCount() = 0
            override fun liveTransferCount() = 0
            override fun isWakeLockHeld() = false
            override fun toggleWakeLock(context: Context) {}
            override fun releaseWakeLock() {}
            override fun createLaunchIntent(context: Context): Intent {
                return Intent().also { createdIntent = it }
            }
        }
        val ctx = ContextWrapper(null)

        val resolved = ConnectionService.buildLaunchIntent(ctx, host, sessions = 1, transfers = 0)
        assertSame(createdIntent, resolved)

        val fallback = ConnectionService.buildLaunchIntent(ctx, host = null, sessions = 0, transfers = 0)
        assertNull(fallback)
    }

    @Test
    fun `sync before host registration does not throw when counts are zero`() {
        ConnectionService.resetHostForTest()
        ConnectionService.sync(ContextWrapper(null), sessions = 0, tunnels = 0, transfers = 0)
    }

    @Test
    fun `resetHostForTest resets service state so cross-test state never leaks`() {
        val startedWith = mutableListOf<String>()
        val trackingContext = object : ContextWrapper(null) {
            override fun startForegroundService(service: Intent?): android.content.ComponentName? {
                startedWith += "startForegroundService"
                return null
            }

            override fun startService(service: Intent?): android.content.ComponentName? {
                startedWith += "startService"
                return null
            }
        }

        ConnectionService.sync(trackingContext, sessions = 1, tunnels = 0, transfers = 0)
        assertEquals(listOf("startForegroundService"), startedWith)

        ConnectionService.resetHostForTest()
        startedWith.clear()

        // After resetHostForTest(), state must be reset so a new live count calls startForegroundService again.
        ConnectionService.sync(trackingContext, sessions = 1, tunnels = 0, transfers = 0)
        assertEquals(listOf("startForegroundService"), startedWith)
    }
}
