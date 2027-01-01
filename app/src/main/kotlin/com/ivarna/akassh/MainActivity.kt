package com.ivarna.akassh

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Dns
import androidx.compose.material.icons.sharp.Key
import androidx.compose.material.icons.sharp.Settings
import androidx.compose.material.icons.sharp.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.service.AppExit
import com.ivarna.akassh.core.service.ConnectionService
import com.ivarna.akassh.core.service.LaunchTargets
import com.ivarna.akassh.core.terminal.OpenSessionResult
import com.ivarna.akassh.core.terminal.TerminalWakeLock
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.VaultData
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.VaultState
import com.ivarna.akassh.ui.components.SshPromptHost
import com.ivarna.akassh.ui.screens.HostsScreen
import com.ivarna.akassh.ui.screens.KeysScreen
import com.ivarna.akassh.ui.screens.KnownHostsScreen
import com.ivarna.akassh.ui.screens.SettingsScreen
import com.ivarna.akassh.ui.screens.SftpOverwriteDialog
import com.ivarna.akassh.ui.screens.SftpScreen
import com.ivarna.akassh.ui.screens.TerminalScreen
import com.ivarna.akassh.ui.screens.TerminalSettingsScreen
import com.ivarna.akassh.ui.screens.TunnelsScreen
import com.ivarna.akassh.ui.screens.VaultLockScreen
import com.ivarna.akassh.ui.screens.authenticateWithDeviceCredential
import com.ivarna.akassh.ui.theme.AkaSshTheme
import com.ivarna.akassh.ui.theme.AkaTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal enum class AppScreen {
    HOSTS,
    TUNNELS,
    KEYS,
    SETTINGS,
    TERMINAL,
    SFTP,
    SETTINGS_TERMINAL,
    SETTINGS_KNOWN_HOSTS,
}

private enum class PrimaryTab(val screen: AppScreen, val label: String, val icon: ImageVector) {
    HOSTS(AppScreen.HOSTS, "Hosts", Icons.Sharp.Dns),
    TUNNELS(AppScreen.TUNNELS, "Tunnels", Icons.Sharp.SwapHoriz),
    KEYS(AppScreen.KEYS, "Keys", Icons.Sharp.Key),
    SETTINGS(AppScreen.SETTINGS, "Settings", Icons.Sharp.Settings),
}

class MainActivity : FragmentActivity() {

