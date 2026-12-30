package com.ivarna.akassh.ui.screens

import android.content.ClipboardManager
import com.ivarna.akassh.core.utils.TerminalPreferences
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalScreenTest : TerminalScreenHarness() {

    private fun print(text: String) = compose.runOnUiThread {
        val bytes = text.toByteArray()
        tab.session.emulator.append(bytes, bytes.size)
    }

    @Test
    fun copyScreenAndSelectText_keepLineBreaksOfFullWidthRows() {
        openConnected()
        val columns = tab.session.emulator.mColumns
        val first = "rm -r /tmp/".padEnd(columns, 'a')
        val second = "ls -l /tmp/".padEnd(columns, 'b')
        print("$first\r\n$second\r\nend")

        compose.runOnUiThread { TerminalClipboard.copyVisibleScreen(terminal, app) }
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals("$first\n$second\nend", clip?.getItemAt(0)?.text?.toString())
        assertEquals("$first\n$second\nend", TerminalClipboard.selectableOutput(terminal))
    }

    @Test
    @Config(sdk = [34], qualifiers = "xxhdpi")
    fun fontSize_isAppliedInDp() {
        openConnected()
        val size = terminal.mRenderer.javaClass.getDeclaredField("mTextSize")
            .apply { isAccessible = true }
            .getInt(terminal.mRenderer)
        assertEquals(TerminalPreferences.FONT_DEFAULT * 3, size)
    }
}
