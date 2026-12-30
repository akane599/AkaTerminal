package com.ivarna.akassh

import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Parcel
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.service.LaunchTargets
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.vault.VaultState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Robolectric lifecycle tests for MainActivity's security boundaries:
 * FLAG_SECURE synchronization, VaultAutoLock onStart/onStop/config-change wiring,
 * and EXTRA_TARGET_PAGE external navigation guards (SEC-006).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityLockRobolectricTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule(
        afterReset = { ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS) },
    )

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
    }

    private fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    private fun hasSecureFlag(activity: MainActivity): Boolean =
        (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0

    @Test
    fun flagSecure_isSetWhenBiometricLockEnabled_andClearedWhenDisabled() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertFalse("FLAG_SECURE must be clear when app lock is off", hasSecureFlag(activity))

            BatteryPreferences.setBiometricLockEnabled(app, true)
            controller.pause().resume()
            assertTrue("FLAG_SECURE must be set when app lock is enabled", hasSecureFlag(activity))

            BatteryPreferences.setBiometricLockEnabled(app, false)
            controller.pause().resume()
            assertFalse("FLAG_SECURE must be cleared when app lock is disabled", hasSecureFlag(activity))
        } finally {
            controller.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun flagSecure_isAppliedImmediatelyInOnCreateWhenBiometricLockEnabled() {
        BatteryPreferences.setBiometricLockEnabled(app, true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            assertTrue(
                "FLAG_SECURE must be active already during onCreate when app lock is enabled",
                hasSecureFlag(controller.get()),
            )
        } finally {
            controller.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun onStopAndOnStart_wiresVaultAutoLock_skipsConfigChange_andRespectsGraceAndTransfers() {
        BatteryPreferences.setBiometricLockEnabled(app, false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }
            BatteryPreferences.setBiometricLockEnabled(app, true)

            // Configuration change (fontScale is not in android:configChanges -> triggers onStop with
            // isChangingConfigurations == true and recreates MainActivity) must NOT arm VaultAutoLock.
            val newConfig = Configuration(app.resources.configuration).apply {
                fontScale = 1.25f
            }
            controller.configurationChange(newConfig)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
            ShadowLooper.idleMainLooper()
            assertFalse(
                "Recreated activity must have isChangingConfigurations == false",
                controller.get().isChangingConfigurations,
            )
            assertTrue(
                "Configuration change must not lock the vault",
                AppRuntime.vault.state.value is VaultState.Unlocked,
            )
            assertFalse(AppRuntime.vaultAutoLock.isUnlockDue.value)

            // Brief absence (< 30s grace period, e.g. SAF document picker) must not lock the vault.
            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            controller.restart().start().resume()
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Returning within grace period must keep the vault unlocked",
                AppRuntime.vault.state.value is VaultState.Unlocked,
            )

            // Exceeding grace period while an SFTP transfer is active marks unlock due without locking yet.
            AppRuntime.beginSftpTransfer()
            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(35))
            controller.restart().start().resume()
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Returning after grace period with active transfer must require unlock",
                AppRuntime.vaultAutoLock.isUnlockDue.value,
            )
            assertTrue(
                "Active transfer must keep vault open while covered",
                AppRuntime.vault.state.value is VaultState.Unlocked,
            )

            // Ending the transfer locks the vault immediately.
            AppRuntime.endSftpTransfer()
            awaitCondition { AppRuntime.vault.state.value is VaultState.Locked }
            assertFalse(AppRuntime.vaultAutoLock.isUnlockDue.value)

            // Exceeding grace period with no active transfer locks the vault on foreground return.
            runBlocking { AppRuntime.vault.unlock() }
            assertTrue(AppRuntime.vault.state.value is VaultState.Unlocked)
            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(35))
            controller.restart().start().resume()
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Returning after grace period with no transfers must lock the vault",
                AppRuntime.vault.state.value is VaultState.Locked,
            )
        } finally {
            controller.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun onNewIntent_extraTargetPage_defersWhileLocked_navigatesWhenUnlocked_andIgnoresUnknown() {
        BatteryPreferences.setBiometricLockEnabled(app, true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Vault must remain locked when biometric lock is enabled",
                AppRuntime.vault.state.value is VaultState.Locked,
            )

            // External navigation intent while locked is deferred, not executed.
            controller.newIntent(
                Intent(app, MainActivity::class.java)
                    .putExtra(LaunchTargets.EXTRA_TARGET_PAGE, LaunchTargets.PAGE_TERMINAL),
            )
            ShadowLooper.idleMainLooper()
            assertEquals(AppScreen.TERMINAL, activity.externalNavigation.value)

            // Unknown target values from external callers are ignored.
            controller.newIntent(
                Intent(app, MainActivity::class.java)
                    .putExtra(LaunchTargets.EXTRA_TARGET_PAGE, "untrusted_screen"),
            )
            ShadowLooper.idleMainLooper()
            assertNull(activity.externalNavigation.value)

            // Valid target deferred while locked is consumed once the vault unlocks.
            controller.newIntent(
                Intent(app, MainActivity::class.java)
                    .putExtra(LaunchTargets.EXTRA_TARGET_PAGE, LaunchTargets.PAGE_TUNNELS),
            )
            ShadowLooper.idleMainLooper()
            assertEquals(AppScreen.TUNNELS, activity.externalNavigation.value)

            BatteryPreferences.setBiometricLockEnabled(app, false)
            runBlocking { AppRuntime.vault.unlock() }
            awaitCondition { activity.externalNavigation.value == null }
        } finally {
            controller.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun decideExternalNavigation_enforcesLockedCoveredAndActiveSftpTransferGuards() {
        // Locked vault defers navigation.
        assertEquals(
            ExternalNavDecision.DEFER,
            decideExternalNavigation(
                currentScreen = AppScreen.HOSTS,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = false,
                isCovered = false,
                activeSftpTransferCount = 0,
            ),
        )

        // Covered by VaultLockScreen (unlock due during active transfer) defers navigation.
        assertEquals(
            ExternalNavDecision.DEFER,
            decideExternalNavigation(
                currentScreen = AppScreen.HOSTS,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = true,
                activeSftpTransferCount = 1,
            ),
        )

        // Active SFTP transfer on SFTP screen drops external navigation away from SFTP (SEC-006).
        assertEquals(
            ExternalNavDecision.DROP,
            decideExternalNavigation(
                currentScreen = AppScreen.SFTP,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = false,
                activeSftpTransferCount = 1,
            ),
        )

        // Without an active transfer, unlocked and uncovered navigates normally.
        assertEquals(
            ExternalNavDecision.NAVIGATE,
            decideExternalNavigation(
                currentScreen = AppScreen.SFTP,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = false,
                activeSftpTransferCount = 0,
            ),
        )
    }

    @Test
    fun biometricSuccessAfterOnStop_doesNotUnlockOrDisarmAutoLock() {
        BatteryPreferences.setBiometricLockEnabled(app, true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Vault must start locked when biometric lock is enabled",
                AppRuntime.vault.state.value is VaultState.Locked,
            )

            // Queue onAuthenticationSucceeded on the main looper via BiometricViewModel while STARTED.
            val vm = androidx.lifecycle.ViewModelProvider(activity)[androidx.biometric.BiometricViewModel::class.java]
            val resultCtor = androidx.biometric.BiometricPrompt.AuthenticationResult::class.java
                .getDeclaredConstructor(
                    androidx.biometric.BiometricPrompt.CryptoObject::class.java,
                    Int::class.javaPrimitiveType,
                )
                .apply { isAccessible = true }
            val authResult = resultCtor.newInstance(
                null,
                androidx.biometric.BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
            )
            val setAwaiting = androidx.biometric.BiometricViewModel::class.java
                .getDeclaredMethod("setAwaitingResult", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val setResult = androidx.biometric.BiometricViewModel::class.java
                .getDeclaredMethod(
                    "setAuthenticationResult",
                    androidx.biometric.BiometricPrompt.AuthenticationResult::class.java,
                )
                .apply { isAccessible = true }

            setAwaiting.invoke(vm, true)
            setResult.invoke(vm, authResult)

            // Activity stops before the posted onAuthenticationSucceeded runnable runs on the main looper.
            controller.pause().stop()
            ShadowLooper.idleMainLooper()

            assertTrue(
                "Queued biometric success delivered after onStop must not unlock the vault",
                AppRuntime.vault.state.value is VaultState.Locked,
            )

            // Hours later, returning to the app must still require unlock.
            ShadowSystemClock.advanceBy(Duration.ofHours(2))
            controller.restart().start().resume()
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Vault must remain locked after returning from background",
                AppRuntime.vault.state.value is VaultState.Locked,
            )

            // A legitimate biometric success while STARTED still unlocks cleanly.
            setAwaiting.invoke(vm, true)
            setResult.invoke(vm, authResult)
            awaitCondition { AppRuntime.vault.state.value is VaultState.Unlocked }
        } finally {
            controller.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
    }

    private fun hostileMalformedExtrasIntent(): Intent {
        val parcel = Parcel.obtain()
        return try {
            val lengthPos = parcel.dataPosition()
            parcel.writeInt(0) // placeholder for payload byte length
            parcel.writeInt(0x4C444E42) // BaseBundle.BUNDLE_MAGIC
            val startPos = parcel.dataPosition()
            parcel.writeInt(1) // 1 entry
            parcel.writeString("poison")
            parcel.writeInt(99999) // unknown VAL_* type tag -> BadParcelableException on unparcel()
            val endPos = parcel.dataPosition()
            parcel.setDataPosition(lengthPos)
            parcel.writeInt(endPos - startPos)
            parcel.setDataPosition(0)

            val poisonedBundle = Bundle.CREATOR.createFromParcel(parcel)
            Intent(app, MainActivity::class.java).replaceExtras(poisonedBundle)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun hostileParcelableExtra_onCreateAndOnNewIntent_doesNotCrash() {
        BatteryPreferences.setBiometricLockEnabled(app, true)

        // 1. Malformed parcel delivered on cold start (onCreate -> routeLaunchIntent).
        val createController = Robolectric.buildActivity(MainActivity::class.java, hostileMalformedExtrasIntent()).create()
        try {
            assertNull(
                "Malformed extras on onCreate must be ignored with null externalNavigation",
                createController.get().externalNavigation.value,
            )
        } finally {
            createController.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }

        // 2. Malformed parcel delivered to a running singleTask MainActivity (onNewIntent -> routeLaunchIntent).
        val runningController = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = runningController.get()
            runningController.newIntent(
                Intent(app, MainActivity::class.java)
                    .putExtra(LaunchTargets.EXTRA_TARGET_PAGE, LaunchTargets.PAGE_TERMINAL),
            )
            ShadowLooper.idleMainLooper()
            assertEquals(AppScreen.TERMINAL, activity.externalNavigation.value)

            runningController.newIntent(hostileMalformedExtrasIntent())
            ShadowLooper.idleMainLooper()
            assertNull(
                "Malformed extras on onNewIntent must not crash and must clear externalNavigation",
                activity.externalNavigation.value,
            )
        } finally {
            runningController.destroy()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
    }
}
