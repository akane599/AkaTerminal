package com.ivarna.akassh.ui.screens

import android.content.ClipboardManager
import android.graphics.Insets
import android.graphics.Rect
import android.os.SystemClock
import android.view.DisplayCutout
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.terminal.SessionConnectionState
import com.ivarna.akassh.core.utils.TerminalPreferences
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import com.ivarna.akassh.ui.theme.AkaSshTheme
import com.termux.view.TerminalView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import java.time.Duration
import java.util.concurrent.TimeUnit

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

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-mdpi")
    fun landscape_keepsClearOfTheNavigationBarAndTheCutout() {
        openConnected()
        val root = compose.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val width = root.width
        val insets = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 48, 0))
            .setDisplayCutout(DisplayCutout(Insets.of(40, 0, 0, 0), Rect(0, 150, 40, 210), null, null, null))
            .build()
        compose.runOnUiThread { root.dispatchApplyWindowInsets(insets) }
        compose.waitForIdle()

        val left = IntArray(2).also { terminal.getLocationInWindow(it) }[0]
        assertEquals("terminal", 40 to width - 48, left to left + terminal.width)
        val paste = compose.onNodeWithContentDescription("Paste").fetchSemanticsNode().boundsInWindow
        assertTrue("Paste at $paste", paste.right <= width - 48)

        // The Back gesture starts at the edge of the window, not where the terminal begins.
        val excluded = generateSequence(terminal.parent) { it.parent }.filterIsInstance<View>()
            .flatMap { it.systemGestureExclusionRects }.single()
        assertEquals(0 to 60, excluded.left to excluded.right)
    }

    /** In the strip for the drawer, as EDGE_ZONE_ALIGNMENT and EDGE_ZONE_HEIGHT place it. */
    private val drawersEdge: Pair<Float, Float>
        get() {
            val density = app.resources.displayMetrics.density
            val (left, top) = IntArray(2).also { terminal.getLocationInWindow(it) }
            return left + 8 * density to top + 0.75f * (terminal.height - 192 * density) + 96 * density
        }

    @Test
    fun scrollOnTheDrawersEdge_scrollsTheTerminal() {
        openConnected()
        print((1..400).joinToString("") { "line-$it\r\n" })
        val (x, y) = drawersEdge
        drag(x, y, dx = 0f, dy = 120f)
        assertTrue("topRow ${terminal.topRow}", terminal.topRow < 0)
    }

    @Test
    fun linkOnTheDrawersEdge_opensWhenTapped() {
        openConnected()
        print((1..100).joinToString("") { "https://a.io/x\r\n" })
        val (x, y) = drawersEdge
        tap(x, y)
        idle(1_000)
        compose.onNodeWithText("https://a.io/x").assertIsDisplayed()
    }

    @Test
    fun tapOnTheDrawersEdge_reachesAProgramThatTracksTheMouse() {
        openConnected()
        print("\u001b[?1000h\u001b[?1006h")
        val (x, y) = drawersEdge
        tap(x, y)
        idle(1_000)
        pumpUntil { shells.single().received.matches(Regex("\u001b\\[<0;[0-9;]+M\u001b\\[<0;[0-9;]+m")) }
    }

    @Test
    fun swipeFromTheDrawersEdge_opensTheDrawer() {
        openConnected()
        val (x, y) = drawersEdge
        drag(x, y, dx = 240f, dy = 20f)
        pumpUntil { drawerX >= 0f }
        assertEquals(0, terminal.topRow)
    }

    private fun drag(x: Float, y: Float, dx: Float, dy: Float) {
        val downTime = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, downTime, x, y)
        for (step in 1..8) {
            idle(10)
            touch(MotionEvent.ACTION_MOVE, downTime, x + dx * step / 8, y + dy * step / 8)
        }
        touch(MotionEvent.ACTION_UP, downTime, x + dx, y + dy)
    }

    @Test
    fun tapThatStopsAFling_isNotATap_alsoOnTheDrawersEdge() {
        openConnected()
        print((1..400).joinToString("") { "line-$it\r\n" })
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val (left, top) = IntArray(2).also { terminal.getLocationInWindow(it) }
        val middle = left + terminal.width / 2f
        val (edgeX, edgeY) = drawersEdge

        val flickStart = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, flickStart, middle, top + 20f)
        for (step in 1..6) {
            idle(10)
            touch(MotionEvent.ACTION_MOVE, flickStart, middle, top + 20f + step * 40)
        }
        touch(MotionEvent.ACTION_UP, flickStart, middle, top + 260f)
        repeat(3) { idle(16) }
        assertTrue("no fling", isFlinging)

        val rowAtTap = terminal.topRow
        tap(edgeX, edgeY)
        repeat(40) { idle(16) }
        assertFalse(isFlinging)
        assertEquals(rowAtTap, terminal.topRow)
        assertFalse("the keyboard opened", isKeyboardShown)

        tap(edgeX, edgeY)
        repeat(40) { idle(16) }
        assertTrue("a tap there still opens the keyboard", isKeyboardShown)
    }

    /** Android 16 sends an app that targets it no KEYCODE_BACK: only the back dispatcher hears Back. */
    @Test
    fun back_endsASelectionFirst_andLeavesOnTheNextBack() {
        var left = 0
        registry.openSession(app, host("web"))
        compose.setContent {
            AkaSshTheme {
                BackHandler { left++ }
                TerminalScreen(registry, false, {}, {}, {}, {}, {}, {})
            }
        }
        pumpUntil { tab.connectionState == SessionConnectionState.CONNECTED }
        print("hello world\r\n")
        compose.runOnUiThread {
            val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
            terminal.startTextSelectionMode(event)
            event.recycle()
        }
        compose.waitForIdle()
        assertTrue(terminal.isSelectingText)
        idle(400) // a selection ignores the first 300 ms of requests to end it

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertFalse("the selection is still there", terminal.isSelectingText)
        assertEquals("left the terminal", 0, left)

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, left)
    }

    /** A trackpad's drag comes from a mouse, too, but its tool is a finger. */
    @Test
    fun draggingRightWithAMouse_staysInTheTerminal() {
        openConnected()
        print("\u001b[?1002h\u001b[?1006h")
        val (left, top) = IntArray(2).also { terminal.getLocationInWindow(it) }
        val y = top + terminal.height / 2f
        val drawerAt = drawerX
        val pressMovesRelease = Regex("\\[<0;.*M.*\\[<32;.*M.*\\[<0;[0-9;]+m")
        for (tool in listOf(MotionEvent.TOOL_TYPE_MOUSE, MotionEvent.TOOL_TYPE_FINGER)) {
            val sentBefore = shells.single().received.length
            val downTime = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, downTime, left + 40f, y, mouseTool = tool)
            for (step in 1..6) {
                idle(10)
                touch(MotionEvent.ACTION_MOVE, downTime, left + 40f + step * 20, y, mouseTool = tool)
            }
            compose.waitForIdle()
            assertEquals("the drawer moved", drawerAt, drawerX)
            touch(MotionEvent.ACTION_UP, downTime, left + 160f, y, mouseTool = tool)
            pumpUntil { pressMovesRelease.containsMatchIn(shells.single().received.drop(sentBefore)) }
        }
    }

    private val drawerX: Float
        get() = compose.onNodeWithText("Settings").fetchSemanticsNode().positionInRoot.x

    private val isFlinging: Boolean
        get() = TerminalView::class.java.getDeclaredField("mFlingRunnable")
            .apply { isAccessible = true }.get(terminal) != null

    private val isKeyboardShown: Boolean
        get() = shadowOf(app.getSystemService(InputMethodManager::class.java)).isSoftInputVisible

    private fun idle(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    /** With a finger, or with the left button of a mouse whose tool is [mouseTool]. */
    private fun touch(action: Int, downTime: Long, x: Float, y: Float, mouseTool: Int? = null) {
        val event = if (mouseTool == null) {
            MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        } else {
            val pointer = MotionEvent.PointerProperties().apply { toolType = mouseTool }
            val coords = MotionEvent.PointerCoords().also { it.x = x; it.y = y }
            val buttons = if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_PRIMARY
            MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(coords),
                0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0,
            )
        }
        compose.activity.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun tap(x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, downTime, x, y)
        idle(30)
        touch(MotionEvent.ACTION_UP, downTime, x, y)
    }
}
