package com.ivarna.akassh.core.runtime

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VaultAutoLockTest {

    private val transfers = MutableStateFlow(0)
    private var locks = 0

    /** How long the device slept, during which coroutine delays stand still. */
    private var sleptMs = 0L

    private fun TestScope.autoLock() = VaultAutoLock(
        scope = backgroundScope,
        activeTransfers = transfers,
        lockVault = { locks++ },
        graceMs = 30_000,
        elapsedRealtimeMs = { testScheduler.currentTime + sleptMs },
    )

    @Test
    fun `the vault locks in the background, not only on return`() = runTest {
        val autoLock = autoLock()
        autoLock.onBackground()
        advanceTimeBy(30_000)
        assertEquals(0, locks)
        advanceTimeBy(1)
        assertEquals(1, locks)
    }

    @Test
    fun `a file picker doesn't lock it`() = runTest {
        val autoLock = autoLock()
        autoLock.onBackground()
        advanceTimeBy(29_000)
        autoLock.onForeground()
        advanceTimeBy(60_000)
        assertEquals(0, locks)
        assertFalse(autoLock.isUnlockDue.value)
    }

    @Test
    fun `time spent asleep counts on return`() = runTest {
        val autoLock = autoLock()
        autoLock.onBackground()
        advanceTimeBy(5_000)
        sleptMs = 60_000
        autoLock.onForeground()
        assertEquals(1, locks)
    }

    @Test
    fun `a transfer puts the lock off until it is over`() = runTest {
        val autoLock = autoLock()
        transfers.value = 1
        autoLock.onBackground()
        advanceTimeBy(600_000)
        assertEquals(0, locks)

        transfers.value = 0
        runCurrent()
        assertEquals(1, locks)
    }

    @Test
    fun `returning during a transfer asks for the unlock and leaves the vault open`() = runTest {
        val autoLock = autoLock()
        transfers.value = 1
        autoLock.onBackground()
        advanceTimeBy(600_000)
        autoLock.onForeground()
        assertTrue(autoLock.isUnlockDue.value)
        assertEquals(0, locks)

        // Leaving for a moment is no way around it.
        autoLock.onBackground()
        advanceTimeBy(1_000)
        autoLock.onForeground()
        assertTrue(autoLock.isUnlockDue.value)

        autoLock.onAuthenticated()
        transfers.value = 0
        advanceTimeBy(60_000)
        assertFalse(autoLock.isUnlockDue.value)
        assertEquals(0, locks)
    }

    @Test
    fun `without the unlock, the vault locks when the transfer is over`() = runTest {
        val autoLock = autoLock()
        transfers.value = 1
        autoLock.onBackground()
        advanceTimeBy(600_000)
        autoLock.onForeground()

        transfers.value = 0
        runCurrent()

        assertEquals(1, locks)
        assertFalse(autoLock.isUnlockDue.value)
    }

    @Test
    fun `backgrounding while unlock is already due locks immediately once transfer ends`() = runTest {
        val autoLock = autoLock()
        transfers.value = 1
        autoLock.onBackground()
        advanceTimeBy(30_000)
        autoLock.onForeground()
        assertTrue(autoLock.isUnlockDue.value)
        assertEquals(0, locks)

        // Pressing Back on the lock screen must not grant another 30s grace period.
        autoLock.onBackground()
        advanceTimeBy(1_000)
        transfers.value = 0
        runCurrent()

        assertEquals(1, locks)
        assertFalse(autoLock.isUnlockDue.value)
    }

    @Test
    fun `authenticating before onForeground clears stale background timestamp`() = runTest {
        val autoLock = autoLock()
        autoLock.onBackground()
        sleptMs = 35_000
        // ConfirmDeviceCredentialActivity can deliver onAuthenticationSucceeded before onStart/onForeground.
        autoLock.onAuthenticated()
        autoLock.onForeground()

        assertEquals(0, locks)
        assertFalse(autoLock.isUnlockDue.value)
    }

    @Test
    fun `isLockedOrGraceExpired reports grace expiry synchronously before onForeground or timer`() = runTest {
        var lockEnabled = true
        val autoLock = VaultAutoLock(
            scope = backgroundScope,
            activeTransfers = transfers,
            lockVault = { locks++ },
            graceMs = 30_000,
            elapsedRealtimeMs = { testScheduler.currentTime + sleptMs },
            isLockEnabled = { lockEnabled },
        )

        assertFalse(autoLock.isLockedOrGraceExpired())
        autoLock.onBackground()
        sleptMs = 29_999
        assertFalse("Within grace window must remain accessible", autoLock.isLockedOrGraceExpired())

        sleptMs = 30_000
        assertTrue(
            "Elapsed sleep >= graceMs must report locked synchronously before onForeground runs",
            autoLock.isLockedOrGraceExpired(),
        )

        lockEnabled = false
        assertFalse("Disabled app lock must not report grace expired", autoLock.isLockedOrGraceExpired())

        lockEnabled = true
        transfers.value = 1
        autoLock.onForeground()
        assertTrue("Active transfer keeping vault covered must report locked/due", autoLock.isLockedOrGraceExpired())

        autoLock.onAuthenticated()
        assertFalse(autoLock.isLockedOrGraceExpired())
    }

    @Test
    fun `onForeground keeps grace expired while lockVault runs so background threads cannot observe a fail-open window`() = runTest {
        var expiredDuringLockVault = false
        lateinit var autoLock: VaultAutoLock
        autoLock = VaultAutoLock(
            scope = backgroundScope,
            activeTransfers = transfers,
            lockVault = {
                expiredDuringLockVault = autoLock.isLockedOrGraceExpired()
                locks++
            },
            graceMs = 30_000,
            elapsedRealtimeMs = { testScheduler.currentTime + sleptMs },
            isLockEnabled = { true },
        )

        autoLock.onBackground()
        sleptMs = 35_000
        autoLock.onForeground()

        assertEquals(1, locks)
        assertTrue(
            "isLockedOrGraceExpired() must remain true throughout lockVault() execution",
            expiredDuringLockVault,
        )
        assertFalse(autoLock.isLockedOrGraceExpired())
    }
}
