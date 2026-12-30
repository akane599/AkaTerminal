package com.ivarna.akassh.ui.terminal

import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [TerminalKeyCodes.SPECIAL_KEY_CODES] and [TerminalKeyInjector.injectKey] dispatch
 * against a real [TerminalView] backed by a recording [TerminalViewClient].
 */
class TerminalKeyCodesTest {

    private val requiredSpecialKeys = listOf(
        "ESC", "TAB", "ENTER", "BKSP", "DEL",
        "UP", "DOWN", "LEFT", "RIGHT",
        "HOME", "END", "PGUP", "PGDN", "INS",
        "F1", "F2", "F3", "F4", "F5", "F6",
        "F7", "F8", "F9", "F10", "F11", "F12",
    )

    private class RecordingTerminalViewClient : TerminalViewClient {
        val keyDownEvents = mutableListOf<Pair<Int, KeyEvent>>()
        val keyUpEvents = mutableListOf<Pair<Int, KeyEvent>>()
        val codePoints = mutableListOf<Pair<Int, Boolean>>()

        override fun onScale(scale: Float): Float = scale
        override fun onSingleTapUp(e: MotionEvent?) {}
        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = false
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) {}

        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession?): Boolean {
            keyDownEvents += keyCode to e
            return true
        }

        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean {
            keyUpEvents += keyCode to e
            return true
        }

        override fun onLongPress(event: MotionEvent?): Boolean = false
        override fun readControlKey(): Boolean = false
        override fun readAltKey(): Boolean = false
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
            codePoints += codePoint to ctrlDown
            return true
        }

        override fun onEmulatorSet() {}
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }

    private class NoopOutput : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }

    private object NoopSessionClient : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {}
        override fun onTitleChanged(changedSession: TerminalSession) {}
        override fun onSessionFinished(finishedSession: TerminalSession) {}
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
        override fun onPasteTextFromClipboard(session: TerminalSession?) {}
        override fun onBell(session: TerminalSession) {}
        override fun onColorsChanged(session: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }

    private object NoopTransport : TerminalTransport {
        override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) {}
        override fun write(data: ByteArray, offset: Int, length: Int) {}
        override fun resize(columns: Int, rows: Int) {}
        override fun close() {}
    }

    private fun newTerminalView(client: RecordingTerminalViewClient): TerminalView {
        val accessibilityManager = AccessibilityManager::class.java
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance()
        val stubContext = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.ACCESSIBILITY_SERVICE) accessibilityManager else null
        }
        return TerminalView(stubContext, null).apply {
            setTerminalViewClient(client)
            mTermSession = TerminalSession(NoopTransport, 100, NoopSessionClient)
            mEmulator = TerminalEmulator(NoopOutput(), 80, 24, 100, NoopSessionClient)
        }
    }

    @Test
    fun everySpecialKey_presentInMap() {
        requiredSpecialKeys.forEach { key ->
            assertNotNull("missing SPECIAL_KEY_CODES entry: $key", TerminalKeyCodes.SPECIAL_KEY_CODES[key])
        }
        assertEquals(
            "unexpected extra/missing special keys",
            requiredSpecialKeys.toSet(),
            TerminalKeyCodes.SPECIAL_KEY_CODES.keys,
        )
    }

    @Test
    fun specialKeyCodes_matchAndroidKeyEventConstants() {
        assertEquals(KeyEvent.KEYCODE_ESCAPE, TerminalKeyCodes.SPECIAL_KEY_CODES["ESC"])
        assertEquals(KeyEvent.KEYCODE_TAB, TerminalKeyCodes.SPECIAL_KEY_CODES["TAB"])
        assertEquals(KeyEvent.KEYCODE_ENTER, TerminalKeyCodes.SPECIAL_KEY_CODES["ENTER"])
        assertEquals(KeyEvent.KEYCODE_DEL, TerminalKeyCodes.SPECIAL_KEY_CODES["BKSP"])
        assertEquals(KeyEvent.KEYCODE_FORWARD_DEL, TerminalKeyCodes.SPECIAL_KEY_CODES["DEL"])
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, TerminalKeyCodes.SPECIAL_KEY_CODES["UP"])
        assertEquals(KeyEvent.KEYCODE_DPAD_DOWN, TerminalKeyCodes.SPECIAL_KEY_CODES["DOWN"])
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, TerminalKeyCodes.SPECIAL_KEY_CODES["LEFT"])
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, TerminalKeyCodes.SPECIAL_KEY_CODES["RIGHT"])
        assertEquals(KeyEvent.KEYCODE_MOVE_HOME, TerminalKeyCodes.SPECIAL_KEY_CODES["HOME"])
        assertEquals(KeyEvent.KEYCODE_MOVE_END, TerminalKeyCodes.SPECIAL_KEY_CODES["END"])
        assertEquals(KeyEvent.KEYCODE_PAGE_UP, TerminalKeyCodes.SPECIAL_KEY_CODES["PGUP"])
        assertEquals(KeyEvent.KEYCODE_PAGE_DOWN, TerminalKeyCodes.SPECIAL_KEY_CODES["PGDN"])
        assertEquals(KeyEvent.KEYCODE_INSERT, TerminalKeyCodes.SPECIAL_KEY_CODES["INS"])
        assertEquals(KeyEvent.KEYCODE_F1, TerminalKeyCodes.SPECIAL_KEY_CODES["F1"])
        assertEquals(KeyEvent.KEYCODE_F12, TerminalKeyCodes.SPECIAL_KEY_CODES["F12"])
    }

    @Test
    fun printableSymbols_notInSpecialMap() {
        listOf("/", "\\", "|", "~", "-", "_").forEach { sym ->
            assertNull("printable must use inputCodePoint path: $sym", TerminalKeyCodes.SPECIAL_KEY_CODES[sym])
        }
    }

    @Test
    fun injectKey_nullView_doesNotThrow() {
        // Fail path: no TerminalView attached — must be a no-op.
        TerminalKeyInjector.injectKey(null, "ESC", ctrl = false, alt = false, shift = false)
        TerminalKeyInjector.injectKey(null, "ENTER", ctrl = true, alt = false, shift = false)
        TerminalKeyInjector.injectKey(null, "/", ctrl = false, alt = false, shift = false)
        TerminalKeyInjector.injectKey(null, "F5", ctrl = false, alt = true, shift = true)
    }

    @Test
    fun injectKey_dispatchesSpecialKeysToKeyDownAndKeyUp() {
        val client = RecordingTerminalViewClient()
        val view = newTerminalView(client)

        val cases = listOf(
            "ESC" to KeyEvent.KEYCODE_ESCAPE,
            "TAB" to KeyEvent.KEYCODE_TAB,
            "ENTER" to KeyEvent.KEYCODE_ENTER,
            "BKSP" to KeyEvent.KEYCODE_DEL,
            "LEFT" to KeyEvent.KEYCODE_DPAD_LEFT,
            "F1" to KeyEvent.KEYCODE_F1,
            "F12" to KeyEvent.KEYCODE_F12,
        )
        for ((key, expectedCode) in cases) {
            client.keyDownEvents.clear()
            client.keyUpEvents.clear()
            client.codePoints.clear()
            TerminalKeyInjector.injectKey(view, key, ctrl = true, alt = false, shift = true)
            assertEquals("onKeyDown for $key", listOf(expectedCode), client.keyDownEvents.map { it.first })
            assertEquals("onKeyUp for $key", listOf(expectedCode), client.keyUpEvents.map { it.first })
            assertTrue("special key $key must not call inputCodePoint", client.codePoints.isEmpty())
        }
    }

    @Test
    fun injectKey_dispatchesPrintableKeysToInputCodePoint() {
        val client = RecordingTerminalViewClient()
        val view = newTerminalView(client)

        for (sym in listOf("/", "|", "~", "-", "_", "\\", "C")) {
            client.keyDownEvents.clear()
            client.keyUpEvents.clear()
            client.codePoints.clear()
            TerminalKeyInjector.injectKey(view, sym, ctrl = false, alt = false, shift = false)
            assertEquals("codePoint for $sym", listOf(sym.codePointAt(0) to false), client.codePoints)
            assertTrue("printable $sym must not call onKeyDown", client.keyDownEvents.isEmpty())
            assertTrue("printable $sym must not call onKeyUp", client.keyUpEvents.isEmpty())
        }

        // Ctrl modifier is forwarded to inputCodePoint, and multi-char input iterates code points.
        client.codePoints.clear()
        TerminalKeyInjector.injectKey(view, "c", ctrl = true, alt = false, shift = false)
        assertEquals(listOf('c'.code to true), client.codePoints)

        client.codePoints.clear()
        TerminalKeyInjector.injectKey(view, "ab", ctrl = false, alt = true, shift = false)
        assertEquals(listOf('a'.code to false, 'b'.code to false), client.codePoints)
    }

    @Test
    fun injectKey_dispatchesClearLineAndDeleteWordMacrosThroughInputCodePoint() {
        val client = RecordingTerminalViewClient()
        val view = newTerminalView(client)

        TerminalKeyInjector.injectKey(null, TerminalExtraKeysLayout.CLEAR_LINE, ctrl = false, alt = false, shift = false)
        TerminalKeyInjector.injectKey(null, TerminalExtraKeysLayout.WORD_DEL, ctrl = false, alt = false, shift = false)

        TerminalKeyInjector.injectKey(view, TerminalExtraKeysLayout.CLEAR_LINE, ctrl = false, alt = true, shift = false)
        assertEquals(listOf('e'.code to true, 'u'.code to true), client.codePoints)
        assertTrue(client.keyDownEvents.isEmpty())
        assertTrue(client.keyUpEvents.isEmpty())

        client.codePoints.clear()
        TerminalKeyInjector.injectKey(view, TerminalExtraKeysLayout.WORD_DEL, ctrl = false, alt = false, shift = false)
        assertEquals(listOf('w'.code to true), client.codePoints)
        assertTrue(client.keyDownEvents.isEmpty())
        assertTrue(client.keyUpEvents.isEmpty())
    }
}