    internal val externalNavigation = MutableStateFlow<AppScreen?>(null)
    private var biometricPromptInFlight = false
    private val unlockErrorFlow = MutableStateFlow<String?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* FGS still runs; notification visibility improves when granted. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppRuntime.initialize(this, MainActivity::class.java)
        updateSecureFlag()
        lifecycleScope.launch {
            AppExit.finishRequests.collect { finishAndRemoveTask() }
        }
        lifecycleScope.launch {
            AppRuntime.vault.state.collect { state ->
                clearSftpQuickHostIfLocked(state, AppRuntime.sftpQuickHost)
            }
        }
        requestNotificationPermissionIfNeeded()
        if (savedInstanceState == null) {
            routeLaunchIntent(intent)
        }
        setContent {
            AkaSshTheme {
                AkaSshRoot(
                    activity = this,
                    externalNavigation = externalNavigation,
                    sftpQuickHost = AppRuntime.sftpQuickHost,
                    unlockErrorFlow = unlockErrorFlow,
                    onRequestUnlock = { triggerUnlock(auto = false) },
                    onAppLockChanged = ::updateSecureFlag,
                    onAuthenticateDisableAppLock = { onSuccess, onError ->
                        authenticateWithDeviceCredential(
                            activity = this,
                            title = "Disable app lock",
                            subtitle = "Confirm your identity to turn off lock and screenshot protection",
                            onSuccess = {
                                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                                    !AppRuntime.vaultAccessGate.isVaultAccessible()
                                ) {
                                    onError("")
                                    return@authenticateWithDeviceCredential
                                }
                                onSuccess()
                            },
                            onError = onError,
                        )
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val vault = AppRuntime.vault
        // Re-locks only after a grace period so Android file pickers (SAF) don't wipe the active screen.
        AppRuntime.vaultAutoLock.onForeground()
        if (!BatteryPreferences.isBiometricLockEnabled(this)) {
            if (vault.state.value !is VaultState.Unlocked) {
                lifecycleScope.launch { vault.unlock() }
            }
            return
        }
        triggerUnlock(auto = true)
    }

    override fun onResume() {
        super.onResume()
        updateSecureFlag()
    }

    override fun onStop() {
        if (BatteryPreferences.isBiometricLockEnabled(this) && !isChangingConfigurations) {
            AppRuntime.vaultAutoLock.onBackground()
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeLaunchIntent(intent)
    }

    /** With the app lock on, keeps the terminal out of the recent apps, and with that out of screenshots. */
    private fun updateSecureFlag() {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        if (BatteryPreferences.isBiometricLockEnabled(this)) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun routeLaunchIntent(intent: Intent?) {
        val target = try {
            intent?.getStringExtra(LaunchTargets.EXTRA_TARGET_PAGE)
        } catch (_: RuntimeException) {
            null
        }
        val page = LaunchTargets.pageFor(target)
        externalNavigation.value = when (page) {
            LaunchTargets.Page.TERMINAL -> AppScreen.TERMINAL
            LaunchTargets.Page.HOSTS -> AppScreen.HOSTS
            LaunchTargets.Page.TUNNELS -> AppScreen.TUNNELS
            LaunchTargets.Page.NONE -> null
        }
    }

    private fun triggerUnlock(auto: Boolean) {
        val vault = AppRuntime.vault
        val autoLock = AppRuntime.vaultAutoLock
        if (vault.state.value is VaultState.Unlocked && !autoLock.isUnlockDue.value) return
        if (!BatteryPreferences.isBiometricLockEnabled(this)) {
            unlockErrorFlow.value = null
            lifecycleScope.launch { vault.unlock() }
            return
        }
        if (biometricPromptInFlight) return
        if (auto && unlockErrorFlow.value != null) return
        biometricPromptInFlight = true
        unlockErrorFlow.value = null
        authenticateWithDeviceCredential(
            activity = this,
            onSuccess = {
                biometricPromptInFlight = false
                unlockErrorFlow.value = null
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    return@authenticateWithDeviceCredential
                }
                autoLock.onAuthenticated()
                lifecycleScope.launch { vault.unlock() }
            },
            onError = { message ->
                biometricPromptInFlight = false
                unlockErrorFlow.value = message
            },
        )
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

@Composable
private fun AkaSshRoot(
    activity: FragmentActivity,
    externalNavigation: MutableStateFlow<AppScreen?>,
    sftpQuickHost: MutableStateFlow<HostProfile?>,
    unlockErrorFlow: MutableStateFlow<String?>,
    onRequestUnlock: () -> Unit,
    onAppLockChanged: () -> Unit,
    onAuthenticateDisableAppLock: (onSuccess: () -> Unit, onError: (String) -> Unit) -> Unit,
) {
    val vault = AppRuntime.vault
    val sessions = AppRuntime.sessions
    val tunnels = AppRuntime.tunnels
    val sftp = AppRuntime.sftp
    val sftpTransfers = AppRuntime.sftpTransfers
    val interactionBridge = AppRuntime.interactionBridge

    val vaultState by vault.state.collectAsState()
    val isUnlockDue by AppRuntime.vaultAutoLock.isUnlockDue.collectAsState()
    val unlockError by unlockErrorFlow.collectAsState()
    val pendingPrompt by interactionBridge.pendingPrompt.collectAsState()
    val pendingOverwrite by sftpTransfers.overwritePrompt.collectAsState()
    val activeSessionCount by remember(sessions) {
        sessions.sessions.map { it.size }.distinctUntilChanged()
    }.collectAsState(initial = sessions.sessionCount)
    val activeTunnels by tunnels.activeTunnels.collectAsState()
    val wakeLockHeld by TerminalWakeLock.held.collectAsState()
    val externalScreen by externalNavigation.collectAsState()
    val currentSftpQuickHost by sftpQuickHost.collectAsState()
    val scope = rememberCoroutineScope()

    var currentScreen by rememberSaveable {
        mutableStateOf(if (sessions.sessionCount > 0) AppScreen.TERMINAL else AppScreen.HOSTS)
    }
    var sftpHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var sftpReturnScreen by rememberSaveable { mutableStateOf(AppScreen.HOSTS) }

    // Open forms and the like come back after a lock, without the secrets, which are never saveable.
    val unlockedUi = rememberSaveableStateHolder()

    val isCovered = isUnlockDue && vaultState is VaultState.Unlocked

    LaunchedEffect(currentScreen, vaultState is VaultState.Unlocked) {
        if (!shouldRetainSftpHost(currentScreen, vaultState is VaultState.Unlocked)) {
            sftpQuickHost.value = null
        }
        // Only an id, so the SFTP screen of a saved host comes back after a lock.
        if (currentScreen != AppScreen.SFTP) sftpHostId = null
    }

    LaunchedEffect(externalScreen, isCovered, vaultState) {
        val target = externalScreen ?: return@LaunchedEffect
        when (
            decideExternalNavigation(
                currentScreen = currentScreen,
                target = target,
                isVaultUnlocked = vaultState is VaultState.Unlocked,
                isCovered = isCovered,
                activeSftpTransferCount = AppRuntime.activeSftpTransferCount,
            )
        ) {
            ExternalNavDecision.NAVIGATE -> {
                currentScreen = target
                externalNavigation.value = null
            }
            ExternalNavDecision.DROP -> externalNavigation.value = null
            ExternalNavDecision.DEFER -> Unit
        }
    }

    fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    /** Null once the terminal shows, or else what stands in the way. */
    fun openSession(profile: HostProfile): String? = when (sessions.openSession(activity, profile)) {
        is OpenSessionResult.Opened -> {
            currentScreen = AppScreen.TERMINAL
            null
        }
        OpenSessionResult.MaxTabs -> "Tab limit reached (${com.ivarna.akassh.core.terminal.SessionRegistry.MAX_TABS})"
        OpenSessionResult.VaultLocked -> "Unlock the vault first"
    }

    fun openSessionAndGo(profile: HostProfile) {
        openSession(profile)?.let { toast(it) }
    }

    fun openSftpFor(host: HostProfile, returnTo: AppScreen) {
        sftpHostId = host.id
        sftpQuickHost.value = host
        sftpReturnScreen = returnTo
        currentScreen = AppScreen.SFTP
    }

    fun closeSftp() {
        sftpQuickHost.value = null
        sftpHostId = null
        currentScreen = sftpReturnScreen
    }

    when {
        isCovered -> {
            // Active SFTP transfers run in AppRuntime.sftpTransfers and survive unmounting the UI.
            BackHandler { activity.moveTaskToBack(true) }
            VaultLockScreen(
                errorMessage = unlockError,
                onUnlockRequested = onRequestUnlock,
            )
        }

        vaultState is VaultState.Locked -> {
            VaultLockScreen(
                errorMessage = unlockError,
                onUnlockRequested = onRequestUnlock,
            )
        }

        vaultState is VaultState.Error -> {
            VaultLockScreen(
                errorMessage = unlockError ?: (vaultState as VaultState.Error).message,
                onUnlockRequested = onRequestUnlock,
            )
        }

        vaultState is VaultState.Unlocked -> unlockedUi.SaveableStateProvider("unlocked") {
            val data: VaultData = (vaultState as VaultState.Unlocked).data
            val isPrimaryTab = PrimaryTab.entries.any { it.screen == currentScreen }

            BackHandler(enabled = currentScreen != AppScreen.HOSTS && currentScreen != AppScreen.SFTP) {
                currentScreen = when (currentScreen) {
                    AppScreen.SETTINGS_TERMINAL, AppScreen.SETTINGS_KNOWN_HOSTS -> AppScreen.SETTINGS
                    AppScreen.TERMINAL, AppScreen.TUNNELS, AppScreen.KEYS, AppScreen.SETTINGS -> AppScreen.HOSTS
                    AppScreen.SFTP -> sftpReturnScreen
                    AppScreen.HOSTS -> AppScreen.HOSTS
                }
            }

            if (isPrimaryTab) {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    bottomBar = {
                        AkaBottomNavBar(
                            current = currentScreen,
                            activeTunnelCount = activeTunnels.count {
                                it.status == com.ivarna.akassh.core.tunnel.TunnelStatus.ACTIVE
                            },
                            onSelect = { currentScreen = it },
                        )
                    },
                ) { innerPadding ->
                    val tabModifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                    when (currentScreen) {
                        AppScreen.HOSTS -> HostsScreen(
                            hosts = data.hosts,
                            keys = data.keys,
                            tunnels = data.tunnels,
                            activeSessionCount = activeSessionCount,
                            onConnectHost = { host -> openSessionAndGo(host) },
                            onQuickConnect = { quick -> openSession(quick)?.let { throw IllegalStateException(it) } },
                            onOpenSftp = { host -> openSftpFor(host, AppScreen.HOSTS) },
                            onOpenActiveTerminal = { currentScreen = AppScreen.TERMINAL },
                            onSaveHost = { host -> vault.upsertHost(host) },
                            onSaveAndConnect = { host ->
                                // Saved first: the session looks the host up in the vault.
                                vault.upsertHost(host)
                                openSessionAndGo(host)
                            },
                            onDeleteHost = { hostId ->
                                scope.launchVaultMutation(
                                    fallbackError = "Couldn't delete host",
                                    onError = { toast(it) },
                                ) {
                                    deleteHostAndStopTunnels(vault, hostId) { tunnels.stopTunnelsForHost(it) }
                                }
                            },
                            onImportConfig = { importedHosts, importedTunnels ->
                                vault.importHostsAndTunnels(importedHosts, importedTunnels)
                                toast("Imported ${importedHosts.size} host(s)")
                            },
                            modifier = tabModifier,
                        )

                        AppScreen.TUNNELS -> TunnelsScreen(
                            rules = data.tunnels,
                            hosts = data.hosts,
                            activeTunnels = activeTunnels,
                            onStartTunnel = { rule, host ->
                                scope.launch {
                                    tunnels.startTunnel(
                                        rule = rule,
                                        host = host,
                                        lookup = vault,
                                        interaction = interactionBridge,
                                        options = AppRuntime.connectOptions(),
                                    )
                                }
                            },
                            onStopTunnel = { ruleId ->
                                scope.launch { tunnels.stopTunnel(ruleId) }
                            },
                            onStopAll = { AppRuntime.stopAllTunnels() },
                            onSaveRule = { rule -> vault.upsertTunnel(rule) },
                            onDeleteRule = { ruleId ->
                                scope.launchVaultMutation(
                                    fallbackError = "Couldn't delete tunnel",
                                    onError = { toast(it) },
                                ) {
                                    deleteTunnelAndStop(vault, ruleId) { tunnels.stopTunnel(it) }
                                }
                            },
                            modifier = tabModifier,
                        )

                        AppScreen.KEYS -> KeysScreen(
                            keys = data.keys,
                            onUpsertKey = { record -> vault.upsertKey(record) },
                            onDeleteKey = { keyId ->
                                scope.launchVaultMutation(
                                    fallbackError = "Couldn't delete key",
                                    onError = { toast(it) },
                                ) {
                                    vault.deleteKey(keyId)
                                }
                            },
                            modifier = tabModifier,
                        )

                        AppScreen.SETTINGS -> SettingsScreen(
                            knownHostCount = data.knownHosts.size,
                            onOpenTerminalSettings = { currentScreen = AppScreen.SETTINGS_TERMINAL },
                            onOpenKnownHosts = { currentScreen = AppScreen.SETTINGS_KNOWN_HOSTS },
                            onBatteryPolicyChanged = { AppRuntime.powerMonitor.reapplyPreferences() },
                            onAppLockChanged = onAppLockChanged,
                            onAuthenticateDisableAppLock = onAuthenticateDisableAppLock,
                            onBack = null,
                            modifier = tabModifier,
                        )

                        else -> Unit
                    }
                }
            } else {
                when (currentScreen) {
                    AppScreen.TERMINAL -> TerminalScreen(
                        sessionRegistry = sessions,
                        wakeLockHeld = wakeLockHeld,
                        onToggleWakeLock = { ConnectionService.toggleWakeLock(activity) },
                        onOpenHosts = { currentScreen = AppScreen.HOSTS },
                        onOpenSftp = { host -> openSftpFor(host, AppScreen.TERMINAL) },
                        onOpenTunnels = { currentScreen = AppScreen.TUNNELS },
                        onOpenKeys = { currentScreen = AppScreen.KEYS },
                        onOpenSettings = { currentScreen = AppScreen.SETTINGS },
                    )

                    AppScreen.SFTP -> {
                        val resolvedHost = sftpHostId?.let { id -> data.hosts.firstOrNull { it.id == id } }
                            ?: currentSftpQuickHost
                        if (resolvedHost == null) {
                            LaunchedEffect(Unit) { closeSftp() }
                        } else {
                            SftpScreen(
                                host = resolvedHost,
                                sftpRepository = sftp,
                                hostLookup = vault,
                                interaction = interactionBridge,
                                connectOptions = AppRuntime::connectOptions,
                                transferManager = sftpTransfers,
                                onBack = { closeSftp() },
                                vaultAccessGate = AppRuntime.vaultAccessGate,
                                isCovered = isCovered,
                            )
                        }
                    }

                    AppScreen.SETTINGS_TERMINAL -> TerminalSettingsScreen(
                        onBack = { currentScreen = AppScreen.SETTINGS },
                        vaultAccessGate = AppRuntime.vaultAccessGate,
                    )

                    AppScreen.SETTINGS_KNOWN_HOSTS -> KnownHostsScreen(
                        entries = data.knownHosts,
                        onRemove = { hostKeyId, algorithm ->
                            scope.launchVaultMutation(
                                fallbackError = "Couldn't remove host key",
                                onError = { toast(it) },
                            ) {
                                vault.remove(hostKeyId, algorithm)
                            }
                        },
                        onClearAll = {
                            scope.launch {
                                clearAllKnownHosts(vault) { toast(it) }
                            }
                        },
                        onBack = { currentScreen = AppScreen.SETTINGS },
                    )

                    else -> Unit
                }
            }

            // Global TOFU / MITM / Password / Passphrase / 2FA prompt host above every screen. Not while
            // locked or covered: whoever holds the phone could trust a host key.
            SshPromptHost(prompt = pendingPrompt)
            // Global SFTP overwrite confirmation above every screen so navigating away from SftpScreen
            // while preparing never orphans the prompt or obscures which host it targets.
            pendingOverwrite?.let { prompt ->
                SftpOverwriteDialog(
                    prompt = prompt,
                    onReplace = { sftpTransfers.respondToOverwrite(replace = true) },
                    onSkip = { sftpTransfers.respondToOverwrite(replace = false) },
                    onCancel = { sftpTransfers.cancelTransfer() },
                )
            }
        }
    }
}

@Composable
private fun AkaBottomNavBar(
    current: AppScreen,
    activeTunnelCount: Int,
    onSelect: (AppScreen) -> Unit,
) {
    val inks = AkaTheme.inks
    NavigationBar(
        containerColor = inks.chrome,
        contentColor = inks.onChrome,
        tonalElevation = 0.dp,
    ) {
        PrimaryTab.entries.forEach { tab ->
            val selected = current == tab.screen
            val label = if (tab == PrimaryTab.TUNNELS && activeTunnelCount > 0) {
                "${tab.label} ($activeTunnelCount)"
            } else {
                tab.label
            }
            NavigationBarItem(
                selected = selected,
                onClick = { onSelect(tab.screen) },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = { Text(label, maxLines = 1) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = inks.onPrimaryFill,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    indicatorColor = inks.primaryFill,
                    unselectedIconColor = inks.onChromeMuted,
                    unselectedTextColor = inks.onChromeMuted,
                ),
            )
        }
    }
}

internal enum class ExternalNavDecision {
    NAVIGATE,
    DEFER,
    DROP,
}

internal fun decideExternalNavigation(
    currentScreen: AppScreen,
    target: AppScreen,
    isVaultUnlocked: Boolean,
    isCovered: Boolean,
    activeSftpTransferCount: Int,
): ExternalNavDecision = when {
    currentScreen == AppScreen.SFTP && target != AppScreen.SFTP && activeSftpTransferCount > 0 ->
        ExternalNavDecision.DROP
    isCovered || !isVaultUnlocked -> ExternalNavDecision.DEFER
    else -> ExternalNavDecision.NAVIGATE
}

internal fun shouldRetainSftpHost(currentScreen: AppScreen, isVaultUnlocked: Boolean): Boolean =
    currentScreen == AppScreen.SFTP && isVaultUnlocked

internal fun clearSftpQuickHostIfLocked(
    vaultState: VaultState,
    quickHost: MutableStateFlow<HostProfile?>,
) {
    if (vaultState !is VaultState.Unlocked) {
        quickHost.value = null
    }
}

internal suspend inline fun runVaultMutation(
    fallbackError: String,
    crossinline onError: (String) -> Unit,
    crossinline block: suspend () -> Unit,
) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e.message?.takeIf { it.isNotBlank() } ?: fallbackError)
    }
}

internal inline fun CoroutineScope.launchVaultMutation(
    fallbackError: String,
    crossinline onError: (String) -> Unit,
    crossinline block: suspend () -> Unit,
): Job = launch {
    runVaultMutation(fallbackError, onError, block)
}

internal suspend fun deleteHostAndStopTunnels(
    vault: VaultRepository,
    hostId: String,
    stopTunnelsForHost: suspend (String) -> Unit,
) {
    vault.deleteHost(hostId)
    stopTunnelsForHost(hostId)
}

internal suspend fun deleteTunnelAndStop(
    vault: VaultRepository,
    ruleId: String,
    stopTunnel: suspend (String) -> Unit,
) {
    vault.deleteTunnel(ruleId)
    stopTunnel(ruleId)
}

internal suspend fun clearAllKnownHosts(
    vault: VaultRepository,
    onError: (String) -> Unit,
) = runVaultMutation("Couldn't clear known hosts", onError) {
    vault.clearKnownHosts()
}
