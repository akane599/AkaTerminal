package com.ivarna.akassh.ui.terminal

import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalScrollRobolectricTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val createdSessions = mutableListOf<TerminalSession>()

    @After
    fun tearDown() {
        createdSessions.forEach { runCatching { it.finishIfRunning() } }
        createdSessions.clear()
    }

    @Test
    fun stickyViewport_staysPinnedWhileOutputStreams_andSnapsToBottomOnInput() {
        val written = CopyOnWriteArrayList<String>()
        val initialLines = (1..30).joinToString("") { "line-$it\r\n" }
        val view = createView(columns = 40, rows = 10, output = initialLines, written = written)
        // Flush initial output's scroll counter just as a live session does before the user scrolls.
        view.onScreenUpdated()

        val reportedTopRows = mutableListOf<Int>()
        view.setOnTopRowChangedListener { reportedTopRows += it }

        // Scroll up 6 rows into local scrollback.
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        try {
            val doScroll = TerminalView::class.java.getDeclaredMethod("doScroll", MotionEvent::class.java, Int::class.java)
                .apply { isAccessible = true }
            doScroll.invoke(view, ev, -6)
        } finally {
            ev.recycle()
        }
        assertEquals(-6, view.topRow)
        assertEquals(-6, reportedTopRows.last())

        // Stream 2 more lines (e.g. AI CLI spinner or token stream): viewport stays pinned, shifted by 2 rows.
        val more = "stream-1\r\nstream-2\r\n".toByteArray(Charsets.UTF_8)
        view.mEmulator.append(more, more.size)
        view.onScreenUpdated()
        assertEquals(-8, view.topRow)

        // User types a character: immediately snaps back to live bottom (topRow == 0).
        view.inputCodePoint('x'.code, false, false)
        assertEquals(0, view.topRow)
        assertEquals(0, reportedTopRows.last())
    }

    @Test
    fun dec1003MouseTracking_enablesMouseWheelScrollAtThreeRowsPerTick() {
        val written = CopyOnWriteArrayList<String>()
        // Enable DECSET 1003 (any-event mouse, used by tmux/Bubbletea/Ratatui/AI CLIs) + 1006 SGR encoding.
        val view = createView(
            columns = 40,
            rows = 12,
            output = "\u001b[?1003h\u001b[?1006h",
            written = written,
        )
        assertTrue("DECSET 1003 must activate isMouseTrackingActive()", view.mEmulator.isMouseTrackingActive())

        // Dragging 9 rows vertically (9 * 24px = 216px) should produce 3 wheel ticks (1 per 3 rows), not 9.
        val gestureField = TerminalView::class.java.getDeclaredField("mGestureRecognizer").apply { isAccessible = true }
        val recognizer = gestureField.get(view)
        val listenerField = recognizer.javaClass.getDeclaredField("mListener").apply { isAccessible = true }
        val listener = listenerField.get(recognizer)
        val onScroll = listener.javaClass
            .getMethod("onScroll", MotionEvent::class.java, Float::class.java, Float::class.java)
            .apply { isAccessible = true }

        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 60f, 120f, 0)
        try {
            onScroll.invoke(listener, ev, 0f, -216f)
        } finally {
            ev.recycle()
        }

        val deadline = System.currentTimeMillis() + 2_000L
        while (written.joinToString("").split("\u001b[<64;").size - 1 < 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        val payload = written.joinToString("")
        val wheelUpCount = payload.split("\u001b[<64;").size - 1
        assertEquals("9 rows dragged should send 3 wheel-up ticks (3 rows/tick), got: $payload", 3, wheelUpCount)
    }

    @Test
    fun touchDownDuringActiveFling_stopsFlingAndSuppressesSpuriousMouseClick() {
        val written = CopyOnWriteArrayList<String>()
        val view = createView(
            columns = 40,
            rows = 12,
            output = "\u001b[?1003h\u001b[?1006h",
            written = written,
        )

        val gestureField = TerminalView::class.java.getDeclaredField("mGestureRecognizer").apply { isAccessible = true }
        val recognizer = gestureField.get(view)
        val listenerField = recognizer.javaClass.getDeclaredField("mListener").apply { isAccessible = true }
        val listener = listenerField.get(recognizer)
        val onFling = listener.javaClass
            .getMethod("onFling", MotionEvent::class.java, Float::class.java, Float::class.java)
            .apply { isAccessible = true }
        val onDown = listener.javaClass
            .getMethod("onDown", Float::class.java, Float::class.java)
            .apply { isAccessible = true }
        val onUp = listener.javaClass
            .getMethod("onUp", MotionEvent::class.java)
            .apply { isAccessible = true }
        val scrollerField = TerminalView::class.java.getDeclaredField("mScroller").apply { isAccessible = true }
        val scroller = scrollerField.get(view) as android.widget.Scroller

        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 60f, 120f, 0)
        try {
            onFling.invoke(listener, ev, 0f, 4000f)
            assertFalse("Fling should start scroller", scroller.isFinished)

            // User taps to stop the fling, then lifts finger.
            onDown.invoke(listener, 60f, 120f)
            assertTrue("Touching down must immediately stop active fling", scroller.isFinished)
            onUp.invoke(listener, ev)
        } finally {
            ev.recycle()
        }

        Thread.sleep(50)
        val payload = written.joinToString("")
        assertFalse("Stopping a fling must not emit a mouse left-click, got: $payload", payload.contains("\u001b[<0;"))
    }

    private fun createView(
        columns: Int,
        rows: Int,
        output: String,
        written: CopyOnWriteArrayList<String>,
    ): TerminalView {
        val transport = object : TerminalTransport {
            override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) {}
            override fun write(data: ByteArray, offset: Int, length: Int) {
                written += String(data, offset, length, Charsets.UTF_8)
            }
            override fun resize(columns: Int, rows: Int) {}
            override fun close() {}
        }
        val sessionClient = object : TerminalSessionClient {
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
        val viewClient = object : TerminalViewClient {
            override fun onScale(scale: Float): Float = scale
            override fun onSingleTapUp(e: MotionEvent?) {}
            override fun shouldBackButtonBeMappedToEscape(): Boolean = false
            override fun shouldEnforceCharBasedInput(): Boolean = false
            override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
            override fun isTerminalViewSelected(): Boolean = true
            override fun copyModeChanged(copyMode: Boolean) {}
            override fun onKeyDown(keyCode: Int, e: android.view.KeyEvent?, session: TerminalSession?): Boolean = false
            override fun onKeyUp(keyCode: Int, e: android.view.KeyEvent?): Boolean = false
            override fun onLongPress(event: MotionEvent?): Boolean = false
            override fun readControlKey(): Boolean = false
            override fun readAltKey(): Boolean = false
            override fun readShiftKey(): Boolean = false
            override fun readFnKey(): Boolean = false
            override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean = false
            override fun onEmulatorSet() {}
            override fun logError(tag: String?, message: String?) {}
            override fun logWarn(tag: String?, message: String?) {}
            override fun logInfo(tag: String?, message: String?) {}
            override fun logDebug(tag: String?, message: String?) {}
            override fun logVerbose(tag: String?, message: String?) {}
            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
            override fun logStackTrace(tag: String?, e: Exception?) {}
        }
        val session = TerminalSession(transport, 100, sessionClient)
        createdSessions += session
        session.updateSize(columns, rows, 0, 0)
        val bytes = output.toByteArray(Charsets.UTF_8)
        session.emulator.append(bytes, bytes.size)

        return TerminalView(app, null).apply {
            setTerminalViewClient(viewClient)
            setTextSize(24)
            val renderer = mRenderer
            renderer.javaClass.getDeclaredField("mFontWidth").apply { isAccessible = true }.setFloat(renderer, 12f)
            renderer.javaClass.getDeclaredField("mFontLineSpacing").apply { isAccessible = true }.setInt(renderer, 24)
            renderer.javaClass.getDeclaredField("mFontLineSpacingAndAscent").apply { isAccessible = true }.setInt(renderer, 0)
            attachSession(session)
            mEmulator = session.emulator
        }
    }
}
