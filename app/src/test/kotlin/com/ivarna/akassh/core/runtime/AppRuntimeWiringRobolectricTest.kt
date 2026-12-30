package com.ivarna.akassh.core.runtime

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.MainActivity
import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.power.PowerAndNetworkMonitor
import com.ivarna.akassh.core.service.AppExit
import com.ivarna.akassh.core.terminal.OpenSessionResult
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        AppRuntime.resetForTest()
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

    @Test
    fun sessionRegistry_defaultForeground_failsClosedEvenWhenProcessLifecycleIsStarted() {
        // Bring ProcessLifecycleOwner to STARTED while AppRuntime is uninitialized.
        val lifecycle = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle as androidx.lifecycle.LifecycleRegistry
        lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_START)
        AppRuntime.resetForTest()

        val tempFile = java.io.File(app.cacheDir, "arch001-vault-${System.nanoTime()}.enc")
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
        tempFile.delete()
    }
}
