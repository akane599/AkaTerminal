package com.ivarna.akassh.core.runtime

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.ivarna.akassh.MainActivity
import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.power.PowerAndNetworkMonitor
import com.ivarna.akassh.core.service.AppExit
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.SshConnectionManager
import com.ivarna.akassh.core.ssh.SshDialer
import com.ivarna.akassh.core.ssh.SshLink
import com.ivarna.akassh.core.terminal.OpenSessionResult
import com.ivarna.akassh.core.terminal.TerminalWakeLock
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * Robolectric wiring tests for AppRuntime initialization, vault-lock credential scrubbing,
 * AppExit teardown delegation, and PowerAndNetworkMonitor API 34+ receiver lifecycle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppRuntimeWiringRobolectricTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    @Test
    fun initialize_isIdempotent_andPreservesSingletonInstances() {
        AppRuntime.resetForTest()
        AppRuntime.initialize(app, MainActivity::class.java)

        val vault = AppRuntime.vault
        val ssh = AppRuntime.ssh
        val tunnels = AppRuntime.tunnels
        val sftp = AppRuntime.sftp
        val sftpTransfers = AppRuntime.sftpTransfers
        val sessions = AppRuntime.sessions
        val powerMonitor = AppRuntime.powerMonitor
        val vaultAutoLock = AppRuntime.vaultAutoLock
        val receiverCountAfterFirstInit = Shadows.shadowOf(app).registeredReceivers.size

        AppRuntime.initialize(app, MainActivity::class.java)

        assertSame(vault, AppRuntime.vault)
        assertSame(ssh, AppRuntime.ssh)
        assertSame(tunnels, AppRuntime.tunnels)
        assertSame(sftp, AppRuntime.sftp)
        assertSame(sftpTransfers, AppRuntime.sftpTransfers)
        assertSame(sessions, AppRuntime.sessions)
        assertSame(powerMonitor, AppRuntime.powerMonitor)
        assertSame(vaultAutoLock, AppRuntime.vaultAutoLock)
        assertEquals(receiverCountAfterFirstInit, Shadows.shadowOf(app).registeredReceivers.size)
    }

    @Test
    fun vaultLock_scrubsPendingSessionCredentials_andClearsSftpQuickHost() {
        runBlocking { AppRuntime.vault.unlock() }
        assertTrue(AppRuntime.vault.state.value is VaultState.Unlocked)

        val quickHost = HostProfile(
            id = "quick-1",
            name = "Quick Server",
            hostname = "127.0.0.1",
            username = "akane",
            password = "top-secret-password",
        )
        val openResult = AppRuntime.sessions.openSession(app, quickHost)
        assertTrue("Expected session to open, was $openResult", openResult is OpenSessionResult.Opened)
        AppRuntime.sftpQuickHost.value = quickHost

        val transport = AppRuntime.sessions.activeSession?.sshTransport
        assertNotNull(transport)
        assertTrue("Unstarted SSH transport should hold pending password before lock", transport!!.hasPendingPasswordForTest)

        AppRuntime.vault.lock()

        awaitCondition {
            AppRuntime.vault.state.value is VaultState.Locked &&
                !transport.hasPendingPasswordForTest &&
                AppRuntime.sftpQuickHost.value == null
        }
    }

    @Test
    fun appExit_closesSessions_locksVault_clearsQuickHost_andEmitsFinishRequest() = runBlocking {
        AppRuntime.vault.unlock()
        val quickHost = HostProfile(
            id = "exit-1",
            name = "Exit Host",
            hostname = "127.0.0.1",
            username = "akane",
            password = "ephemeral-password",
        )
        assertTrue(AppRuntime.sessions.openSession(app, quickHost) is OpenSessionResult.Opened)
        AppRuntime.sftpQuickHost.value = quickHost
        assertEquals(1, AppRuntime.sessions.sessionCount)

        val finishEvent = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(3_000L) { AppExit.finishRequests.first() }
        }

        AppExit.exitAll(app)
        ShadowLooper.idleMainLooper()
        finishEvent.await()

        assertEquals(0, AppRuntime.sessions.sessionCount)
        assertTrue(AppRuntime.vault.state.value is VaultState.Locked)
        assertNull(AppRuntime.sftpQuickHost.value)
    }

    @Test
    fun powerAndNetworkMonitor_registersAndUnregistersScreenReceiverCleanly_onApi34() {
        val events = mutableListOf<String>()
        val monitor = PowerAndNetworkMonitor(
            app,
            { false },
            object : PowerAndNetworkMonitor.Listener {
                override fun onPolicyChanged(isInBackground: Boolean, moshPowerState: MoshPowerState) {
                    events += "policy:$isInBackground:$moshPowerState"
                }

                override fun onForegroundReturn() {
                    events += "foreground_return"
                }

                override fun onNetworkChanged() = Unit
                override fun onNetworkLost() = Unit
            },
        )

        val receiversBefore = Shadows.shadowOf(app).registeredReceivers.size
        monitor.start(app)
        val receiversAfterStart = Shadows.shadowOf(app).registeredReceivers
        assertEquals(receiversBefore + 1, receiversAfterStart.size)

        val registered = receiversAfterStart.last()
        assertTrue(registered.intentFilter.hasAction(Intent.ACTION_SCREEN_ON))
        assertTrue(registered.intentFilter.hasAction(Intent.ACTION_SCREEN_OFF))

        monitor.setAppForeground(true)
        assertTrue(monitor.isEffectivelyForeground.value)
        events.clear()

        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        ShadowLooper.idleMainLooper()
        assertFalse("ACTION_SCREEN_OFF must transition monitor to background", monitor.isEffectivelyForeground.value)
        assertTrue(events.any { it.startsWith("policy:true:") })

        events.clear()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        ShadowLooper.idleMainLooper()
        assertTrue("ACTION_SCREEN_ON must restore foreground state", monitor.isEffectivelyForeground.value)
        assertTrue(events.contains("foreground_return"))

        monitor.stop(app)
        assertEquals(receiversBefore, Shadows.shadowOf(app).registeredReceivers.size)

        // Calling stop a second time is safe, and further screen broadcasts no longer reach the monitor.
        monitor.stop(app)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        ShadowLooper.idleMainLooper()
        assertTrue(monitor.isEffectivelyForeground.value)
    }

    /** Opened, but never started: no terminal is laid out. */
    private fun openMoshTab(): MoshSspTransport {
        runBlocking { AppRuntime.vault.unlock() }
        val profile = HostProfile(
            id = "mosh-1",
            name = "Mosh Server",
            hostname = "127.0.0.1",
            username = "akane",
            protocol = ConnectionProtocol.MOSH,
        )
        assertTrue(AppRuntime.sessions.openSession(app, profile) is OpenSessionResult.Opened)
        return checkNotNull(AppRuntime.sessions.activeSession?.moshTransport)
    }

    private class KeepAliveLink(@Volatile var keepAliveSeconds: Int) : SshLink {
        override val session: com.jcraft.jsch.Session get() = error("No real session")
        override val remoteAddress = "192.0.2.1"
        @Volatile override var isConnected = true
        override val lastReadAtNanos: Long get() = System.nanoTime()
        override val isAwaitingData = true

        override fun setKeepAliveSeconds(seconds: Int): Boolean {
            keepAliveSeconds = seconds
            return false
        }

        override fun setOnLost(listener: () -> Unit) = Unit

        override fun probe() = Unit

        override fun disconnect() {
            isConnected = false
        }

        override fun abort() = disconnect()
    }

    @Test
    fun screenOff_putsOpenMoshAndSshConnectionsIntoTheBackground_andScreenOnBack() {
        val links = mutableListOf<KeepAliveLink>()
        AppRuntime.replaceSshForTest(
            SshConnectionManager(
                SshDialer { profile, _, _, options, _ ->
                    KeepAliveLink(options.effectiveKeepAliveSeconds(profile.keepAliveSeconds)).also { links += it }
                },
            ),
        )
        AppRuntime.powerMonitor.setAppForeground(true)
        val mosh = openMoshTab()
        val profile = com.ivarna.akassh.core.ssh.host("web")
        runBlocking {
            AppRuntime.ssh.acquire(profile, FakeLookup(profile), FakeInteraction(), AppRuntime.connectOptions())
        }
        val ssh = links.single()
        assertEquals(MoshPowerState.FOREGROUND, mosh.powerStateForTest)
        assertEquals(45, ssh.keepAliveSeconds)

        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        ShadowLooper.idleMainLooper()
        assertEquals(MoshPowerState.BACKGROUND_ECO, mosh.powerStateForTest)
        assertEquals(0, ssh.keepAliveSeconds)

        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        ShadowLooper.idleMainLooper()
        assertEquals(MoshPowerState.FOREGROUND, mosh.powerStateForTest)
        assertEquals(45, ssh.keepAliveSeconds)
    }

    @Test
    fun anotherDefaultNetwork_movesOpenMoshSessionsToAFreshPort() {
        val mosh = openMoshTab()
        val rebind = MoshSspTransport::class.java.getDeclaredField("isRebindNeeded").apply { isAccessible = true }
        val connectivity = app.getSystemService(android.net.ConnectivityManager::class.java)
        val callback = Shadows.shadowOf(connectivity).networkCallbacks.single()

        callback.onAvailable(org.robolectric.shadows.ShadowNetwork.newInstance(1))
        assertFalse("the first network is only the baseline", rebind.getBoolean(mosh))

        callback.onAvailable(org.robolectric.shadows.ShadowNetwork.newInstance(2))
        assertTrue(rebind.getBoolean(mosh))
    }

    @Test
    fun wakeLockToggledInTheBackground_reachesOpenMoshSessions() {
        AppRuntime.powerMonitor.setAppForeground(true)
        val mosh = openMoshTab()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        ShadowLooper.idleMainLooper()
        assertEquals(MoshPowerState.BACKGROUND_ECO, mosh.powerStateForTest)

        TerminalWakeLock.acquire(app)
        awaitCondition { mosh.powerStateForTest == MoshPowerState.BACKGROUND_ALWAYS }

        TerminalWakeLock.release()
        awaitCondition { mosh.powerStateForTest == MoshPowerState.BACKGROUND_ECO }
    }

    @Test
    fun sessionRegistry_defaultForeground_failsClosedEvenWhenProcessLifecycleIsStarted() {
        // Bring ProcessLifecycleOwner to STARTED while AppRuntime is uninitialized, then restore it.
        val lifecycle = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle as androidx.lifecycle.LifecycleRegistry
        val previousState = lifecycle.currentState
        if (!previousState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_START)
        }
        val tempFile = java.io.File(app.cacheDir, "arch001-vault-${System.nanoTime()}.enc")
        try {
            AppRuntime.resetForTest()

            val plain = object : com.ivarna.akassh.core.vault.VaultCipher {
                override fun encrypt(plaintext: ByteArray) = plaintext
                override fun decrypt(ciphertext: ByteArray) = ciphertext
            }
            val vault = com.ivarna.akassh.core.vault.VaultRepository(
                tempFile,
                plain,
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            )
            val profile = com.ivarna.akassh.core.ssh.host("web")
            runBlocking {
                vault.unlock()
                vault.upsertHost(profile)
            }
            val noConnector = object : com.ivarna.akassh.core.ssh.SshConnector {
                override suspend fun acquire(
                    profile: HostProfile,
                    lookup: com.ivarna.akassh.core.vault.HostLookup,
                    interaction: com.ivarna.akassh.core.ssh.SshInteraction,
                    options: com.ivarna.akassh.core.ssh.SshConnectOptions,
                ): com.ivarna.akassh.core.ssh.SshSessionLease = error("Never started")

                override suspend fun execCommand(
                    profile: HostProfile,
                    lookup: com.ivarna.akassh.core.vault.HostLookup,
                    interaction: com.ivarna.akassh.core.ssh.SshInteraction,
                    command: String,
                    timeoutMs: Long,
                    options: com.ivarna.akassh.core.ssh.SshConnectOptions,
                ): com.ivarna.akassh.core.ssh.SshExecResult = error("Never started")
            }
            val copied = mutableListOf<String>()
            val registry = com.ivarna.akassh.core.terminal.SessionRegistry(
                vault = vault,
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                createSsh = { p, _ ->
                    com.ivarna.akassh.core.ssh.SshShellTransport(noConnector, p, vault, com.ivarna.akassh.core.ssh.FakeInteraction())
                },
                createMosh = { _, power ->
                    com.ivarna.akassh.core.mosh.MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power)
                },
                startTunnels = { _, _ -> },
                onCountChanged = {},
                copyText = { _, text -> copied += text },
            )
            val opened = registry.openSession(app, profile) as OpenSessionResult.Opened
            registry.attachHost(
                object : com.ivarna.akassh.core.terminal.TerminalHost {
                    override fun show(session: com.termux.terminal.TerminalSession) = Unit
                    override fun onScreenUpdated() = Unit
                },
            )
            registry.sessions.value.single { it.id == opened.sessionId }.session.onCopyTextToClipboard("leaked")
            assertEquals("Default SessionRegistry foreground predicate must fail closed", emptyList<String>(), copied)
        } finally {
            tempFile.delete()
            if (!previousState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_STOP)
            }
        }
    }

    @Test
    fun coveredByVaultLock_blocksAutoReconnectAndAutoStartTunnels_andResumesAfterAuthenticate() {
        com.ivarna.akassh.core.utils.BatteryPreferences.setBiometricLockEnabled(app, true)
        com.ivarna.akassh.core.utils.BatteryPreferences.setAutoReconnectForeground(app, true)
        try {
            runBlocking { AppRuntime.vault.unlock() }
            ShadowLooper.idleMainLooper()
            val profile = HostProfile(
                id = "sec004-host",
                name = "Sec004 Server",
                hostname = "127.0.0.1",
                port = 1,
                username = "akane",
                authMethod = com.ivarna.akassh.core.vault.AuthMethod.PASSWORD,
                password = "vault-password",
                startupCommand = "uname -a",
            )
            val opened = AppRuntime.sessions.openSession(app, profile) as OpenSessionResult.Opened
            val initialSession = AppRuntime.sessions.sessions.value.single { it.id == opened.sessionId }.session

            // Simulate a dropped SSH session (negative exit status -> auto-reconnectable).
            com.termux.terminal.TerminalSession::class.java
                .getDeclaredMethod("handleMessage", Int::class.java, Int::class.java, String::class.java)
                .apply { isAccessible = true }
                .invoke(initialSession, 4, -1, "")
            ShadowLooper.idleMainLooper()
            assertEquals(
                com.ivarna.akassh.core.terminal.SessionConnectionState.DISCONNECTED,
                AppRuntime.sessions.sessions.value.single { it.id == opened.sessionId }.connectionState,
            )

            // Active SFTP transfer keeps vault Unlocked behind VaultLockScreen (isUnlockDue == true).
            AppRuntime.beginSftpTransfer()
            AppRuntime.powerMonitor.setAppForeground(false)
            AppRuntime.vaultAutoLock.onBackground()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(35))
            AppRuntime.vaultAutoLock.onForeground()
            ShadowLooper.idleMainLooper()

            assertTrue("Vault stays unlocked while active SFTP transfer runs", AppRuntime.vault.state.value is VaultState.Unlocked)
            assertTrue("VaultLockScreen must cover the UI", AppRuntime.vaultAutoLock.isUnlockDue.value)

            // Bringing the app to foreground while covered MUST NOT auto-reconnect or start tunnels.
            AppRuntime.powerMonitor.setAppForeground(true)
            ShadowLooper.idleMainLooper()

            val whileCovered = AppRuntime.sessions.sessions.value.single { it.id == opened.sessionId }
            assertEquals(
                "Dropped session must not auto-reconnect while covered by VaultLockScreen",
                com.ivarna.akassh.core.terminal.SessionConnectionState.DISCONNECTED,
                whileCovered.connectionState,
            )
            assertEquals(0, whileCovered.autoReconnects)
            assertSame(initialSession, whileCovered.session)
            assertTrue(AppRuntime.tunnels.activeTunnels.value.isEmpty())

            // Dead-session probe callback while covered must also not reconnect.
            AppRuntime::class.java.getDeclaredMethod("onDeadSession").apply { isAccessible = true }.invoke(AppRuntime)
            ShadowLooper.idleMainLooper()
            assertEquals(0, AppRuntime.sessions.sessions.value.single { it.id == opened.sessionId }.autoReconnects)

            // Once the user authenticates and clears isUnlockDue, deferred foreground reconnect runs.
            AppRuntime.vaultAutoLock.onAuthenticated()
            awaitCondition {
                val afterAuth = AppRuntime.sessions.sessions.value.single { it.id == opened.sessionId }
                afterAuth.autoReconnects == 1 && afterAuth.session !== initialSession
            }

            AppRuntime.endSftpTransfer()
        } finally {
            com.ivarna.akassh.core.utils.BatteryPreferences.setBiometricLockEnabled(app, false)
        }
    }

    @Test
    fun sftpTransfer_preOnStartAfterSleepGrace_isRejectedWithoutStartingSessionOrDeferringAutoLock() {
        com.ivarna.akassh.core.utils.BatteryPreferences.setBiometricLockEnabled(app, true)
        try {
            runBlocking { AppRuntime.vault.unlock() }
            ShadowLooper.idleMainLooper()

            // Simulate SAF picker launch (onStop -> onBackground) followed by >= 30s sleep,
            // where onActivityResult runs before MainActivity.onStart() calls onForeground() (API 26-30).
            AppRuntime.vaultAutoLock.onBackground()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(35))

            var openSessionCalled = false
            val started = AppRuntime.sftpTransfers.downloadToStream(
                hostId = "web",
                hostTitle = "web",
                remotePath = "/remote/secret.txt",
                openSession = {
                    openSessionCalled = true
                    error("Must not dial SSH after auto-lock grace expired")
                },
                openOutput = { java.io.ByteArrayOutputStream() },
            )
            assertFalse("Transfer callback after grace expiry must be rejected before onStart", started)
            assertFalse("openSession must not run after grace expiry", openSessionCalled)
            assertEquals(0, AppRuntime.activeSftpTransferCount)

            // Subsequent onStart -> onForeground locks the vault immediately instead of deferring.
            AppRuntime.vaultAutoLock.onForeground()
            assertTrue(
                "Vault must lock on foreground return when grace expired",
                AppRuntime.vault.state.value is VaultState.Locked,
            )
        } finally {
            com.ivarna.akassh.core.utils.BatteryPreferences.setBiometricLockEnabled(app, false)
        }
    }

    @Test
    fun resetForTest_cleansUpTunnelsSftpTransfersVaultWakeLockAndServiceState() = runBlocking {
        AppRuntime.vault.unlock()
        assertTrue(AppRuntime.vault.state.value is VaultState.Unlocked)

        val tunnelReleased = java.util.concurrent.atomic.AtomicBoolean(false)
        val fakeConnector = object : com.ivarna.akassh.core.ssh.SshConnector {
            override suspend fun acquire(
                profile: HostProfile,
                lookup: com.ivarna.akassh.core.vault.HostLookup,
                interaction: com.ivarna.akassh.core.ssh.SshInteraction,
                options: com.ivarna.akassh.core.ssh.SshConnectOptions,
            ): com.ivarna.akassh.core.ssh.SshSessionLease = com.ivarna.akassh.core.ssh.FakeLease(profile)

            override suspend fun execCommand(
                profile: HostProfile,
                lookup: com.ivarna.akassh.core.vault.HostLookup,
                interaction: com.ivarna.akassh.core.ssh.SshInteraction,
                command: String,
                timeoutMs: Long,
                options: com.ivarna.akassh.core.ssh.SshConnectOptions,
            ): com.ivarna.akassh.core.ssh.SshExecResult = error("Unused")
        }
        val fakeForwarder = object : com.ivarna.akassh.core.tunnel.TunnelForwarder {
            override fun open(
                lease: com.ivarna.akassh.core.ssh.SshSessionLease,
                rule: com.ivarna.akassh.core.vault.PortForwardRule,
                options: com.ivarna.akassh.core.ssh.SshConnectOptions,
            ) = com.ivarna.akassh.core.tunnel.OpenForward(boundPort = rule.localPort) {
                tunnelReleased.set(true)
            }
        }
        AppRuntime.replaceTunnelsForTest { onCountChanged, onTunnelStarted ->
            com.ivarna.akassh.core.tunnel.TunnelManager(
                connector = fakeConnector,
                onActiveCountChanged = onCountChanged,
                forwarder = fakeForwarder,
                ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
                onTunnelStarted = onTunnelStarted,
            )
        }

        val profile = HostProfile(
            id = "reset-host",
            name = "Reset Host",
            hostname = "127.0.0.1",
            username = "akane",
        )
        val rule = com.ivarna.akassh.core.vault.PortForwardRule(
            id = "reset-rule",
            name = "Reset Rule",
            hostId = profile.id,
            direction = com.ivarna.akassh.core.vault.ForwardDirection.LOCAL,
            localPort = 18080,
            remoteHost = "127.0.0.1",
            remotePort = 80,
        )
        assertTrue(
            AppRuntime.tunnels.startTunnel(
                rule,
                profile,
                com.ivarna.akassh.core.ssh.FakeLookup(profile),
                com.ivarna.akassh.core.ssh.FakeInteraction(),
            ).isSuccess,
        )
        assertEquals(1, AppRuntime.tunnels.activeCount)

        val transferGate = kotlinx.coroutines.CompletableDeferred<com.ivarna.akassh.core.sftp.SftpSession>()
        val transferStarted = AppRuntime.sftpTransfers.downloadToStream(
            hostId = profile.id,
            hostTitle = profile.name,
            remotePath = "/remote/file.bin",
            openSession = { transferGate.await() },
            openOutput = { java.io.ByteArrayOutputStream() },
        )
        assertTrue("Expected SFTP transfer to start", transferStarted)
        assertNotNull(AppRuntime.sftpTransfers.transferState.value)

        val oldVault = AppRuntime.vault
        val oldSsh = AppRuntime.ssh
        val oldTunnels = AppRuntime.tunnels
        val oldTransfers = AppRuntime.sftpTransfers
        val sshCloseCountField = com.ivarna.akassh.core.ssh.SshConnectionManager::class.java
            .getDeclaredField("closeCount")
            .apply { isAccessible = true }
        val closeCountBefore = sshCloseCountField.getInt(oldSsh)

        com.ivarna.akassh.core.terminal.TerminalWakeLock.acquire(app)
        assertTrue(com.ivarna.akassh.core.terminal.TerminalWakeLock.held.value)

        AppRuntime.resetForTest()

        assertTrue("resetForTest must stop and release active tunnels", tunnelReleased.get())
        assertEquals("resetForTest must leave 0 active tunnels", 0, oldTunnels.activeCount)
        assertEquals("resetForTest must invoke ssh.closeAll()", closeCountBefore + 1, sshCloseCountField.getInt(oldSsh))
        assertTrue(
            "resetForTest must cancel in-flight SFTP transfer",
            oldTransfers.transferState.value == null || oldTransfers.transferState.value?.isCancelling == true,
        )
        assertTrue("resetForTest must lock the previous vault", oldVault.state.value is VaultState.Locked)
        assertFalse("resetForTest must release TerminalWakeLock", com.ivarna.akassh.core.terminal.TerminalWakeLock.held.value)
        assertEquals(0, AppRuntime.activeSftpTransferCount)
        assertNull(AppRuntime.sftpQuickHost.value)
    }

    @Test
    fun appRuntimeResetRule_resetsRuntimeEvenWhenStatementThrows() {
        runBlocking { AppRuntime.vault.unlock() }
        val oldVault = AppRuntime.vault
        AppRuntime.sftpQuickHost.value = HostProfile(
            id = "rule-host",
            name = "Rule Host",
            hostname = "127.0.0.1",
            username = "akane",
        )
        val rule = AppRuntimeResetRule()
        val failingStatement = object : org.junit.runners.model.Statement() {
            override fun evaluate() {
                throw IllegalStateException("simulated test failure")
            }
        }
        val caught = runCatching {
            rule.apply(
                failingStatement,
                org.junit.runner.Description.createTestDescription(javaClass, "simulated"),
            ).evaluate()
        }.exceptionOrNull()
        assertTrue(caught is IllegalStateException)
        assertTrue("AppRuntimeResetRule must lock vault on failure", oldVault.state.value is VaultState.Locked)
        assertNull("AppRuntimeResetRule must clear sftpQuickHost on failure", AppRuntime.sftpQuickHost.value)
    }

    @Test
    fun initialize_withDifferentApplicationInstance_resetsStaleRuntimeInsteadOfLeaking() {
        runBlocking { AppRuntime.vault.unlock() }
        val quickHost = HostProfile(
            id = "leak-host",
            name = "Leak Host",
            hostname = "127.0.0.1",
            username = "akane",
            password = "leaked-password",
        )
        AppRuntime.sftpQuickHost.value = quickHost
        val firstVault = AppRuntime.vault
        val firstSessions = AppRuntime.sessions

        val secondApp = object : Application() {
            init {
                attachBaseContext(app.baseContext)
            }

            override fun getApplicationContext(): android.content.Context = this
        }

        // Simulate a subsequent Robolectric test whose Application.onCreate() runs without a prior resetForTest().
        AppRuntime.initialize(secondApp, MainActivity::class.java)

        assertTrue("initialize with new Application must replace stale vault", AppRuntime.vault !== firstVault)
        assertTrue("initialize with new Application must replace stale sessions", AppRuntime.sessions !== firstSessions)
        assertNull("initialize with new Application must clear leaked sftpQuickHost", AppRuntime.sftpQuickHost.value)
        assertTrue("previous vault must be locked on re-initialization", firstVault.state.value is VaultState.Locked)
    }
}
