package com.ivarna.akassh.ui

import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.hardware.biometrics.BiometricManager as FrameworkBiometricManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.biometric.BiometricManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.MainActivity
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.runtime.PendingSshPrompt
import com.ivarna.akassh.core.sftp.SftpAttributes
import com.ivarna.akassh.core.sftp.SftpChannelApi
import com.ivarna.akassh.core.sftp.SftpItem
import com.ivarna.akassh.core.sftp.SftpRepository
import com.ivarna.akassh.core.sftp.SftpSession
import com.ivarna.akassh.core.sftp.SftpTransferManager
import com.ivarna.akassh.core.sftp.SftpUploadSource
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLease
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.HostKeyPrompt
import com.ivarna.akassh.core.ssh.KeyboardInteractiveField
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.terminal.SessionRegistry
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.SoftwareAesGcmVaultCipher
import com.ivarna.akassh.core.vault.VaultAccessGate
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.VaultState
import com.ivarna.akassh.ui.components.SshPromptHost
import com.ivarna.akassh.ui.screens.ConfirmOpenLinkDialog
import com.ivarna.akassh.ui.screens.HostEditorDialog
import com.ivarna.akassh.ui.screens.KeysScreen
import com.ivarna.akassh.ui.screens.SettingsScreen
import com.ivarna.akassh.ui.screens.SftpScreen
import com.ivarna.akassh.ui.screens.TerminalLinksDialog
import com.ivarna.akassh.ui.screens.vaultAuthenticators
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import com.ivarna.akassh.ui.theme.AkaSshTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rendered Jetpack Compose + Robolectric integration tests covering AkaSSH's five security-critical
 * UI boundaries (TEST-004):
 * 1. Lock/cover suppression of [SshPromptHost] and [com.ivarna.akassh.ui.screens.SftpOverwriteDialog]
 *    in [MainActivity], plus [SshPromptHost] safe-default interactions.
 * 2. [SftpScreen] SAF picker callbacks blocked when locked/covered/grace-expired and menu/dialog
 *    suppression when covered.
 * 3. [SettingsScreen] biometric/device lock disable requiring re-authentication or fallback confirm
 *    before persisting `false`.
 * 4. [TerminalLinksDialog] routing taps through [ConfirmOpenLinkDialog] before launching an external
 *    intent.
 * 5. [KeysScreen] and [HostEditorDialog] keeping private keys, passphrases, passwords, and startup
 *    commands out of saved instance state across real Compose state restoration.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityUiBoundariesRobolectricTest {

    private val composeRule = createComposeRule()

    // ui-test-manifest is debugImplementation only so the release APK never declares ComponentActivity.
    // Registering ComponentActivity in Robolectric's ShadowPackageManager lets createComposeRule() run
    // identically under both :app:testDebugUnitTest and :app:testReleaseUnitTest.
    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(
            object : ExternalResource() {
                override fun before() {
                    val context = ApplicationProvider.getApplicationContext<Application>()
                    Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(
                        ComponentName(context, ComponentActivity::class.java),
                    )
                }
            },
        )
        .around(composeRule)

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val testScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        testScopes.forEach { it.cancel() }
        testScopes.clear()
        BatteryPreferences.setBiometricLockEnabled(app, false)
        AppRuntime.resetForTest()
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
    }

    private fun newTestScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { testScopes += it }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            composeRule.waitForIdle()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        composeRule.waitForIdle()
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    private fun withManualClock(block: () -> Unit) {
        composeRule.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun pump() {
        ShadowLooper.idleMainLooper()
        composeRule.mainClock.advanceTimeByFrame()
        ShadowLooper.idleMainLooper()
        // Advance past AkaMotion.RISE (720ms) and Material text-field label transitions so all
        // finite animations settle while keeping infinite cursor-blink loops bounded.
        composeRule.mainClock.advanceTimeBy(1_000L)
        ShadowLooper.idleMainLooper()
        composeRule.mainClock.advanceTimeByFrame()
        ShadowLooper.idleMainLooper()
    }

    private fun SemanticsNodeInteraction.editableTextValue(): String =
        fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    // ─── 1. SshPromptHost / SftpOverwriteDialog lock & cover boundaries ──────

    @Test
    fun mainActivity_lockedAndCovered_unmountsSshPromptHost_andShowsVaultLockScreen() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        val promptScope = newTestScope()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var promptJob: kotlinx.coroutines.Deferred<Boolean>? = null
        try {
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }

            // While unlocked and uncovered, SshPromptHost renders the TOFU dialog.
            promptJob = promptScope.async {
                AppRuntime.interactionBridge.confirmHostKey(
                    HostKeyPrompt.NewHost(
                        hostKeyId = "prod.example.com",
                        algorithm = "ssh-ed25519",
                        fingerprintSha256 = "SHA256:testFingerprintValue",
                    ),
                )
            }
            awaitCondition { AppRuntime.interactionBridge.pendingPrompt.value != null }
            composeRule.onNodeWithText("Trust this server?").assertIsDisplayed()
            composeRule.onNodeWithText("Trust & connect").assertIsDisplayed()

            // Entering covered state (unlock due during active SFTP transfer, vault still Unlocked)
            // must unmount SshPromptHost and show VaultLockScreen instead.
            BatteryPreferences.setBiometricLockEnabled(app, true)
            AppRuntime.beginSftpTransfer()
            AppRuntime.vaultAutoLock.onBackground()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(35))
            AppRuntime.vaultAutoLock.onForeground()

            awaitCondition {
                AppRuntime.vault.state.value is VaultState.Unlocked &&
                    AppRuntime.vaultAutoLock.isUnlockDue.value
            }
            composeRule.onNodeWithText("Vault locked").assertIsDisplayed()
            composeRule.onNodeWithText("Trust this server?").assertDoesNotExist()
            composeRule.onNodeWithText("Trust & connect").assertDoesNotExist()

            // Completing the active transfer transitions to VaultState.Locked; prompt remains unmounted.
            AppRuntime.endSftpTransfer()
            awaitCondition { AppRuntime.vault.state.value is VaultState.Locked }
            composeRule.onNodeWithText("Vault locked").assertIsDisplayed()
            composeRule.onNodeWithText("Trust this server?").assertDoesNotExist()
        } finally {
            promptJob?.cancel()
            scenario.close()
        }
    }

    @Test
    fun mainActivity_sftpOverwriteDialog_showsHostContextWhenUnlocked_andUnmountsWhenCoveredOrLocked() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }

            val channel = FakeSftpChannel(existingNames = mutableSetOf("deploy.conf"))
            val started = AppRuntime.sftpTransfers.uploadSources(
                hostId = "prod",
                hostTitle = "prod.example.com",
                dir = "/srv/app",
                openSession = { SftpSession(FakeLease(host("prod")), channel, Dispatchers.Unconfined) },
                resolveSources = { listOf(SftpUploadSource(null, "deploy.conf", 12L)) },
                openInput = { ByteArrayInputStream("config-bytes".toByteArray()) },
            )
            assertTrue("Expected colliding upload to start preparing", started)

            awaitCondition { AppRuntime.sftpTransfers.overwritePrompt.value != null }
            composeRule.onNodeWithText("Replace deploy.conf?").assertIsDisplayed()
            composeRule.onNodeWithText("Already on prod.example.com (/srv/app): deploy.conf.").assertIsDisplayed()

            // Covering the app behind VaultLockScreen must cancel & unmount SftpOverwriteDialog.
            BatteryPreferences.setBiometricLockEnabled(app, true)
            AppRuntime.beginSftpTransfer()
            AppRuntime.vaultAutoLock.onBackground()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(35))
            AppRuntime.vaultAutoLock.onForeground()

            awaitCondition {
                AppRuntime.vaultAutoLock.isUnlockDue.value &&
                    AppRuntime.sftpTransfers.overwritePrompt.value == null
            }
            composeRule.onNodeWithText("Vault locked").assertIsDisplayed()
            composeRule.onNodeWithText("Replace deploy.conf?").assertDoesNotExist()

            AppRuntime.endSftpTransfer()
            awaitCondition { AppRuntime.vault.state.value is VaultState.Locked }
            composeRule.onNodeWithText("Replace deploy.conf?").assertDoesNotExist()
        } finally {
            AppRuntime.sftpTransfers.cancelAll()
            scenario.close()
        }
    }

    @Test
    fun sshPromptHost_changedHostAndSecretDialogs_enforceSafeCancelAndNonEmptyInput() {
        var currentPrompt by mutableStateOf<PendingSshPrompt?>(null)
        composeRule.setContent {
            AkaSshTheme {
                SshPromptHost(prompt = currentPrompt)
            }
        }

        // 1. ChangedHostDialog: Cancel resolves false; explicit destructive Replace resolves true.
        var hostKeyAnswer: Boolean? = null
        currentPrompt = PendingSshPrompt.HostKey(
            prompt = HostKeyPrompt.ChangedHost(
                hostKeyId = "bastion.example.com",
                algorithm = "ssh-ed25519",
                oldFingerprintSha256 = "SHA256:oldTrustedKey",
                newFingerprintSha256 = "SHA256:newOfferedKey",
            ),
            respond = { hostKeyAnswer = it },
        )
        composeRule.onNodeWithText("Host key changed!").assertIsDisplayed()
        composeRule.onNodeWithText("SHA256:oldTrustedKey").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("SHA256:newOfferedKey").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(false, hostKeyAnswer)

        hostKeyAnswer = null
        currentPrompt = PendingSshPrompt.HostKey(
            prompt = HostKeyPrompt.ChangedHost(
                hostKeyId = "bastion.example.com",
                algorithm = "ssh-ed25519",
                oldFingerprintSha256 = "SHA256:oldTrustedKey",
                newFingerprintSha256 = "SHA256:newOfferedKey",
            ),
            respond = { hostKeyAnswer = it },
        )
        composeRule.onNodeWithText("Replace & connect").performClick()
        assertEquals(true, hostKeyAnswer)

        // 2. PasswordDialog & PassphraseDialog use autoFocus = true; disable clock auto-advance so
        // Compose's blinking cursor animation does not spin waitForIdle() indefinitely under Robolectric.
        withManualClock {
            var passwordAnswered = false
            var passwordResult: String? = "unset"
            currentPrompt = PendingSshPrompt.Password(
                hostLabel = "bastion.example.com",
                username = "akane",
                respond = {
                    passwordAnswered = true
                    passwordResult = it
                },
            )
            pump()
            composeRule.onNodeWithText("Connect").assertIsNotEnabled()
            composeRule.onNodeWithContentDescription("Password for akane").performTextInput("s3cret")
            pump()
            composeRule.onNodeWithText("Connect").assertIsEnabled()
            composeRule.onNodeWithText("Cancel").performClick()
            pump()
            assertTrue(passwordAnswered)
            assertNull(passwordResult)

            // 3. PassphraseDialog: Unlock disabled when empty; Cancel returns null.
            var passphraseAnswered = false
            var passphraseResult: String? = "unset"
            currentPrompt = PendingSshPrompt.Passphrase(
                keyName = "prod-ed25519",
                respond = {
                    passphraseAnswered = true
                    passphraseResult = it
                },
            )
            pump()
            composeRule.onNodeWithText("Unlock").assertIsNotEnabled()
            composeRule.onNodeWithText("Cancel").performClick()
            pump()
            assertTrue(passphraseAnswered)
            assertNull(passphraseResult)

            // 4. KeyboardInteractiveDialog: renders target identity and cancels with null.
            var kbiAnswered = false
            var kbiResult: List<String>? = listOf("unset")
            currentPrompt = PendingSshPrompt.KeyboardInteractive(
                name = "2FA Verification",
                instruction = "Enter one-time code",
                fields = listOf(KeyboardInteractiveField(prompt = "OTP:", echo = false)),
                respond = {
                    kbiAnswered = true
                    kbiResult = it
                },
                hostLabel = "bastion.example.com",
                username = "akane",
            )
            pump()
            composeRule.onNodeWithText("The server is asking").assertIsDisplayed()
            composeRule.onNodeWithText("For akane@bastion.example.com").assertIsDisplayed()
            composeRule.onNodeWithText("Cancel").performClick()
            pump()
            assertTrue(kbiAnswered)
            assertNull(kbiResult)

            // 5. Clearing the prompt unmounts all dialogs.
            currentPrompt = null
            pump()
            composeRule.onNodeWithText("The server is asking").assertDoesNotExist()
            composeRule.onNodeWithText("Unlock key").assertDoesNotExist()
        }
    }

    // ─── 2. SftpScreen SAF callback gates & covered menu/dialog suppression ──

    @Test
    fun sftpScreen_safUploadAndDownloadCallbacks_blockedWhenLockedOrCovered_andAllowedWhenUnlocked() {
        val fakeRegistry = CapturingActivityResultRegistry()
        val documents = Robolectric.buildContentProvider(FakeDocuments::class.java).create("test").get()
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = fakeRegistry
        }
        val testHost = host("web")
        val openCount = AtomicInteger(0)
        val channel = FakeSftpChannel(existingNames = mutableSetOf("secret.txt"))
        val scope = newTestScope()
        var vaultAccessible by mutableStateOf(true)
        var isCovered by mutableStateOf(false)
        val transferManager = SftpTransferManager(
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
            isTransferAllowed = VaultAccessGate { vaultAccessible },
            elapsedRealtimeMs = { 0L },
        )
        val repo = fakeSftpRepository(channel, openCount, scope)

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                AkaSshTheme {
                    SftpScreen(
                        host = testHost,
                        sftpRepository = repo,
                        hostLookup = FakeLookup(testHost),
                        interaction = FakeInteraction(),
                        connectOptions = { SshConnectOptions() },
                        transferManager = transferManager,
                        onBack = {},
                        vaultAccessGate = VaultAccessGate { vaultAccessible },
                        isCovered = isCovered,
                    )
                }
            }
        }

        // Wait for initial browse session to list /remote/secret.txt.
        awaitCondition { openCount.get() == 1 }
        composeRule.onNodeWithText("secret.txt").assertIsDisplayed()
        val opensBeforeTransfers = openCount.get()

        // 1. Upload SAF callback arriving after vault locks / grace expires MUST NOT start a transfer.
        composeRule.onNodeWithContentDescription("Upload files").performClick()
        val uploadLockedReq = fakeRegistry.takeLastRequestCode()
        vaultAccessible = false
        composeRule.waitForIdle()
        fakeRegistry.dispatchResult(uploadLockedReq, listOf(Uri.parse("content://test/upload.txt")))
        composeRule.waitForIdle()
        assertRefusedTransferToast()
        assertNull(transferManager.transferState.value)
        assertEquals(opensBeforeTransfers, openCount.get())

        // 2. Upload SAF callback arriving while covered MUST NOT start a transfer.
        vaultAccessible = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Upload files").performClick()
        val uploadCoveredReq = fakeRegistry.takeLastRequestCode()
        isCovered = true
        composeRule.waitForIdle()
        fakeRegistry.dispatchResult(uploadCoveredReq, listOf(Uri.parse("content://test/upload2.txt")))
        composeRule.waitForIdle()
        assertRefusedTransferToast()
        assertNull(transferManager.transferState.value)
        assertEquals(opensBeforeTransfers, openCount.get())

        // 3. Download SAF callback arriving after vault locks / grace expires MUST NOT start a transfer.
        isCovered = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("secret.txt").performClick()
        composeRule.onNodeWithText("Download").performClick()
        val downloadLockedReq = fakeRegistry.takeLastRequestCode()
        vaultAccessible = false
        composeRule.waitForIdle()
        fakeRegistry.dispatchResult(downloadLockedReq, Uri.parse("content://test/download-locked.txt"))
        composeRule.waitForIdle()
        assertRefusedTransferToast()
        assertNull(transferManager.transferState.value)
        assertEquals(opensBeforeTransfers, openCount.get())

        // 4. Download SAF callback arriving while covered MUST NOT start a transfer.
        vaultAccessible = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("secret.txt").performClick()
        composeRule.onNodeWithText("Download").performClick()
        val downloadCoveredReq = fakeRegistry.takeLastRequestCode()
        isCovered = true
        composeRule.waitForIdle()
        fakeRegistry.dispatchResult(downloadCoveredReq, Uri.parse("content://test/download-covered.txt"))
        composeRule.waitForIdle()
        assertRefusedTransferToast()
        assertNull(transferManager.transferState.value)
        assertEquals(opensBeforeTransfers, openCount.get())

        // The empty file that the picker made goes, but never one with something in it.
        assertEquals(listOf("download-locked.txt"), documents.deleted)

        // 5. Positive control: when unlocked & uncovered, the SAF download callback DOES dispatch.
        isCovered = false
        vaultAccessible = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("secret.txt").performClick()
        composeRule.onNodeWithText("Download").performClick()
        val downloadAllowedReq = fakeRegistry.takeLastRequestCode()
        fakeRegistry.dispatchResult(downloadAllowedReq, Uri.parse("content://test/download-ok.txt"))
        awaitCondition { openCount.get() == opensBeforeTransfers + 1 }
    }

    @Test
    fun sftpScreen_whenCovered_hidesTopBarMenuActionSheetAndDialogs() {
        val testHost = host("web")
        val openCount = AtomicInteger(0)
        val channel = FakeSftpChannel(existingNames = mutableSetOf("secret.txt"))
        val scope = newTestScope()
        var isCovered by mutableStateOf(false)
        val transferManager = SftpTransferManager(
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
            elapsedRealtimeMs = { 0L },
        )
        val repo = fakeSftpRepository(channel, openCount, scope)

        composeRule.setContent {
            AkaSshTheme {
                SftpScreen(
                    host = testHost,
                    sftpRepository = repo,
                    hostLookup = FakeLookup(testHost),
                    interaction = FakeInteraction(),
                    connectOptions = { SshConnectOptions() },
                    transferManager = transferManager,
                    onBack = {},
                    isCovered = isCovered,
                )
            }
        }

        awaitCondition { openCount.get() == 1 }
        composeRule.onNodeWithText("secret.txt").assertIsDisplayed()

        // Top-bar Sort & view menu closes and button disables when covered.
        composeRule.onNodeWithContentDescription("Sort and view").performClick()
        composeRule.onNodeWithText("Hidden files (.*)").assertIsDisplayed()
        isCovered = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hidden files (.*)").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Sort and view").assertIsNotEnabled()

        // File action sheet unmounts when covered.
        isCovered = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("secret.txt").performClick()
        composeRule.onNodeWithText("Download").assertIsDisplayed()
        composeRule.onNodeWithText("Delete").assertIsDisplayed()
        isCovered = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Download").assertDoesNotExist()
        composeRule.onNodeWithText("Delete").assertDoesNotExist()

        // Delete confirmation dialog unmounts when covered (action sheet re-mounts once uncovered).
        isCovered = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Delete").performClick()
        composeRule.onNodeWithText("Delete secret.txt?").assertIsDisplayed()
        isCovered = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Delete secret.txt?").assertDoesNotExist()
    }

    // ─── 3. SettingsScreen disabling Biometric / device lock ─────────────────

    @Test
    fun settingsScreen_disablingBiometricLock_requiresReauthBeforePersistingFalse() {
        configureOsBiometricCapability(canAuthenticate = true)
        assertEquals(
            BiometricManager.BIOMETRIC_SUCCESS,
            BiometricManager.from(app).canAuthenticate(vaultAuthenticators()),
        )
        BatteryPreferences.setBiometricLockEnabled(app, true)

        var authRequests = 0
        var pendingSuccess: (() -> Unit)? = null
        var pendingError: ((String) -> Unit)? = null
        var appLockChangedCalls = 0

        composeRule.setContent {
            AkaSshTheme {
                SettingsScreen(
                    knownHostCount = 1,
                    onOpenTerminalSettings = {},
                    onOpenKnownHosts = {},
                    onBatteryPolicyChanged = {},
                    onAppLockChanged = { appLockChangedCalls++ },
                    onAuthenticateDisableAppLock = { onSuccess, onError ->
                        authRequests++
                        pendingSuccess = onSuccess
                        pendingError = onError
                    },
                )
            }
        }

        val lockRow = composeRule.onNodeWithText("Biometric / device lock")
        lockRow.performScrollTo().assertIsOn()

        // Clicking to disable must request re-auth and NOT persist false while auth is in flight.
        lockRow.performClick()
        assertEquals(1, authRequests)
        assertTrue(BatteryPreferences.isBiometricLockEnabled(app))
        assertEquals(0, appLockChangedCalls)
        lockRow.assertIsOn()

        // Cancelling/failing re-auth keeps biometric lock enabled.
        composeRule.runOnIdle { pendingError!!.invoke("Unlock cancelled") }
        composeRule.waitForIdle()
        assertTrue(BatteryPreferences.isBiometricLockEnabled(app))
        assertEquals(0, appLockChangedCalls)
        lockRow.assertIsOn()

        // Re-trying and succeeding re-auth persists false and notifies onAppLockChanged.
        lockRow.performClick()
        assertEquals(2, authRequests)
        composeRule.runOnIdle { pendingSuccess!!.invoke() }
        composeRule.waitForIdle()
        assertFalse(BatteryPreferences.isBiometricLockEnabled(app))
        assertEquals(1, appLockChangedCalls)
        lockRow.assertIsOff()
    }

    @Test
    fun settingsScreen_disablingBiometricLockWithoutOsCredentials_requiresConfirmDialog() {
        configureOsBiometricCapability(canAuthenticate = false)
        assertNotEquals(
            BiometricManager.BIOMETRIC_SUCCESS,
            BiometricManager.from(app).canAuthenticate(vaultAuthenticators()),
        )
        BatteryPreferences.setBiometricLockEnabled(app, true)

        var authRequests = 0
        var appLockChangedCalls = 0

        composeRule.setContent {
            AkaSshTheme {
                SettingsScreen(
                    knownHostCount = 0,
                    onOpenTerminalSettings = {},
                    onOpenKnownHosts = {},
                    onBatteryPolicyChanged = {},
                    onAppLockChanged = { appLockChangedCalls++ },
                    onAuthenticateDisableAppLock = { _, _ -> authRequests++ },
                )
            }
        }

        val lockRow = composeRule.onNodeWithText("Biometric / device lock")
        lockRow.performScrollTo().assertIsOn()

        // Without OS screen lock, tapping disable opens the explicit confirmation dialog instead of flipping immediately.
        lockRow.performClick()
        assertEquals(0, authRequests)
        composeRule.onNodeWithText("Disable app lock?").assertIsDisplayed()
        assertTrue(BatteryPreferences.isBiometricLockEnabled(app))
        assertEquals(0, appLockChangedCalls)

        // Dismissing via Cancel keeps lock enabled.
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithText("Disable app lock?").assertDoesNotExist()
        assertTrue(BatteryPreferences.isBiometricLockEnabled(app))
        lockRow.assertIsOn()

        // Explicitly confirming Disable persists false and notifies onAppLockChanged.
        lockRow.performClick()
        composeRule.onNodeWithText("Disable").performClick()
        composeRule.onNodeWithText("Disable app lock?").assertDoesNotExist()
        assertFalse(BatteryPreferences.isBiometricLockEnabled(app))
        assertEquals(1, appLockChangedCalls)
        lockRow.assertIsOff()
    }

    // ─── 4. TerminalLinksDialog -> ConfirmOpenLinkDialog boundary ────────────

    @Test
    fun terminalLinksDialog_routesClicksThroughConfirmOpenLinkDialog_beforeExternalIntent() {
        var linkChoices by mutableStateOf<List<String>?>(
            listOf("www.example.com/deploy/status?token=abc", "https://docs.example.org/guide"),
        )
        var pendingLink by mutableStateOf<String?>(null)

        composeRule.setContent {
            val context = LocalContext.current
            AkaSshTheme {
                linkChoices?.let { links ->
                    TerminalLinksDialog(
                        links = links,
                        onOpen = { url ->
                            linkChoices = null
                            pendingLink = url
                        },
                        onCopy = { linkChoices = null },
                        onDismiss = { linkChoices = null },
                    )
                }
                pendingLink?.let { url ->
                    ConfirmOpenLinkDialog(
                        url = url,
                        onOpen = {
                            pendingLink = null
                            TerminalClipboard.openLink(context, url)
                        },
                        onCopy = { pendingLink = null },
                        onDismiss = { pendingLink = null },
                    )
                }
            }
        }

        // 1. Clicking a URL in TerminalLinksDialog must NOT launch an external intent; it opens
        // ConfirmOpenLinkDialog displaying the full normalized URI.
        composeRule.onNodeWithText("Links in the output").assertIsDisplayed()
        composeRule.onNodeWithText("www.example.com/deploy/status?token=abc").performClick()

        assertNull(
            "Clicking a link in TerminalLinksDialog must not launch an external intent before confirmation",
            Shadows.shadowOf(app).nextStartedActivity,
        )
        composeRule.onNodeWithText("Links in the output").assertDoesNotExist()
        composeRule.onNodeWithText("Open link?").assertIsDisplayed()
        composeRule.onNodeWithText("https://www.example.com/deploy/status?token=abc").assertIsDisplayed()

        // 2. Cancelling ConfirmOpenLinkDialog dismisses without launching any external intent.
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithText("Open link?").assertDoesNotExist()
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        // 3. Re-opening and confirming Open launches ACTION_VIEW + CATEGORY_BROWSABLE for the full URI.
        linkChoices = listOf("www.example.com/deploy/status?token=abc")
        composeRule.onNodeWithText("www.example.com/deploy/status?token=abc").performClick()
        composeRule.onNodeWithText("Open link?").assertIsDisplayed()
        composeRule.onNodeWithText("Open").performClick()

        val startedIntent = Shadows.shadowOf(app).nextStartedActivity
        assertNotNull("Confirming Open must start an external browser intent", startedIntent)
        assertEquals(Intent.ACTION_VIEW, startedIntent.action)
        assertTrue(startedIntent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(Uri.parse("https://www.example.com/deploy/status?token=abc"), startedIntent.data)

        // 4. Defense in depth: confirming a non-http(s) or BiDi-spoofed URL launches no activity.
        pendingLink = "javascript:alert(1)"
        composeRule.onNodeWithText("Open link?").assertIsDisplayed()
        composeRule.onNodeWithText("Open").performClick()
        assertNull(Shadows.shadowOf(app).nextStartedActivity)

        pendingLink = "https://example.com/doc_\u202Efdp.kpa"
        composeRule.onNodeWithText("Open link?").assertIsDisplayed()
        composeRule.onNodeWithText("Open").performClick()
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
    }

    // ─── 5. KeysScreen & HostEditorDialog non-saveable secret state ──────────

    @Test
    fun keysScreen_importKeyDialog_doesNotPersistPrivateKeyOrPassphraseAcrossStateRestoration() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AkaSshTheme {
                KeysScreen(
                    keys = emptyList(),
                    onUpsertKey = {},
                    onDeleteKey = {},
                )
            }
        }

        composeRule.onNodeWithText("Import private key").performClick()
        composeRule.onNodeWithContentDescription("Name").performTextInput("prod-deploy")
        composeRule.onNodeWithContentDescription("Or paste the key")
            .performTextInput("-----BEGIN OPENSSH PRIVATE KEY-----\nTOPSECRETKEYDATA")
        composeRule.onNodeWithContentDescription("Passphrase, if it has one")
            .performTextInput("ultra-secret-passphrase")
        composeRule.onNodeWithText("Import").assertIsEnabled()

        // Emulate process/activity saved-instance-state save & restore.
        restorationTester.emulateSavedInstanceStateRestore()

        // Dialog & non-secret Name restore; private key text & passphrase must be cleared.
        composeRule.onNodeWithText("Choose file").assertIsDisplayed()
        assertEquals("prod-deploy", composeRule.onNodeWithContentDescription("Name").editableTextValue())
        assertEquals("", composeRule.onNodeWithContentDescription("Or paste the key").editableTextValue())
        assertEquals("", composeRule.onNodeWithContentDescription("Passphrase, if it has one").editableTextValue())
        composeRule.onNodeWithText("Import").assertIsNotEnabled()
    }

    @Test
    fun keysScreen_generateKeyDialog_doesNotPersistPassphraseAcrossStateRestoration() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AkaSshTheme {
                KeysScreen(
                    keys = emptyList(),
                    onUpsertKey = {},
                    onDeleteKey = {},
                )
            }
        }

        composeRule.onNodeWithText("Generate Ed25519 key").performClick()
        val nameField = composeRule.onNodeWithContentDescription("Name")
        nameField.performTextClearance()
        nameField.performTextInput("backup-key")
        composeRule.onNodeWithContentDescription("Passphrase (optional)")
            .performTextInput("generated-key-passphrase")

        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithText("Generate key").assertIsDisplayed()
        assertEquals("backup-key", composeRule.onNodeWithContentDescription("Name").editableTextValue())
        assertEquals("", composeRule.onNodeWithContentDescription("Passphrase (optional)").editableTextValue())
    }

    @Test
    fun hostEditorDialog_doesNotPersistPasswordOrStartupCommandAcrossStateRestoration() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AkaSshTheme {
                HostEditorDialog(
                    initial = null,
                    existingHosts = emptyList(),
                    keys = emptyList(),
                    onSave = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("Hostname").performTextInput("bastion.example.com")
        composeRule.onNodeWithText("Password").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Password").performScrollTo().performTextInput("hunter2-secret-pw")
        composeRule.onNodeWithContentDescription("Startup command (optional)")
            .performScrollTo()
            .performTextInput("export API_TOKEN=supersecret")

        restorationTester.emulateSavedInstanceStateRestore()

        // Non-secret Hostname and Password auth selection restore; Password and startupCommand clear.
        assertEquals(
            "bastion.example.com",
            composeRule.onNodeWithContentDescription("Hostname").performScrollTo().editableTextValue(),
        )
        assertEquals(
            "",
            composeRule.onNodeWithContentDescription("Password").performScrollTo().editableTextValue(),
        )
        assertEquals(
            "",
            composeRule.onNodeWithContentDescription("Startup command (optional)").performScrollTo().editableTextValue(),
        )
    }

    // ─── 6. MainActivity around a lock, and at the tab limit ─────────────────

    @Test
    fun mainActivity_lock_keepsAnOpenHostFormButNotItsSecrets() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }
            composeRule.onNodeWithText("Add host").performClick()
            composeRule.onNodeWithContentDescription("Hostname").performTextInput("bastion.example.com")
            composeRule.onNodeWithContentDescription("Startup command (optional)")
                .performScrollTo()
                .performTextInput("export API_TOKEN=supersecret")

            lockAndUnlockVault()

            assertEquals(
                "bastion.example.com",
                composeRule.onNodeWithContentDescription("Hostname").performScrollTo().editableTextValue(),
            )
            assertEquals(
                "",
                composeRule.onNodeWithContentDescription("Startup command (optional)")
                    .performScrollTo()
                    .editableTextValue(),
            )
        }
    }

    @Test
    fun mainActivity_recreatedWhileLocked_returnsToTheSftpScreenOfASavedHost() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }
            val saved = unreachableHost()
            useSoftwareVaultCipher()
            runBlocking { AppRuntime.vault.upsertHost(saved) }
            awaitCondition { AppRuntime.vault.findHost(saved.id) != null }
            composeRule.onNodeWithContentDescription("Open SFTP on ${saved.displayTitle}").performClick()
            composeRule.onNodeWithText("${saved.displayTitle} · SFTP").assertIsDisplayed()

            BatteryPreferences.setBiometricLockEnabled(app, true)
            lockAndUnlockVault(whileLocked = {
                assertNull("The host holds secrets", AppRuntime.sftpQuickHost.value)
                scenario.recreate()
            })

            composeRule.onNodeWithText("${saved.displayTitle} · SFTP").assertIsDisplayed()
        }
    }

    @Test
    fun mainActivity_quickConnectAtTheTabLimit_keepsTheDialogAndSaysWhy() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }
            repeat(SessionRegistry.MAX_TABS) { AppRuntime.sessions.openSession(app, unreachableHost()) }
            composeRule.waitForIdle()

            // The address field has the focus, and with it a cursor that never stops blinking.
            withManualClock {
                composeRule.onNodeWithContentDescription("Quick connect").performClick()
                pump()
                composeRule.onNodeWithContentDescription("Address").performTextInput("root@example.com")
                pump()
                composeRule.onNodeWithText("Connect").performClick()
                pump()
                composeRule.onNodeWithText("Tab limit reached (${SessionRegistry.MAX_TABS})").assertExists()
                assertEquals(
                    "root@example.com",
                    composeRule.onNodeWithContentDescription("Address").editableTextValue(),
                )
            }
        }
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private fun configureOsBiometricCapability(canAuthenticate: Boolean) {
        val frameworkBm = app.getSystemService(Context.BIOMETRIC_SERVICE) as FrameworkBiometricManager
        Shadow.extract<ShadowBiometricManager>(frameworkBm).setCanAuthenticate(canAuthenticate)
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        Shadows.shadowOf(keyguard).setIsDeviceSecure(canAuthenticate)
    }

    private fun lockAndUnlockVault(whileLocked: () -> Unit = {}) {
        AppRuntime.vault.lock()
        awaitCondition { AppRuntime.vault.state.value is VaultState.Locked }
        composeRule.onNodeWithText("Vault locked").assertIsDisplayed()
        whileLocked()
        runBlocking { AppRuntime.vault.unlock() }
        awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }
        composeRule.onNodeWithText("Vault locked").assertDoesNotExist()
    }

    /** Robolectric has no AndroidKeyStore. */
    private fun useSoftwareVaultCipher() {
        VaultRepository::class.java.getDeclaredField("cipher").apply {
            isAccessible = true
            set(AppRuntime.vault, SoftwareAesGcmVaultCipher(ByteArray(32)))
        }
    }

    private fun unreachableHost(): HostProfile = host("web").copy(hostname = "127.0.0.1", port = 1)

    private fun assertRefusedTransferToast() {
        assertEquals("The app was locked. Start the transfer again.", ShadowToast.getTextOfLatestToast())
        ShadowToast.reset()
    }

    private fun fakeSftpRepository(
        channel: SftpChannelApi,
        openCount: AtomicInteger,
        scope: CoroutineScope,
    ): SftpRepository {
        val connector = object : SshConnector {
            override suspend fun acquire(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                options: SshConnectOptions,
            ): SshSessionLease {
                openCount.incrementAndGet()
                return FakeLease(profile)
            }

            override suspend fun execCommand(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                command: String,
                timeoutMs: Long,
                options: SshConnectOptions,
            ): SshExecResult = error("Unused in SFTP UI test")
        }
        return SftpRepository(
            connector = connector,
            ioDispatcher = Dispatchers.Unconfined,
            cleanupScope = scope,
            openChannel = { _, _ -> channel },
        )
    }

    /** Documents by the last segment of their Uri. */
    class FakeDocuments : ContentProvider() {
        private val sizes = mapOf("download-locked.txt" to 0L, "download-covered.txt" to 12L)
        val deleted = mutableListOf<String>()

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            val name = uri.lastPathSegment
            addRow(arrayOf(name, sizes[name]))
        }

        @Suppress("DEPRECATION")
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            if (method == "android:deleteDocument") {
                deleted += extras?.getParcelable<Uri>("uri")?.lastPathSegment.orEmpty()
            }
            return Bundle()
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    private class CapturingActivityResultRegistry : ActivityResultRegistry() {
        private val requestCodes = ArrayDeque<Int>()

        override fun <I : Any?, O : Any?> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            requestCodes.addLast(requestCode)
        }

        fun takeLastRequestCode(): Int {
            assertTrue("Expected an ActivityResult launcher invocation", requestCodes.isNotEmpty())
            return requestCodes.removeLast()
        }
    }

    private class FakeSftpChannel(
        private val existingNames: MutableSet<String> = mutableSetOf(),
    ) : SftpChannelApi {

        private val fileAttrs = SftpAttributes(
            isDirectory = false,
            isSymlink = false,
            sizeBytes = 12L,
            modifiedEpochSec = 1_700_000_000L,
            permissionsString = "-rw-r--r--",
            mode = 0b110100100,
            uid = 1000,
            gid = 1000,
        )

        private val dirAttrs = SftpAttributes(
            isDirectory = true,
            isSymlink = false,
            sizeBytes = 4096L,
            modifiedEpochSec = 1_700_000_000L,
            permissionsString = "drwxr-xr-x",
            mode = 0b111101101,
            uid = 1000,
            gid = 1000,
        )

        override fun pwd(): String = "/remote"

        override fun list(path: String): List<SftpItem> = existingNames.map { SftpItem(it, fileAttrs) }

        override fun stat(path: String): SftpAttributes {
            val name = path.substringAfterLast('/')
            return when {
                path == "/" || path == "/remote" || path == "/srv/app" -> dirAttrs
                name in existingNames -> fileAttrs
                else -> throw FileNotFoundException(path)
            }
        }

        override fun lstat(path: String): SftpAttributes = stat(path)

        override fun realpath(path: String): String = path

        override fun openRead(path: String): InputStream = ByteArrayInputStream("remote-bytes".toByteArray())

        override fun openWrite(path: String): OutputStream = ByteArrayOutputStream()

        override fun mkdir(path: String) = Unit

        override fun rename(oldPath: String, newPath: String) = Unit

        override fun chmod(path: String, mode: Int) = Unit

        override fun chown(path: String, uid: Int, gid: Int) = Unit

        override fun rm(path: String) {
            existingNames.remove(path.substringAfterLast('/'))
        }

        override fun rmdir(path: String) = Unit

        override fun close() = Unit
    }
}
