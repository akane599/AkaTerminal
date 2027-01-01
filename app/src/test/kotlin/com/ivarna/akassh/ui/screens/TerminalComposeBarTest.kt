package com.ivarna.akassh.ui.screens

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.terminal.SessionConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalComposeBarTest : TerminalScreenHarness() {

    private val field get() = compose.onNode(hasSetTextAction())
    private val isBarOpen: Boolean
        get() = compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()

    private fun toggleBar() = compose.onNodeWithContentDescription("Command input bar").performClick()

    private fun typeDraft(text: String) {
        toggleBar()
        field.performTextInput(text)
        field.assertIsFocused()
    }

    /** What a keyboard app types into whatever has the focus. */
    private fun commitFromIme(text: String) {
        compose.waitForIdle()
        compose.runOnUiThread {
            checkNotNull(checkNotNull(focusedView).onCreateInputConnection(EditorInfo())).commitText(text, 1)
        }
    }

    private fun press(keyCode: Int, meta: Int = 0) {
        compose.waitForIdle()
        compose.runOnUiThread {
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                // With Ctrl a real key map has no character for a key; Robolectric's has.
                val event = object : KeyEvent(0, 0, action, keyCode, 0, meta) {
                    override fun getUnicodeChar() = 0
                }
                compose.activity.dispatchKeyEvent(event)
            }
        }
        compose.waitForIdle()
    }

    /** Leaves for another screen or the app lock, and comes back. */
    private fun leaveAndReturn() {
        shown = false
        compose.waitForIdle()
        shown = true
        compose.waitForIdle()
    }

    @Test
    fun send_deliversTheTextWithEnter() {
        openConnected()
        typeDraft("uptime")
        compose.onNodeWithContentDescription("Send with Enter").performClick()
        pumpUntil { shells.single().received == "uptime<CR>" }
        field.assertTextContains("")
    }

    @Test
    fun insert_deliversTheTextWithoutEnter() {
        openConnected()
        typeDraft("uptime")
        compose.onNodeWithContentDescription("Send with Enter").performTouchInput { longClick() }
        pumpUntil { shells.single().received.isNotEmpty() }
        Thread.sleep(200) // Longer than the pause before Enter.
        assertEquals("uptime", shells.single().received)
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

    @Test
    fun draftSurvivesLeavingTheScreen() {
        openConnected()
        typeDraft("a long prompt")
        leaveAndReturn()
        assertTrue("the bar must still be open", isBarOpen)
        field.assertIsFocused()
        field.assertTextContains("a long prompt")
        commitFromIme(", longer")
        field.assertTextContains("a long prompt, longer")

        compose.onNodeWithContentDescription("Clear input").performClick()
        leaveAndReturn()
        compose.onNodeWithContentDescription("Restore", substring = true).performClick()
        commitFromIme(" still")
        field.assertTextContains("a long prompt, longer still")
    }

    @Test
    fun draftSurvivesAReconnect() {
        openConnected()
        typeDraft("a long prompt")
        compose.runOnUiThread { registry.reconnectSession(app, tab.id) }
        pumpUntil { shells.size == 2 && tab.connectionState == SessionConnectionState.CONNECTED }
        field.assertTextContains("a long prompt")
    }

    @Test
    fun draftIsDroppedWithItsSession() {
        openConnected()
        typeDraft("a secret")
        // As the notification's Exit does, also while another screen is shown.
        shown = false
        compose.waitForIdle()
        compose.runOnUiThread {
            registry.closeAll(app)
            registry.openSession(app, host("web"))
        }
        shown = true
        compose.waitForIdle()
        assertTrue("the bar must be closed again", !isBarOpen)
        toggleBar()
        field.assertTextContains("")
    }

    @Test
    fun eachTabHasItsOwnDraft() {
        openConnected()
        typeDraft("for the first")
        compose.runOnUiThread { registry.openSession(app, host("web")) }
        compose.waitForIdle()
        field.assertTextContains("")
        compose.runOnUiThread { registry.switchSession(0) }
        compose.waitForIdle()
        field.assertTextContains("for the first")
        assertSame("the terminal of the new tab has the focus", terminal, focusedView)
        field.performSemanticsAction(SemanticsActions.RequestFocus)
        commitFromIme(" tab")
        field.assertTextContains("for the first tab")
    }

    @Test
    fun undoInOneTab_doesNotBringBackTheDraftOfAnother() {
        openConnected()
        typeDraft("for the first")
        press(KeyEvent.KEYCODE_DPAD_LEFT) // Moving the cursor puts the text into the undo history.
        compose.runOnUiThread { registry.openSession(app, host("web")) }
        compose.waitForIdle()
        field.performSemanticsAction(SemanticsActions.RequestFocus)
        field.performTextInput("second")
        repeat(3) {
            press(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
            field.assertTextContains("")
        }
    }

    @Test
    fun sendWhileConnecting_keepsTheDraft() {
        connectGate = CountDownLatch(1)
        connectFails = true
        open()
        typeDraft("a long prompt")
        compose.onNodeWithContentDescription("Send with Enter").performClick()
        connectGate.countDown()
        pumpUntil { tab.connectionState == SessionConnectionState.DISCONNECTED }
        field.assertTextContains("a long prompt")

        connectFails = false
        compose.runOnUiThread { registry.reconnectSession(app, tab.id) }
        pumpUntil { tab.connectionState == SessionConnectionState.CONNECTED }
        compose.onNodeWithContentDescription("Send with Enter").performClick()
        pumpUntil { shells.last().received == "a long prompt<CR>" }
    }

    @Test
    fun sentText_canBeRestored() {
        openConnected()
        typeDraft("a long prompt")
        compose.onNodeWithContentDescription("Send with Enter").performClick()
        compose.onNodeWithContentDescription("Restore", substring = true).performClick()
        field.assertTextContains("a long prompt")
        commitFromIme(" again")
        field.assertTextContains("a long prompt again")
    }
}
