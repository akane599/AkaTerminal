package com.ivarna.akassh.ui.screens

import com.ivarna.akassh.core.utils.TerminalPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchedFontSizeTest {

    @Test
    fun aPinchAlwaysChangesTheSize() {
        for (size in TerminalPreferences.FONT_MIN..TerminalPreferences.FONT_MAX) {
            if (size < TerminalPreferences.FONT_MAX) assertTrue("$size", pinchedFontSize(size, 1.11f) > size)
            if (size > TerminalPreferences.FONT_MIN) assertTrue("$size", pinchedFontSize(size, 0.89f) < size)
        }
    }

    @Test
    fun aPinchStaysWithinTheLimits() {
        assertEquals(TerminalPreferences.FONT_MAX, pinchedFontSize(20, 5f))
        assertEquals(TerminalPreferences.FONT_MIN, pinchedFontSize(20, 0.1f))
        assertEquals(18, pinchedFontSize(12, 1.5f))
    }
}
