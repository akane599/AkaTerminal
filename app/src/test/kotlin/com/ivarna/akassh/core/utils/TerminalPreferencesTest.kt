package com.ivarna.akassh.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalPreferencesTest {

    private val ctx = FakePrefsContext()

    @Test
    fun fontSize_unset_usesTheDefault() {
        assertEquals(TerminalPreferences.FONT_DEFAULT, TerminalPreferences.getFontSize(ctx))
    }

    @Test
    fun fontSize_roundTripsWithinItsLimits() {
        TerminalPreferences.setFontSize(ctx, 18)
        assertEquals(18, TerminalPreferences.getFontSize(ctx))
        TerminalPreferences.setFontSize(ctx, 1)
        assertEquals(TerminalPreferences.FONT_MIN, TerminalPreferences.getFontSize(ctx))
        TerminalPreferences.setFontSize(ctx, 500)
        assertEquals(TerminalPreferences.FONT_MAX, TerminalPreferences.getFontSize(ctx))
    }

    @Test
    fun extraKeys_shownByDefault_andRoundTrip() {
        assertTrue(TerminalPreferences.isExtraKeysEnabled(ctx))
        TerminalPreferences.setExtraKeysEnabled(ctx, false)
        assertFalse(TerminalPreferences.isExtraKeysEnabled(ctx))
    }

    @Test
    fun keyRepeatAccelerated_unset_defaultsToConstantSpeed() {
        assertFalse(TerminalPreferences.isKeyRepeatAccelerated(ctx))
    }

    @Test
    fun keyRepeatAccelerated_roundTrips() {
        TerminalPreferences.setKeyRepeatAccelerated(ctx, true)
        assertTrue(TerminalPreferences.isKeyRepeatAccelerated(ctx))
        TerminalPreferences.setKeyRepeatAccelerated(ctx, false)
        assertFalse(TerminalPreferences.isKeyRepeatAccelerated(ctx))
    }
}
