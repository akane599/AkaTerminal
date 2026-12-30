package com.ivarna.akassh.core.power

import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.utils.MoshBackgroundMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPolicyTest {

    private val backgroundStates = mapOf(
        MoshBackgroundMode.ECO to MoshPowerState.BACKGROUND_ECO,
        MoshBackgroundMode.NAT_KEEPALIVE_60S to MoshPowerState.BACKGROUND_NAT_60S,
        MoshBackgroundMode.ALWAYS_ACTIVE to MoshPowerState.BACKGROUND_ALWAYS,
    )

    @Test
    fun `a visible app on a lit screen is in the foreground, whatever the background mode`() {
        for (mode in MoshBackgroundMode.entries) {
            for (isWakeLockHeld in listOf(false, true)) {
                assertEquals(
                    MoshPowerState.FOREGROUND,
                    PowerPolicy.effectiveMoshPowerState(true, true, mode, isWakeLockHeld),
                )
            }
        }
        assertFalse(PowerPolicy.isEffectivelyInBackground(true, true))
    }

    @Test
    fun `everything else follows the background mode, a dark screen over a visible app included`() {
        assertEquals(MoshBackgroundMode.entries.toSet(), backgroundStates.keys)
        for ((isAppForeground, isScreenOn) in listOf(true to false, false to true, false to false)) {
            assertTrue(PowerPolicy.isEffectivelyInBackground(isAppForeground, isScreenOn))
            for ((mode, state) in backgroundStates) {
                assertEquals(
                    state,
                    PowerPolicy.effectiveMoshPowerState(isAppForeground, isScreenOn, mode, isWakeLockHeld = false),
                )
            }
        }
    }

    @Test
    fun heldWakeLock_keepsMoshActiveInTheBackground() {
        for ((isAppForeground, isScreenOn) in listOf(true to false, false to true, false to false)) {
            for (mode in MoshBackgroundMode.entries) {
                assertEquals(
                    MoshPowerState.BACKGROUND_ALWAYS,
                    PowerPolicy.effectiveMoshPowerState(isAppForeground, isScreenOn, mode, isWakeLockHeld = true),
                )
            }
        }
    }
}
