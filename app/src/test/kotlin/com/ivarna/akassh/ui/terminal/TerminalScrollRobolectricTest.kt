package com.ivarna.akassh.ui.terminal

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import com.termux.view.textselection.TextSelectionCursorController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalScrollRobolectricTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val createdSessions = mutableListOf<TerminalSession>()

    private val sent = CopyOnWriteArrayList<String>()
    private lateinit var remote: TerminalTransport.Listener
    private var shownView: TerminalView? = null
    private var singleTaps = 0
    private var touchDownTime = 0L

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

    @Test
    fun openSyncBlockThatClearsHistory_doesNotBreakTheNextFrame() {
        for (clearsHistory in listOf("\u001b[2J\u001b[3J\u001b[H", "\u001b[?1049h")) {
            val view = createViewInWindow(lines(60))
            view.topRow = -6

            // The block stays open, so the view hears nothing about it before it is drawn again.
            receive("\u001b[?2026h${clearsHistory}new")
            assertEquals(0, view.mEmulator.screen.activeTranscriptRows)
            assertEquals(-6, view.topRow)
            view.draw(Canvas())

            receive("\u001b[?2026l")
            idle(32) // drawing may have scheduled a frame, which holds back later messages
            assertEquals(0, view.topRow)
        }
    }

    @Test
    fun flingInTheAlternateBufferCoasts() {
        val view = createViewInWindow("\u001b[?1049h")

        flick(view)
        val whileDragging = sentCount(view, "\u001b[A")
        idle(3_000)

        val afterRelease = sentCount(view, "\u001b[A") - whileDragging
        assertTrue("the fling must go on after its first step, arrow keys: $afterRelease", afterRelease > 10)
    }

    @Test
    fun flingStopsWhenTheAlternateBufferOpens() {
        val view = createViewInWindow(lines(180))

        flick(view)
        idle(48)
        assertTrue("the scrollback fling must be running", isFlinging(view))
        receive("\u001b[?1049h")
        idle(3_000)

        assertEquals("arrow keys sent to the program that just opened", 0, sentCount(view, "\u001b[A"))
    }

    @Test
    fun tapThatStopsAFling_isNotATap() {
        val view = createViewInWindow(lines(180))

        flick(view)
        idle(48)
        assertTrue("the scrollback fling must be running", isFlinging(view))
        tap(view)
        val stoppedAt = view.topRow
        idle(600)
        assertFalse(isFlinging(view))
        assertNotEquals(0, stoppedAt)
        assertEquals(stoppedAt, view.topRow)
        assertEquals("stopping a fling must not open the keyboard", 0, singleTaps)

        tap(view)
        idle(600)
        assertEquals("the next tap counts again", 1, singleTaps)
    }

    @Test
    fun tapAfterACancelledSwipe_isSent() {
        val view = createViewInWindow("\u001b[?1000h\u001b[?1006h")

        touch(view, MotionEvent.ACTION_DOWN, 100f)
        for (i in 1..5) touch(view, MotionEvent.ACTION_MOVE, 100f + i * 10f)
        touch(view, MotionEvent.ACTION_CANCEL, 150f)
        idle(600)
        assertEquals(0, sentCount(view, "\u001b[<0;"))

        tap(view)
        assertEquals("press and release", 2, sentCount(view, "\u001b[<0;"))
    }

    @Test
    fun middleClickWithDrag_pastesOnce() {
        val view = createViewInWindow("")
        setClipboard("make deploy\n")

        middleButton(view, MotionEvent.ACTION_DOWN, 100f)
        for (i in 1..3) middleButton(view, MotionEvent.ACTION_MOVE, 100f + i)
        middleButton(view, MotionEvent.ACTION_UP, 103f)

        assertEquals(1, sentCount(view, "make deploy\r"))
    }

    @Test
    fun cancelledMiddleClick_pastesOnce() {
        val view = createViewInWindow("")
        setClipboard("make deploy\n")

        middleButton(view, MotionEvent.ACTION_DOWN, 100f)
        middleButton(view, MotionEvent.ACTION_CANCEL, 100f)

        assertEquals(1, sentCount(view, "make deploy\r"))
    }

    @Test
    fun middleClick_isNeitherATapNorALeftClick() {
        val view = createViewInWindow("\u001b[?1000h\u001b[?1006h")
        setClipboard("PASTED")
        // After a slow tap the gesture detector takes a release without a press for one more tap.
        touch(view, MotionEvent.ACTION_DOWN, 100f)
        idle(200)
        touch(view, MotionEvent.ACTION_UP, 100f)
        idle(600)
        val taps = singleTaps
        val clicks = sentCount(view, "\u001b[<0;")

        middleButton(view, MotionEvent.ACTION_DOWN, 100f)
        middleButton(view, MotionEvent.ACTION_UP, 100f)
        idle(600)

        assertEquals(1, sentCount(view, "PASTED"))
        assertEquals(taps, singleTaps)
        assertEquals(clicks, sentCount(view, "\u001b[<0;"))
    }

    @Test
    fun middleClickPaste_returnsToLiveScreen() {
        val view = createViewInWindow(lines(60))
        setClipboard("PASTED")
        view.topRow = -10

        middleButton(view, MotionEvent.ACTION_DOWN, 100f)
        middleButton(view, MotionEvent.ACTION_UP, 100f)
        receive("PASTED\r\n")

        assertEquals(1, sentCount(view, "PASTED"))
        assertEquals(0, view.topRow)
    }

    @Test
    fun toolbarPaste_returnsToLiveScreen() {
        val view = createViewInWindow(lines(60))
        setClipboard("PASTED")
        view.topRow = -10
        val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 18f, 60f, 0)
        view.startTextSelectionMode(event)
        event.recycle()
        assertTrue(view.isSelectingText)
        idle(400) // a selection ignores the first 300 ms of requests to end it
        val controller = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController")
            .apply { isAccessible = true }.get(view) as TextSelectionCursorController

        assertTrue(controller.actionMode.menu.performIdentifierAction(controller.ACTION_PASTE, 0))
        receive("PASTED\r\n")

        assertEquals(1, sentCount(view, "PASTED"))
        assertEquals(0, view.topRow)
    }

    @Test
    fun menuPaste_returnsToLiveScreen() {
        val view = createViewInWindow(lines(60))
        setClipboard("PASTED")
        view.topRow = -10

        assertEquals(PasteResult.PASTED, TerminalClipboard.paste(view))
        receive("PASTED\r\n")

        assertEquals(1, sentCount(view, "PASTED"))
        assertEquals(0, view.topRow)
    }

    @Test
    fun touchesThatReachTheProgram_areCountedAsInput() {
        val withMouse = createViewInWindow("\u001b[?1000h\u001b[?1006h")
        tap(withMouse)
        assertNotEquals("the tap may have moved the cursor", 0, withMouse.currentSession.userInputCount)

        val alternateScreen = createViewInWindow("\u001b[?1049h")
        flick(alternateScreen)
        assertNotEquals("arrow keys moved the cursor", 0, alternateScreen.currentSession.userInputCount)

        val shell = createViewInWindow((1..100).joinToString("") { "line-$it\r\n" })
        flick(shell)
        assertEquals("scrolling back sends nothing", 0, shell.currentSession.userInputCount)
    }

    @Test
    fun typingIsCounted_pastingIsNot() {
        val view = createViewInWindow("$ ")
        setClipboard("PASTED")
        val session = view.currentSession
        assertEquals(0, session.userInputCount)

        view.pasteFromClipboard()
        assertEquals(0, session.userInputCount)

        view.inputCodePoint('x'.code, false, false)
        assertEquals(1, session.userInputCount)
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        assertEquals(2, session.userInputCount)
    }

    @Test
    fun multipleKeyEvent_returnsToLiveScreen() {
        val view = createViewInWindow(lines(60))
        view.topRow = -10

        val event = KeyEvent(SystemClock.uptimeMillis(), "abc", KeyCharacterMap.VIRTUAL_KEYBOARD, 0)
        assertTrue(view.onKeyDown(event.keyCode, event))
        receive("abc")

        assertEquals(1, sentCount(view, "abc"))
        assertEquals(0, view.topRow)
    }

    @Test
    fun touchpadTwoFingerScroll_isAWheelNotADrag() {
        val view = createViewInWindow("\u001b[?1002h\u001b[?1006h")

        // Android 14+ sends it as a mouse with no button pressed.
        touch(view, MotionEvent.ACTION_DOWN, 100f, InputDevice.SOURCE_MOUSE)
        for (i in 1..6) touch(view, MotionEvent.ACTION_MOVE, 100f + i * 24f, InputDevice.SOURCE_MOUSE)
        touch(view, MotionEvent.ACTION_UP, 244f, InputDevice.SOURCE_MOUSE)

        assertEquals("button reports", 0, sentCount(view, "\u001b[<0;") + sentCount(view, "\u001b[<32;"))
        assertTrue("wheel reports", sentCount(view, "\u001b[<64;") > 0)
    }

    @Test
    fun releasingAMovingMouseDrag_sendsNoWheel_andEachMoveOnce() {
        val view = createViewInWindow("\u001b[?1002h\u001b[?1006h")

        mouse(view, MotionEvent.ACTION_DOWN, 100f)
        for (i in 1..6) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            mouse(view, MotionEvent.ACTION_MOVE, 100f + i * 40f)
        }
        ShadowLooper.idleMainLooper(5, TimeUnit.MILLISECONDS)
        mouse(view, MotionEvent.ACTION_UP, 340f)
        idle(600)

        assertEquals("wheel reports", 0, sentCount(view, "\u001b[<64;") + sentCount(view, "\u001b[<65;"))
        assertEquals("drag reports", 6, sentCount(view, "\u001b[<32;"))
    }

    @Test
    fun mouseButtonHeldStill_staysADragForTheProgram() {
        val view = createViewInWindow("\u001b[?1002h\u001b[?1006h")

        mouse(view, MotionEvent.ACTION_DOWN, 100f)
        idle(800) // past the long-press timeout
        for (i in 1..3) mouse(view, MotionEvent.ACTION_MOVE, 100f + i * 24f)
        mouse(view, MotionEvent.ACTION_UP, 172f)

        assertFalse("a local selection started", view.isSelectingText)
        assertEquals("drag reports", 3, sentCount(view, "\u001b[<32;"))
        assertEquals("press and release", 2, sentCount(view, "\u001b[<0;"))
    }

    @Test
    fun rightClick_sendsNothingToTheProgram() {
        val view = createViewInWindow("\u001b[?1000h\u001b[?1006h")

        touch(view, MotionEvent.ACTION_DOWN, 100f, InputDevice.SOURCE_MOUSE, MotionEvent.BUTTON_SECONDARY)
        touch(view, MotionEvent.ACTION_UP, 100f, InputDevice.SOURCE_MOUSE)
        idle(600)

        assertEquals(0, sentCount(view, "\u001b[<"))
    }

    @Test
    fun liftingTheFingersAfterAPinch_isNoClick() {
        val view = createViewInWindow("\u001b[?1000h\u001b[?1006h")

        pinch(view)
        idle(600)

        assertEquals(0, sentCount(view, "\u001b[<0;"))
    }

    @Test
    fun wheelReports_followThePointer() {
        val view = createViewInWindow("\u001b[?1000h\u001b[?1006h")

        wheel(view, 50f, 50f)
        wheel(view, 300f, 400f)

        assertEquals(3, sentCount(view, "\u001b[<65;5;3M"))
        assertEquals(3, sentCount(view, "\u001b[<65;26;17M"))
    }

    @Test
    fun horizontalWheel_doesNotScroll() {
        val view = createViewInWindow(lines(60))
        view.topRow = -20

        wheel(view, 100f, 100f, vertical = 0f, horizontal = 1f)

        assertEquals(-20, view.topRow)
    }

    @Test
    fun shiftPageUp_withMouseTracking_isOnePageOfWheelTicks() {
        val view = createViewInWindow("\u001b[?1000h\u001b[?1006h")

        view.onKeyDown(
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_UP, 0, KeyEvent.META_SHIFT_ON),
        )

        assertEquals(24 / 3, sentCount(view, "\u001b[<64;"))
    }

    private fun lines(count: Int) = (1..count).joinToString("") { "line-$it\r\n" }

    /** A view of 40 x 24 cells in a resumed activity: only there do flings, focus and the selection toolbar work. */
    private fun createViewInWindow(output: String): TerminalView {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val view = createView(columns = 40, rows = 24, output = output, written = sent, context = activity)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        val container = FrameLayout(activity)
        container.addView(view, FrameLayout.LayoutParams(40 * 12, 24 * 24))
        activity.setContentView(container)
        shownView = view
        idle(48)
        view.onScreenUpdated()
        return view
    }

    private fun idle(millis: Long) {
        for (i in 0 until millis step 16) ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
    }

    private fun receive(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        remote.onOutput(bytes, 0, bytes.size)
        ShadowLooper.idleMainLooper()
    }

    /** How often [text] was sent to the remote end by now; the marker shows that the writer thread caught up. */
    private fun sentCount(view: TerminalView, text: String): Int {
        val marker = "<end-${SystemClock.uptimeMillis()}-${sent.size}>"
        view.mTermSession.write(marker)
        val deadline = System.currentTimeMillis() + 5_000L
        while (!sent.joinToString("").contains(marker) && System.currentTimeMillis() < deadline) Thread.sleep(5)
        val all = sent.joinToString("")
        assertTrue("the writer thread must deliver the marker", all.contains(marker))
        return all.split(text).size - 1
    }

    private fun setClipboard(text: String) =
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("test", text))

    private fun isFlinging(view: TerminalView): Boolean =
        TerminalView::class.java.getDeclaredField("mFlingRunnable").apply { isAccessible = true }.get(view) != null

    private fun flick(view: TerminalView) {
        touch(view, MotionEvent.ACTION_DOWN, 100f)
        for (i in 1..6) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            touch(view, MotionEvent.ACTION_MOVE, 100f + i * 40f)
        }
        ShadowLooper.idleMainLooper(5, TimeUnit.MILLISECONDS)
        touch(view, MotionEvent.ACTION_UP, 340f)
    }

    private fun tap(view: TerminalView) {
        touch(view, MotionEvent.ACTION_DOWN, 100f)
        idle(32)
        touch(view, MotionEvent.ACTION_UP, 100f)
    }

    private fun mouse(view: TerminalView, action: Int, y: Float) = touch(
        view, action, y, InputDevice.SOURCE_MOUSE, if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_PRIMARY,
    )

    /** Two fingers that move apart around a midpoint that stays where it is. */
    private fun pinch(view: TerminalView) {
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, vararg xs: Float) {
            val pointers = Array(xs.size) { i -> MotionEvent.PointerProperties().apply { id = i } }
            val positions = Array(xs.size) { i ->
                MotionEvent.PointerCoords().apply { x = xs[i]; y = 300f; pressure = 1f; size = 1f }
            }
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, xs.size, pointers, positions,
                0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try {
                view.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, 200f)
        send(MotionEvent.ACTION_POINTER_DOWN or second, 200f, 280f)
        for (step in 1..5) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            send(MotionEvent.ACTION_MOVE, 200f - step * 10, 280f + step * 10)
        }
        send(MotionEvent.ACTION_POINTER_UP or second, 150f, 330f)
        send(MotionEvent.ACTION_UP, 150f)
    }

    private fun wheel(view: TerminalView, x: Float, y: Float, vertical: Float = -1f, horizontal: Float = 0f) {
        val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val position = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
            setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
        }
        // Android gives a wheel event the time of the last button press, 0 before any.
        val event = MotionEvent.obtain(
            0L, SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL, 1, arrayOf(pointer), arrayOf(position),
            0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE, 0,
        )
        try {
            view.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun middleButton(view: TerminalView, action: Int, y: Float) =
        touch(view, action, y, InputDevice.SOURCE_MOUSE, if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_TERTIARY)

    private fun touch(
        view: TerminalView,
        action: Int,
        y: Float,
        source: Int = InputDevice.SOURCE_TOUCHSCREEN,
        buttons: Int = 0,
    ) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchDownTime = now
        val pointer = MotionEvent.PointerProperties().apply { id = 0 }
        val position = MotionEvent.PointerCoords().apply { x = 100f; this.y = y; pressure = 1f; size = 1f }
        val event = MotionEvent.obtain(
            touchDownTime, now, action, 1, arrayOf(pointer), arrayOf(position), 0, buttons, 1f, 1f, 1, 0, source, 0,
        )
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun createView(
        columns: Int,
        rows: Int,
        output: String,
        written: CopyOnWriteArrayList<String>,
        context: Context = app,
    ): TerminalView {
        val transport = object : TerminalTransport {
            override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) { remote = listener }
            override fun write(data: ByteArray, offset: Int, length: Int) {
                written += String(data, offset, length, Charsets.UTF_8)
            }
            override fun resize(columns: Int, rows: Int) {}
            override fun close() {}
        }
        val sessionClient = object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) { shownView?.onScreenUpdated() }
            override fun onTitleChanged(changedSession: TerminalSession) {}
            override fun onSessionFinished(finishedSession: TerminalSession) {}
            override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                val clip = app.getSystemService(ClipboardManager::class.java).primaryClip ?: return
                session?.emulator?.paste(clip.getItemAt(0).text.toString())
            }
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
            override fun onSingleTapUp(e: MotionEvent?) { singleTaps++ }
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

        return TerminalView(context, null).apply {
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
