package com.ivarna.akassh.ui.screens

import android.view.inputmethod.EditorInfo
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.ivarna.akassh.core.terminal.SessionConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalComposeBarTest : TerminalScreenHarness() {

    private val field get() = compose.onNode(hasSetTextAction())

    private fun toggleBar() = compose.onNodeWithContentDescription("Command input bar").performClick()

    private fun typeDraft(text: String) {
        toggleBar()
        field.performTextInput(text)
        field.assertIsFocused()
    }

    /** What a keyboard app types into whatever has the focus. */
    private fun commitFromIme(text: String) = compose.runOnUiThread {
        checkNotNull(checkNotNull(focusedView).onCreateInputConnection(EditorInfo())).commitText(text, 1)
    }

    @Test
    fun autoReconnect_leavesTheFocusInTheComposeBar() {
        openConnected()
        typeDraft("explain ")
        shells[0].drop()
        pumpUntil { !tab.session.isRunning }

        compose.runOnUiThread { registry.onForegroundReturn(app) }
        pumpUntil { shells.size == 2 && tab.connectionState == SessionConnectionState.CONNECTED }

        field.assertIsFocused()
        commitFromIme("reboot\n")
        Thread.sleep(200)
        assertEquals("", shells[1].received)
        assertSame("the view must show the new session", tab.session, terminal.currentSession)
    }

    @Test
    fun reconnect_keepsTheFocusOfTheTerminal() {
        openConnected()
        assertSame(terminal, focusedView)
        compose.runOnUiThread { registry.reconnectSession(app, tab.id) }
        pumpUntil { shells.size == 2 && tab.connectionState == SessionConnectionState.CONNECTED }

        assertSame(terminal, focusedView)
        commitFromIme("ls\n")
        pumpUntil { shells[1].received == "ls<CR>" }
    }

    @Test
    fun reconnectFromTheDrawer_givesTheTerminalTheFocus() {
        openConnected()
        compose.onNodeWithContentDescription("Sessions and options").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("web") and isSelected()).performTouchInput { longClick() }
        compose.onNodeWithText("Reconnect").performClick()
        pumpUntil { shells.size == 2 && tab.connectionState == SessionConnectionState.CONNECTED }
        assertSame(terminal, focusedView)
    }
}
