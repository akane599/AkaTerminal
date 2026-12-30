package com.ivarna.akassh.ui.screens

import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.utils.FakePrefsContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression tests for SEC-001: disabling Biometric / device lock requires re-authentication or confirmation. */
class SettingsScreenSecurityTest {

    private fun settingsScreenSource(): String {
        val candidates = listOf(
            File("src/main/kotlin/com/ivarna/akassh/ui/screens/SettingsScreen.kt"),
            File("app/src/main/kotlin/com/ivarna/akassh/ui/screens/SettingsScreen.kt"),
        )
        return candidates.first { it.isFile }.readText()
    }

    @Test
    fun settingsScreen_doesNotDisableBiometricLockWithoutReauthOrConfirmation() {
        val src = settingsScreenSource()
        val switchSection = src.substringAfter("title = \"Biometric / device lock\"")
            .substringBefore("title = \"Known hosts\"")
        assertFalse(
            "SettingsScreen must not bypass appLockProblem when disabling biometric lock",
            switchSection.contains("if (wanted) appLockProblem(context) else null"),
        )
        assertTrue(
            "SettingsScreen must route the biometric lock switch through handleAppLockToggle",
            switchSection.contains("handleAppLockToggle("),
        )
        assertTrue(
            "SettingsScreen must show an AkaConfirmDialog fallback when OS screen lock was already removed",
            src.contains("AkaConfirmDialog("),
        )
    }

    @Test
    fun disablingBiometricLock_requiresAuthCallbackBeforePersistingFalse() {
        val ctx = FakePrefsContext()
        BatteryPreferences.setBiometricLockEnabled(ctx, true)
        var uiEnabled = true
        var appLockChangedCalls = 0
        var confirmDialogRequested = false
        val errors = mutableListOf<String>()

        fun persist(enabled: Boolean) {
            uiEnabled = enabled
            BatteryPreferences.setBiometricLockEnabled(ctx, enabled)
            appLockChangedCalls++
        }

        // 1. Cancelled/failed re-authentication MUST keep app lock enabled and skip onAppLockChanged.
        val cancelOutcome = handleAppLockToggle(
            wanted = false,
            appLockProblem = { null },
            persistAndNotify = ::persist,
            authenticateToDisable = { _, onError -> onError("Unlock cancelled") },
            onRequireConfirmWithoutCredentials = { confirmDialogRequested = true },
            onError = { errors += it },
        )
        assertEquals(AppLockToggleOutcome.REAUTH_STARTED, cancelOutcome)
        assertTrue("Biometric lock preference must remain true when re-auth fails", BatteryPreferences.isBiometricLockEnabled(ctx))
        assertTrue("UI switch state must remain true when re-auth fails", uiEnabled)
        assertEquals(0, appLockChangedCalls)
        assertFalse(confirmDialogRequested)
        assertEquals(listOf("Unlock cancelled"), errors)

        // 2. Pending re-authentication must NOT persist false until onSuccess fires.
        var pendingOnSuccess: (() -> Unit)? = null
        val pendingOutcome = handleAppLockToggle(
            wanted = false,
            appLockProblem = { null },
            persistAndNotify = ::persist,
            authenticateToDisable = { onSuccess, _ -> pendingOnSuccess = onSuccess },
            onRequireConfirmWithoutCredentials = { confirmDialogRequested = true },
            onError = { errors += it },
        )
        assertEquals(AppLockToggleOutcome.REAUTH_STARTED, pendingOutcome)
        assertTrue(BatteryPreferences.isBiometricLockEnabled(ctx))
        assertEquals(0, appLockChangedCalls)

        // 3. Completing re-authentication persists false and triggers onAppLockChanged.
        pendingOnSuccess!!.invoke()
        assertFalse(BatteryPreferences.isBiometricLockEnabled(ctx))
        assertFalse(uiEnabled)
        assertEquals(1, appLockChangedCalls)
        assertFalse(confirmDialogRequested)
    }

    @Test
    fun disablingBiometricLock_whenOsScreenLockRemoved_requiresConfirmDialogBeforePersistingFalse() {
        val ctx = FakePrefsContext()
        BatteryPreferences.setBiometricLockEnabled(ctx, true)
        var appLockChangedCalls = 0
        var authCalled = false
        var confirmDialogRequested = false

        val outcome = handleAppLockToggle(
            wanted = false,
            appLockProblem = { "Set up a screen lock or fingerprint in Android settings first" },
            persistAndNotify = {
                BatteryPreferences.setBiometricLockEnabled(ctx, it)
                appLockChangedCalls++
            },
            authenticateToDisable = { _, _ -> authCalled = true },
            onRequireConfirmWithoutCredentials = { confirmDialogRequested = true },
            onError = {},
        )

        assertEquals(AppLockToggleOutcome.CONFIRM_WITHOUT_CREDENTIALS, outcome)
        assertFalse("BiometricPrompt must not be invoked when OS screen lock is absent", authCalled)
        assertTrue("Confirmation dialog must be requested before disabling without OS lock", confirmDialogRequested)
        assertTrue("Preference must remain true until the confirmation dialog is accepted", BatteryPreferences.isBiometricLockEnabled(ctx))
        assertEquals(0, appLockChangedCalls)
    }

    @Test
    fun enablingBiometricLock_persistsOnlyWhenDeviceCanAuthenticate() {
        val ctx = FakePrefsContext()
        var appLockChangedCalls = 0
        val errors = mutableListOf<String>()

        val blocked = handleAppLockToggle(
            wanted = true,
            appLockProblem = { "Set up a screen lock or fingerprint in Android settings first" },
            persistAndNotify = {
                BatteryPreferences.setBiometricLockEnabled(ctx, it)
                appLockChangedCalls++
            },
            authenticateToDisable = { _, _ -> error("Should not re-auth when enabling") },
            onRequireConfirmWithoutCredentials = { error("Should not show disable confirm when enabling") },
            onError = { errors += it },
        )
        assertEquals(AppLockToggleOutcome.ENABLE_BLOCKED, blocked)
        assertFalse(BatteryPreferences.isBiometricLockEnabled(ctx))
        assertEquals(0, appLockChangedCalls)
        assertEquals(1, errors.size)

        val enabled = handleAppLockToggle(
            wanted = true,
            appLockProblem = { null },
            persistAndNotify = {
                BatteryPreferences.setBiometricLockEnabled(ctx, it)
                appLockChangedCalls++
            },
            authenticateToDisable = { _, _ -> error("Should not re-auth when enabling") },
            onRequireConfirmWithoutCredentials = { error("Should not show disable confirm when enabling") },
            onError = { errors += it },
        )
        assertEquals(AppLockToggleOutcome.ENABLED, enabled)
        assertTrue(BatteryPreferences.isBiometricLockEnabled(ctx))
        assertEquals(1, appLockChangedCalls)
    }
}
