package com.ivarna.akassh.core.utils

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryPreferencesTest {

    private val ctx = FakePrefsContext()

    @Test
    fun defaults_favourTheBattery() {
        assertEquals(MoshBackgroundMode.ECO, BatteryPreferences.getMoshBackgroundMode(ctx))
        assertEquals(45, BatteryPreferences.getSshKeepAliveSeconds(ctx))
        assertEquals(0, BatteryPreferences.getSshBackgroundKeepAliveSeconds(ctx))
        assertTrue(BatteryPreferences.isAutoReconnectForeground(ctx))
        assertFalse(BatteryPreferences.isBiometricLockEnabled(ctx))
    }

    @Test
    fun everySetting_roundTrips() {
        MoshBackgroundMode.entries.forEach {
            BatteryPreferences.setMoshBackgroundMode(ctx, it)
            assertEquals(it, BatteryPreferences.getMoshBackgroundMode(ctx))
        }
        BatteryPreferences.setSshKeepAliveSeconds(ctx, 30)
        BatteryPreferences.setSshBackgroundKeepAliveSeconds(ctx, 300)
        BatteryPreferences.setAutoReconnectForeground(ctx, false)
        BatteryPreferences.setBiometricLockEnabled(ctx, true)
        assertEquals(30, BatteryPreferences.getSshKeepAliveSeconds(ctx))
        assertEquals(300, BatteryPreferences.getSshBackgroundKeepAliveSeconds(ctx))
        assertFalse(BatteryPreferences.isAutoReconnectForeground(ctx))
        assertTrue(BatteryPreferences.isBiometricLockEnabled(ctx))
    }

    @Test
    fun negativeKeepAlive_meansOff() {
        BatteryPreferences.setSshKeepAliveSeconds(ctx, -5)
        BatteryPreferences.setSshBackgroundKeepAliveSeconds(ctx, -5)
        assertEquals(0, BatteryPreferences.getSshKeepAliveSeconds(ctx))
        assertEquals(0, BatteryPreferences.getSshBackgroundKeepAliveSeconds(ctx))
    }

    @Test
    fun unknownStoredMoshMode_fallsBackToEco() {
        ctx.getSharedPreferences("akassh_battery_prefs", Context.MODE_PRIVATE)
            .edit().putString("mosh_background_mode", "TURBO").apply()
        assertEquals(MoshBackgroundMode.ECO, BatteryPreferences.getMoshBackgroundMode(ctx))
    }
}
