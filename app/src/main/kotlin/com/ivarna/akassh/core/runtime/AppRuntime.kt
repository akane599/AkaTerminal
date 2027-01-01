package com.ivarna.akassh.core.runtime

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.power.PowerAndNetworkMonitor
import com.ivarna.akassh.core.service.AppExit
import com.ivarna.akassh.core.service.ConnectionService
import com.ivarna.akassh.core.service.ConnectionServiceHost
import com.ivarna.akassh.core.sftp.SftpRepository
import com.ivarna.akassh.core.sftp.SftpTransferManager
import com.ivarna.akassh.core.ssh.CryptoBootstrap
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnectionManager
import com.ivarna.akassh.core.ssh.SshShellTransport
import com.ivarna.akassh.core.terminal.SessionRegistry
import com.ivarna.akassh.core.terminal.TerminalWakeLock
import com.ivarna.akassh.core.tunnel.TunnelManager
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.vault.AndroidKeystoreVaultCipher
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultAccessGate
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.VaultState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** The app's connections and what keeps them going, created once and shared by all screens and the service. */
object AppRuntime {

    lateinit var vault: VaultRepository
        private set
    lateinit var ssh: SshConnectionManager
        private set
    lateinit var interactionBridge: SshInteractionBridge
        private set
    lateinit var tunnels: TunnelManager
        private set
    lateinit var sftp: SftpRepository
        private set
    lateinit var sftpTransfers: SftpTransferManager
        private set
    lateinit var sessions: SessionRegistry
        private set
    lateinit var powerMonitor: PowerAndNetworkMonitor
        private set
    lateinit var vaultAutoLock: VaultAutoLock
        private set

    /** Quick-connect host currently open in SFTP; survives config changes and is scrubbed on exit/lock. */
    internal val sftpQuickHost = MutableStateFlow<HostProfile?>(null)

    private lateinit var appContext: Context
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Parent of the automatic tunnel starts, each of which goes through several rules. */
    private var tunnelStarts = SupervisorJob(scope.coroutineContext.job)
    @Volatile
    private var isInitialized = false

    @Volatile
    private var launchActivityClass: Class<out Activity>? = null

    /** Suppresses [ConnectionService] restarts while [AppExit] teardown is draining asynchronously. */
    @Volatile
    private var isExiting = false

    // A flow, so that the app lock can wait for the last one.
    private val activeSftpTransfers = MutableStateFlow(0)

    val activeSftpTransferCount: Int get() = activeSftpTransfers.value

    /**
     * Single policy seam answering whether the vault is unlocked, not covered by the lock screen,
     * and within the auto-lock grace window. Fails closed before initialization or after reset.
     */
    val vaultAccessGate: VaultAccessGate = VaultAccessGate {
        isInitialized &&
            this::vault.isInitialized &&
            this::vaultAutoLock.isInitialized &&
            vault.state.value is VaultState.Unlocked &&
            !vaultAutoLock.isLockedOrGraceExpired()
    }

