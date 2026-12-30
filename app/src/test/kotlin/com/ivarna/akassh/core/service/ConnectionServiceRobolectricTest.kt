package com.ivarna.akassh.core.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.ivarna.akassh.MainActivity
import com.ivarna.akassh.R
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLease
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.terminal.OpenSessionResult
import com.ivarna.akassh.core.terminal.TerminalWakeLock
import com.ivarna.akassh.core.tunnel.OpenForward
import com.ivarna.akassh.core.tunnel.TunnelForwarder
import com.ivarna.akassh.core.tunnel.TunnelManager
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.VaultState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionServiceRobolectricTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val testScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        testScopes.forEach { it.cancel() }
        testScopes.clear()
    }

    private fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    private fun drainStartedServices(): List<Intent> {
        val shadowApp = Shadows.shadowOf(app)
        val intents = mutableListOf<Intent>()
        while (true) {
            val next = shadowApp.nextStartedService ?: break
            intents += next
        }
        return intents
    }

    private fun testHost(id: String = "host-1") = HostProfile(
        id = id,
        name = "Test Host",
        hostname = "127.0.0.1",
        username = "akane",
    )

    private fun testRule(id: String = "rule-1", hostId: String = "host-1") = PortForwardRule(
        id = id,
        name = "Tunnel $id",
        hostId = hostId,
        direction = ForwardDirection.LOCAL,
        localPort = 8080,
        remoteHost = "127.0.0.1",
        remotePort = 80,
    )

    @Test
    fun onStartCommand_withLiveSession_entersSpecialUseForeground_andBuildsImmutableAuthRequiredActions() {
        var liveSessions = 1
        ConnectionService.resetHostForTest()
        ConnectionService.registerHost(
            object : ConnectionServiceHost {
                override fun liveSessionCount(): Int = liveSessions
                override fun liveTunnelCount(): Int = 0
                override fun liveTransferCount(): Int = 0
                override fun isWakeLockHeld(): Boolean = false
                override fun toggleWakeLock(context: Context) = Unit
                override fun releaseWakeLock() = Unit
                override fun createLaunchIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            },
        )

        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        val service = controller.get()
        assertNull("ConnectionService must not be bindable", service.onBind(Intent()))

        val nm = app.getSystemService(NotificationManager::class.java)
        assertNotNull("onCreate must register the connections notification channel", nm.getNotificationChannel("connections"))

        service.onStartCommand(
            Intent(app, ConnectionService::class.java)
                .putExtra(ConnectionService.EXTRA_SESSION_COUNT, 1),
            0,
            1,
        )

        val shadowService = Shadows.shadowOf(service)
        assertFalse(shadowService.isForegroundStopped)
        assertFalse(shadowService.isStoppedBySelf)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
        assertEquals(1001, shadowService.lastForegroundNotificationId)

        val notification = shadowService.lastForegroundNotification
        assertNotNull("Expected foreground notification", notification)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals(app.getString(R.string.terminal_notification_title), notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("1 session", notification.extras.getCharSequence(Notification.EXTRA_TEXT))

        val contentPending = notification.contentIntent
        assertNotNull("Expected content PendingIntent", contentPending)
        val shadowContent = Shadows.shadowOf(contentPending)
        assertTrue("Content PendingIntent must be an Activity intent", shadowContent.isActivity)
        assertTrue("Content PendingIntent must set FLAG_IMMUTABLE", shadowContent.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals(LaunchTargets.PAGE_TERMINAL, shadowContent.savedIntent.getStringExtra(LaunchTargets.EXTRA_TARGET_PAGE))

        val actions = notification.actions
        assertNotNull(actions)
        assertEquals(2, actions.size)
        for (action in actions) {
            assertTrue("Notification action '${action.title}' must require authentication", action.isAuthenticationRequired)
            val shadowPi = Shadows.shadowOf(action.actionIntent)
            assertTrue("Action '${action.title}' must target a Service", shadowPi.isService)
            assertTrue("Action '${action.title}' must set FLAG_IMMUTABLE", shadowPi.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        }
        assertEquals(ConnectionService.ACTION_EXIT, Shadows.shadowOf(actions[0].actionIntent).savedIntent.action)
        assertEquals(ConnectionService.ACTION_TOGGLE_WAKELOCK, Shadows.shadowOf(actions[1].actionIntent).savedIntent.action)

        liveSessions = 0
        controller.destroy()
    }

    @Test
    fun onStartCommand_actionToggleWakeLock_togglesAndUpdatesNotification_andStopsWhenZero() {
        var liveSessions = 1
        ConnectionService.resetHostForTest()
        ConnectionService.registerHost(
            object : ConnectionServiceHost {
                override fun liveSessionCount(): Int = liveSessions
                override fun liveTunnelCount(): Int = 0
                override fun liveTransferCount(): Int = 0
                override fun isWakeLockHeld(): Boolean = TerminalWakeLock.held.value
                override fun toggleWakeLock(context: Context) = TerminalWakeLock.toggle(context)
                override fun releaseWakeLock() = TerminalWakeLock.release()
                override fun createLaunchIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            },
        )

        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        val service = controller.get()
        val shadowService = Shadows.shadowOf(service)

        // Toggle ON while live session exists -> acquires wakelock and updates notification.
        service.onStartCommand(
            Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_TOGGLE_WAKELOCK),
            0,
            1,
        )

        assertTrue("ACTION_TOGGLE_WAKELOCK must acquire wakelock", TerminalWakeLock.held.value)
        assertFalse(shadowService.isForegroundStopped)
        val heldNotification = shadowService.lastForegroundNotification
        assertNotNull(heldNotification)
        assertEquals(
            app.getString(R.string.terminal_notification_wakelock_held, "1 session"),
            heldNotification.extras.getCharSequence(Notification.EXTRA_TEXT),
        )
        assertEquals(
            app.getString(R.string.terminal_wakelock_release),
            heldNotification.actions[1].title,
        )

        // Toggle OFF -> releases wakelock and updates notification label back to "Hold wakelock".
        service.onStartCommand(
            Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_TOGGLE_WAKELOCK),
            0,
            2,
        )

        assertFalse("Second ACTION_TOGGLE_WAKELOCK must release wakelock", TerminalWakeLock.held.value)
        assertFalse(shadowService.isForegroundStopped)
        val releasedNotification = shadowService.lastForegroundNotification
        assertEquals("1 session", releasedNotification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(
            app.getString(R.string.terminal_wakelock_hold),
            releasedNotification.actions[1].title,
        )

        // With 0 live connections, ACTION_TOGGLE_WAKELOCK must NOT acquire wakelock and must stop service.
        liveSessions = 0
        service.onStartCommand(
            Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_TOGGLE_WAKELOCK),
            0,
            3,
        )

        assertFalse("Wakelock must not be acquired when no connections are live", TerminalWakeLock.held.value)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun onStartCommand_actionExit_withActiveTunnelAndTransfer_stopsCleanlyWithoutReenteringForeground() = runBlocking {
        AppRuntime.resetForTest()
        AppRuntime.initialize(app, MainActivity::class.java)
        AppRuntime.vault.unlock()

        val tunnelCloseStarted = CountDownLatch(1)
        val allowTunnelClose = CountDownLatch(1)
        val tunnelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { testScopes += it }
        val fakeConnector = object : SshConnector {
            override suspend fun acquire(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                options: SshConnectOptions,
            ): SshSessionLease = FakeLease(profile)

            override suspend fun execCommand(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                command: String,
                timeoutMs: Long,
                options: SshConnectOptions,
            ): SshExecResult = error("Unused")
        }
        val fakeForwarder = object : TunnelForwarder {
            override fun open(lease: SshSessionLease, rule: PortForwardRule, options: SshConnectOptions): OpenForward =
                OpenForward(boundPort = rule.localPort) {
                    tunnelCloseStarted.countDown()
                    allowTunnelClose.await(5, TimeUnit.SECONDS)
                }
        }
        AppRuntime.replaceTunnelsForTest { onCountChanged, onTunnelStarted ->
            TunnelManager(
                connector = fakeConnector,
                onActiveCountChanged = onCountChanged,
                forwarder = fakeForwarder,
                ioDispatcher = Dispatchers.IO,
                cleanupScope = tunnelScope,
                onTunnelStarted = onTunnelStarted,
            )
        }

        val profile = testHost("conc004-host")
        val rule = testRule("conc004-rule", profile.id)
        val opened = AppRuntime.sessions.openSession(app, profile)
        assertTrue(opened is OpenSessionResult.Opened)
        val startedTunnel = AppRuntime.tunnels.startTunnel(rule, profile, FakeLookup(profile), FakeInteraction())
        assertTrue("Expected active tunnel, got $startedTunnel", startedTunnel.isSuccess)
        AppRuntime.beginSftpTransfer()
        TerminalWakeLock.acquire(app)
        assertTrue(TerminalWakeLock.held.value)
        assertEquals(1, AppRuntime.sessions.liveSessionCount)
        assertEquals(1, AppRuntime.tunnels.activeCount)
        assertEquals(1, AppRuntime.activeSftpTransferCount)

        // Start ConnectionService into foreground with the live session, tunnel, and transfer.
        val initialIntents = drainStartedServices()
        assertTrue("Expected ConnectionService sync intents before exit", initialIntents.isNotEmpty())
        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        val service = controller.get()
        val shadowService = Shadows.shadowOf(service)
        try {
            service.onStartCommand(initialIntents.last(), 0, 1)
            assertFalse(shadowService.isForegroundStopped)
            drainStartedServices()

            // Deliver ACTION_EXIT while both the tunnel teardown (blocked on latch) and SFTP transfer are still active.
            service.onStartCommand(
                Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_EXIT),
                0,
                2,
            )
            ShadowLooper.idleMainLooper()

            // CONC-004: ACTION_EXIT must NOT enqueue a follow-up startService/startForegroundService intent.
            val intentsAfterExit = drainStartedServices()
            assertEquals(
                "ACTION_EXIT must not enqueue a follow-up service restart while tunnel/transfer teardown drains",
                emptyList<Intent>(),
                intentsAfterExit,
            )
            assertTrue("Service must leave foreground on ACTION_EXIT", shadowService.isForegroundStopped)
            assertTrue("Foreground notification must be removed on ACTION_EXIT", shadowService.notificationShouldRemoved)
            assertTrue("Service must stop cleanly on ACTION_EXIT", shadowService.isStoppedBySelf)
            assertFalse("ACTION_EXIT must release wakelock", TerminalWakeLock.held.value)
            assertEquals(0, AppRuntime.sessions.sessionCount)
            assertTrue(AppRuntime.vault.state.value is VaultState.Locked)

            // Even if a pre-exit sync intent was already queued in AMS behind ACTION_EXIT, delivering it while
            // transfer teardown is still draining must stop rather than re-entering foreground.
            service.onStartCommand(
                Intent(app, ConnectionService::class.java)
                    .putExtra(ConnectionService.EXTRA_TUNNEL_COUNT, 1)
                    .putExtra(ConnectionService.EXTRA_TRANSFER_COUNT, 1),
                0,
                3,
            )
            assertTrue("Stale racing sync during exit must not re-enter foreground", shadowService.isForegroundStopped)

            // Finish async tunnel teardown while SFTP transfer is still active -> must NOT resurrect ConnectionService.
            assertTrue("Expected AppExit to trigger tunnel teardown", tunnelCloseStarted.await(3, TimeUnit.SECONDS))
            allowTunnelClose.countDown()
            awaitCondition { AppRuntime.tunnels.activeCount == 0 }
            assertEquals(
                "Completing tunnel teardown while SFTP transfer drains must not resurrect ConnectionService",
                emptyList<Intent>(),
                drainStartedServices(),
            )

            // Finish SFTP transfer teardown -> still no resurrection.
            AppRuntime.endSftpTransfer()
            assertEquals(0, AppRuntime.activeSftpTransferCount)
            assertEquals(emptyList<Intent>(), drainStartedServices())
        } finally {
            allowTunnelClose.countDown()
            controller.destroy()
        }

        // Post-exit recovery: starting a new tunnel, session, or SFTP transfer clears isExiting and restarts service.
        // 1. New tunnel after exit:
        val rule2 = testRule("conc004-rule-2", profile.id)
        assertTrue(AppRuntime.tunnels.startTunnel(rule2, profile, FakeLookup(profile), FakeInteraction()).isSuccess)
        val afterNewTunnel = drainStartedServices()
        assertEquals("New tunnel after exit must restart ConnectionService", 1, afterNewTunnel.size)
        assertEquals(1, afterNewTunnel.single().getIntExtra(ConnectionService.EXTRA_TUNNEL_COUNT, 0))

        // Exit again and verify new session recovery:
        val controller2 = Robolectric.buildService(ConnectionService::class.java).create()
        val service2 = controller2.get()
        service2.onStartCommand(afterNewTunnel.single(), 0, 1)
        service2.onStartCommand(Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_EXIT), 0, 2)
        ShadowLooper.idleMainLooper()
        awaitCondition { AppRuntime.tunnels.activeCount == 0 }
        drainStartedServices()
        controller2.destroy()

        AppRuntime.vault.unlock()
        assertTrue(AppRuntime.sessions.openSession(app, profile) is OpenSessionResult.Opened)
        val afterNewSession = drainStartedServices()
        assertEquals("New session after exit must restart ConnectionService", 1, afterNewSession.size)
        assertEquals(1, afterNewSession.single().getIntExtra(ConnectionService.EXTRA_SESSION_COUNT, 0))

        // Exit again and verify new SFTP transfer recovery:
        val controller3 = Robolectric.buildService(ConnectionService::class.java).create()
        val service3 = controller3.get()
        service3.onStartCommand(afterNewSession.single(), 0, 1)
        service3.onStartCommand(Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_EXIT), 0, 2)
        ShadowLooper.idleMainLooper()
        drainStartedServices()
        controller3.destroy()

        AppRuntime.beginSftpTransfer()
        val afterNewTransfer = drainStartedServices()
        assertEquals("New SFTP transfer after exit must restart ConnectionService", 1, afterNewTransfer.size)
        assertEquals(1, afterNewTransfer.single().getIntExtra(ConnectionService.EXTRA_TRANSFER_COUNT, 0))
        AppRuntime.endSftpTransfer()
    }

    @Test
    fun onStartCommand_zeroLiveCountsAfterPendingForegroundStart_satisfiesStartForegroundBeforeStopping() {
        var liveSessions = 1
        ConnectionService.resetHostForTest()
        ConnectionService.registerHost(
            object : ConnectionServiceHost {
                override fun liveSessionCount(): Int = liveSessions
                override fun liveTunnelCount(): Int = 0
                override fun liveTransferCount(): Int = 0
                override fun isWakeLockHeld(): Boolean = false
                override fun toggleWakeLock(context: Context) = Unit
                override fun releaseWakeLock() = Unit
                override fun createLaunchIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            },
        )
        drainStartedServices()

        // sync() dispatches startForegroundService() and marks pendingForegroundStart = true.
        ConnectionService.sync(app, sessions = 1, tunnels = 0, transfers = 0)
        val startIntent = drainStartedServices().single()

        // Session closes before Android delivers onStartCommand().
        liveSessions = 0

        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        val service = controller.get()
        val shadowService = Shadows.shadowOf(service)
        service.onStartCommand(startIntent, 0, 1)

        // Must have satisfied startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE) (avoiding
        // ForegroundServiceDidNotStartInTimeException) before stopForeground(STOP_FOREGROUND_REMOVE) cleared it.
        assertEquals(
            "Service must call startForeground(SPECIAL_USE) before stopping when started via startForegroundService",
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            service.foregroundServiceType,
        )
        assertNull("STOP_FOREGROUND_REMOVE must remove the temporary foreground notification", shadowService.lastForegroundNotification)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        controller.destroy()

        // Control check: without a pending startForegroundService(), zero live counts stops without entering foreground.
        ConnectionService.resetHostForTest()
        ConnectionService.registerHost(
            object : ConnectionServiceHost {
                override fun liveSessionCount(): Int = 0
                override fun liveTunnelCount(): Int = 0
                override fun liveTransferCount(): Int = 0
                override fun isWakeLockHeld(): Boolean = false
                override fun toggleWakeLock(context: Context) = Unit
                override fun releaseWakeLock() = Unit
                override fun createLaunchIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            },
        )
        val idleController = Robolectric.buildService(ConnectionService::class.java).create()
        val idleService = idleController.get()
        idleService.onStartCommand(Intent(app, ConnectionService::class.java), 0, 1)
        assertEquals(0, idleService.foregroundServiceType)
        assertTrue(Shadows.shadowOf(idleService).isStoppedBySelf)
        idleController.destroy()
    }

    @Test
    fun onDestroy_releasesWakeLock() {
        ConnectionService.resetHostForTest()
        ConnectionService.registerHost(
            object : ConnectionServiceHost {
                override fun liveSessionCount(): Int = 1
                override fun liveTunnelCount(): Int = 0
                override fun liveTransferCount(): Int = 0
                override fun isWakeLockHeld(): Boolean = TerminalWakeLock.held.value
                override fun toggleWakeLock(context: Context) = TerminalWakeLock.toggle(context)
                override fun releaseWakeLock() = TerminalWakeLock.release()
                override fun createLaunchIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            },
        )

        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        controller.get().onStartCommand(
            Intent(app, ConnectionService::class.java).putExtra(ConnectionService.EXTRA_SESSION_COUNT, 1),
            0,
            1,
        )

        TerminalWakeLock.acquire(app)
        assertTrue(TerminalWakeLock.held.value)

        // System destroys service without stopSelf -> onDestroy must release the held wakelock.
        controller.destroy()
        assertFalse("onDestroy must release TerminalWakeLock", TerminalWakeLock.held.value)
    }
}
