package com.ivarna.akassh.ui.terminal

import android.app.Application
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** What a soft keyboard commits, from its InputConnection to the bytes for the remote end. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalImeRobolectricTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private val written = CopyOnWriteArrayList<String>()
    private lateinit var session: TerminalSession
    private lateinit var view: TerminalView
    private lateinit var ime: InputConnection

    @Before
    fun setUp() {
        val transport = object : TerminalTransport {
            override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) = Unit
            override fun write(data: ByteArray, offset: Int, length: Int) {
                written += String(data, offset, length, Charsets.UTF_8)
            }
            override fun resize(columns: Int, rows: Int) = Unit
            override fun close() = Unit
        }
        session = TerminalSession(transport, 100, stub<TerminalSessionClient>())
        session.updateSize(40, 10, 0, 0)
        val bracketedPaste = "\u001b[?2004h".toByteArray()
        session.emulator.append(bracketedPaste, bracketedPaste.size)

        view = TerminalView(ApplicationProvider.getApplicationContext<Application>(), null)
        view.setTerminalViewClient(stub<TerminalViewClient>())
        view.setTextSize(24)
        view.attachSession(session)
        view.mEmulator = session.emulator
        ime = view.onCreateInputConnection(EditorInfo())
    }

    @After
    fun tearDown() {
        session.finishIfRunning()
    }

    @Test
    fun imeCommitWithControlCharacters_isPasted() {
        ime.commitText("a\nb \u001b[201~\u009bc", 1)
        assertEquals("\u001b[200~a\rb [201~c\u001b[201~", sent())
    }

    @Test
    fun finishedCompositionWithControlCharacters_isPasted() {
        ime.setComposingText("a\nb", 1)
        ime.finishComposingText()
        assertEquals("\u001b[200~a\rb\u001b[201~", sent())
    }

    @Test
    fun imeCommitOfASingleNewline_isEnter() {
        ime.commitText("\n", 1)
        assertEquals("\r", sent())
    }

    @Test
    fun imeCommitOfASingleEscape_isTheEscapeKey() {
        ime.commitText("\u001b", 1)
        assertEquals("\u001b", sent())
    }

    @Test
    fun imeCommitOfPlainText_isTyped() {
        ime.commitText("héllo \uD83D\uDE00", 1)
        assertEquals("héllo \uD83D\uDE00", sent())
    }

    @Test
    fun imeCommitOfALoneSurrogate_isAReplacementCharacter() {
        ime.commitText("\uDE00", 1)
        ime.commitText("\uD83Da", 1)
        assertEquals("\uFFFD\uFFFDa", sent())
    }

    @Test
    fun bareModifierKey_leavesALatchedCtrlForTheNextKey() {
        var ctrlLatched = true
        view.setTerminalViewClient(
            stub<TerminalViewClient> { name ->
                if (name == "readControlKey") ctrlLatched.also { ctrlLatched = false } else null
            },
        )

        view.onKeyDown(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, KeyEvent.META_SHIFT_ON),
        )
        view.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))

        assertEquals("\u001b[1;5A", sent())
    }

    /** Everything sent so far; the marker shows that the writer thread caught up. */
    private fun sent(): String {
        val marker = "<end>"
        session.write(marker)
        val deadline = System.currentTimeMillis() + 5_000L
        while (!written.joinToString("").endsWith(marker) && System.currentTimeMillis() < deadline) Thread.sleep(5)
        val all = written.joinToString("")
        assertTrue("the writer thread must deliver the marker", all.endsWith(marker))
        return all.removeSuffix(marker)
    }

    /** [answer] may give the result of a method by its name; null leaves it to the defaults. */
    private inline fun <reified T : Any> stub(crossinline answer: (String) -> Any? = { null }): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name) ?: when (method.returnType) {
                Boolean::class.javaPrimitiveType -> method.name == "isTerminalViewSelected"
                Float::class.javaPrimitiveType -> args[0]
                else -> null
            }
        } as T
}