    /** Called by the Application; later calls do nothing beyond recording [launchActivity] if provided. */
    @MainThread
    fun initialize(context: Context, launchActivity: Class<out Activity>? = null) {
        val targetApp = context.applicationContext
        if (isInitialized) {
            if (this::appContext.isInitialized && appContext !== targetApp) {
                resetForTest()
            } else {
                if (launchActivity != null) launchActivityClass = launchActivity
                return
            }
        }
        if (launchActivity != null) launchActivityClass = launchActivity
        isInitialized = true
        appContext = targetApp

        // Loading BouncyCastle would hold up the start. Whoever connects first waits for it.
        scope.launch { CryptoBootstrap.ensureInitialized() }

        vault = VaultRepository(
            vaultFile = File(appContext.filesDir, "vault/vault.enc"),
            cipher = AndroidKeystoreVaultCipher(),
        )
        ssh = SshConnectionManager(
            vault,
            onDeadSessionDetected = ::onDeadSession,
            // A tunnel's connection is its own: no terminal session ends with it.
            onConnectionLost = { tunnels.refreshLiveness() },
        )
        interactionBridge = SshInteractionBridge()
        tunnels = TunnelManager(
            connector = ssh,
            onActiveCountChanged = { syncService(appContext) },
            cleanupScope = scope,
            onTunnelStarted = ::onTunnelStarted,
        )
        sftp = SftpRepository(ssh, cleanupScope = scope)
        sftpTransfers = SftpTransferManager(
            scope = scope,
            beginTransfer = ::beginSftpTransfer,
            endTransfer = ::endSftpTransfer,
            isTransferAllowed = vaultAccessGate,
        )
        sessions = SessionRegistry(
            vault = vault,
            scope = scope,
            createSsh = { profile, onStateChanged ->
                SshShellTransport(ssh, profile, vault, interactionBridge, connectOptions(), onStateChanged)
            },
            createMosh = { profile, powerState ->
                MoshSspTransport(ssh, profile, vault, interactionBridge, connectOptions(), powerState)
            },
            startTunnels = { host, rules ->
                scope.launch(tunnelStarts) {
                    tunnels.startAutoTunnelsForHost(host, rules, vault, interactionBridge, connectOptions())
                }
            },
            onCountChanged = ::syncService,
            // What ended the session may have ended the tunnels to the same host too.
            onDisconnected = { tunnels.refreshLiveness() },
            vaultAccessGate = vaultAccessGate,
            isAppForeground = ::isAppEffectivelyForeground,
            onSessionStarted = ::clearExiting,
        )
        vaultAutoLock = VaultAutoLock(
            scope = scope + Dispatchers.Main,
            activeTransfers = activeSftpTransfers,
            lockVault = {
                sftpTransfers.cancelPendingOverwrite()
                sftpQuickHost.value = null
                vault.lock()
                sessions.onVaultLocked()
            },
            isLockEnabled = { BatteryPreferences.isBiometricLockEnabled(appContext) },
        )
        powerMonitor = PowerAndNetworkMonitor(appContext, { TerminalWakeLock.held.value }, PowerListener)
        ConnectionService.registerHost(
            object : ConnectionServiceHost {
                override fun liveSessionCount(): Int = if (isExiting) 0 else sessions.liveSessionCount
                override fun liveTunnelCount(): Int = if (isExiting) 0 else tunnels.activeCount
                override fun liveTransferCount(): Int = if (isExiting) 0 else activeSftpTransferCount
                override fun isWakeLockHeld(): Boolean = TerminalWakeLock.held.value
                override fun toggleWakeLock(context: Context) = TerminalWakeLock.toggle(context)
                override fun releaseWakeLock() = TerminalWakeLock.release()
                override fun createLaunchIntent(context: Context): Intent? =
                    launchActivityClass?.let { Intent(context, it) }
            },
        )
        AppExit.registerRuntimeHandler(
            object : AppExit.RuntimeHandler {
                override fun beginExit() = this@AppRuntime.beginExit()
                override fun releaseWakeLock() = TerminalWakeLock.release()
                override fun stopTunnels() = stopAllTunnels()
                override fun closeSessions(app: Context) = sessions.closeAll(app, notify = false)
                override fun closeConnections() {
                    sftpTransfers.cancelAll()
                    ssh.closeAll()
                }
                override fun lockVault() {
                    sftpTransfers.cancelPendingOverwrite()
                    sftpQuickHost.value = null
                    vault.lock()
                }
            },
        )
        powerMonitor.start(appContext)
        scope.launch(Dispatchers.Main) {
            // The first value is the one that start() has just applied, or a newer one.
            TerminalWakeLock.held.collect { powerMonitor.reapplyPreferences() }
        }
        scope.launch {
            vaultAutoLock.isUnlockDue.collect { unlockDue ->
                if (unlockDue) sftpTransfers.cancelPendingOverwrite()
            }
        }
        scope.launch {
            vault.state.collect { state ->
                if (state !is VaultState.Unlocked) {
                    sftpTransfers.cancelPendingOverwrite()
                    sftpQuickHost.value = null
                }
            }
        }
        scope.launch(Dispatchers.Main) {
            combine(vault.state, vaultAutoLock.isUnlockDue) { state, unlockDue ->
                state is VaultState.Unlocked && !unlockDue
            }.distinctUntilChanged().filter { it }.collect {
                // With the app lock on, the return to the foreground came while the vault was locked or covered.
                if (powerMonitor.isEffectivelyForeground.value && vaultAccessGate.isVaultAccessible()) {
                    sessions.onForegroundReturn(appContext)
                }
            }
        }
    }

