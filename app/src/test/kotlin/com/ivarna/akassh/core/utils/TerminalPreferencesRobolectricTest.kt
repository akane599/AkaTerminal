package com.ivarna.akassh.core.utils

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The font size was stored in pixels before it was stored in dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "xxhdpi")
class TerminalPreferencesRobolectricTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val prefs get() = ctx.getSharedPreferences("akassh_terminal_prefs", Context.MODE_PRIVATE)

    private fun storePixels(size: Int) {
        prefs.edit().putInt("font_size", size).commit()
    }

    @Test
    fun oldPixelSize_isConvertedOnce() {
        storePixels(48)
        assertEquals(16, TerminalPreferences.getFontSize(ctx))
        assertFalse(prefs.contains("font_size"))

        // The same backup on a phone with another density: the size is in dp now.
        RuntimeEnvironment.setQualifiers("+xxxhdpi")
        assertEquals(16, TerminalPreferences.getFontSize(ctx))
    }

    @Test
    fun oldPixelSize_staysWithinTheNewLimits() {
        storePixels(10)
        assertEquals(TerminalPreferences.FONT_MIN, TerminalPreferences.getFontSize(ctx))
    }

    @Test
    fun aNewSize_replacesTheOldPixelSize() {
        storePixels(48)
        TerminalPreferences.setFontSize(ctx, 20)
        assertEquals(20, TerminalPreferences.getFontSize(ctx))
        assertFalse(prefs.contains("font_size"))
    }
}