    /** Tears down singleton state so Robolectric tests run in isolation. */
    @MainThread
    internal fun resetForTest() {
        synchronized(this) {
            isExiting = true
        }
        if (isInitialized) {
            powerMonitor.stop(appContext)
            sftpTransfers.cancelAll()
            sessions.closeAll(appContext, notify = false)
            tunnelStarts.cancel()
            runCatching {
                runBlocking { withTimeoutOrNull(2_000L) { tunnels.stopAll() } }
            }
            ssh.closeAll()
            vault.lock()
            scope.cancel()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            tunnelStarts = SupervisorJob(scope.coroutineContext.job)
        }
        AppExit.resetRuntimeHandlerForTest()
        ConnectionService.resetHostForTest()
        TerminalWakeLock.release()
        TerminalWakeLock.resetForTest()
        sftpQuickHost.value = null
        activeSftpTransfers.value = 0
        launchActivityClass = null
        synchronized(this) {
            isExiting = false
        }
        isInitialized = false
    }

    /** The current battery policy, for everything that opens a connection. */
    fun connectOptions(): SshConnectOptions = SshConnectOptions(
        foregroundKeepAliveSeconds = BatteryPreferences.getSshKeepAliveSeconds(appContext),
        backgroundKeepAliveSeconds = BatteryPreferences.getSshBackgroundKeepAliveSeconds(appContext),
        isInBackground = !powerMonitor.isEffectivelyForeground.value,
    )

    /** Returns at once. Unlike [TunnelManager.stopAll], also ends automatic starts that have rules left. */
    fun stopAllTunnels() {
        tunnelStarts.cancelChildren()
        scope.launch { tunnels.stopAll() }
    }

    /**
     * Keeps the process going until [endSftpTransfer], also without a session or tunnel. Every call needs
     * exactly one of those.
     */
    @VisibleForTesting
    internal fun beginSftpTransfer() {
        synchronized(this) {
            isExiting = false
            activeSftpTransfers.update { it + 1 }
            syncService(appContext)
        }
    }

    @VisibleForTesting
    internal fun endSftpTransfer() {
        synchronized(this) {
            activeSftpTransfers.update { (it - 1).coerceAtLeast(0) }
            syncService(appContext)
        }
    }

    @VisibleForTesting
    internal fun replaceTunnelsForTest(
        create: (onActiveCountChanged: (Int) -> Unit, onTunnelStarted: () -> Unit) -> TunnelManager,
    ) {
        tunnels = create({ syncService(appContext) }, ::onTunnelStarted)
    }

    @VisibleForTesting
    internal fun replaceSshForTest(manager: SshConnectionManager) {
        ssh = manager
    }

    @Synchronized
    private fun beginExit() {
        isExiting = true
    }

    @Synchronized
    private fun clearExiting() {
        isExiting = false
    }

    @Synchronized
    private fun onTunnelStarted() {
        val wasExiting = isExiting
        isExiting = false
        if (wasExiting) syncService(appContext)
    }

    /** Fail-closed foreground check combining ProcessLifecycleOwner, vault access gate, and power monitor. */
    private fun isAppEffectivelyForeground(): Boolean {
        val started = runCatching {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }.getOrDefault(false)
        if (!started) return false
        if (!vaultAccessGate.isVaultAccessible()) return false
        return isInitialized && this::powerMonitor.isInitialized && powerMonitor.isEffectivelyForeground.value
    }

    /** Called in the background, right after a connection was found dead and cut off. */
    private fun onDeadSession() {
        tunnels.refreshLiveness()
        scope.launch(Dispatchers.Main) {
            if (powerMonitor.isEffectivelyForeground.value && vaultAccessGate.isVaultAccessible()) {
                sessions.onForegroundReturn(appContext)
            }
        }
    }

    /** Locked, so that the last call is the one with the latest counts, from whatever thread. */
    @Synchronized
    private fun syncService(context: Context) {
        if (isExiting) return
        ConnectionService.sync(context, sessions.liveSessionCount, tunnels.activeCount, activeSftpTransferCount)
    }

    private object PowerListener : PowerAndNetworkMonitor.Listener {

        override fun onPolicyChanged(isInBackground: Boolean, moshPowerState: MoshPowerState) {
            ssh.updateKeepAliveForAll(
                isInBackground,
                BatteryPreferences.getSshKeepAliveSeconds(appContext),
                BatteryPreferences.getSshBackgroundKeepAliveSeconds(appContext),
            )
            sessions.applyMoshPowerState(moshPowerState)
        }

        override fun onForegroundReturn() {
            tunnels.refreshLiveness()
            if (vaultAccessGate.isVaultAccessible()) {
                sessions.onForegroundReturn(appContext)
            }
            // The system may have refused to start the service from the background.
            syncService(appContext)
        }

        override fun onNetworkChanged() {
            sessions.onNetworkChanged()
            tunnels.refreshLiveness()
        }

        override fun onNetworkLost() = tunnels.refreshLiveness()
    }
}
