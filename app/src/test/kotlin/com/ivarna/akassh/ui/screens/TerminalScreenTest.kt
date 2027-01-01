package com.ivarna.akassh.ui.screens

import android.content.ClipboardManager
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.compose.BackHandler
import android.view.inputmethod.InputMethodManager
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

    /** The strip for the drawer lies over the edge of the terminal and gets the touches there. */
    @Test
    fun tapThatStopsAFling_isNotATap_alsoOnTheDrawersEdge() {
        openConnected()
        print((1..400).joinToString("") { "line-$it\r\n" })
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val density = app.resources.displayMetrics.density
        val (left, top) = IntArray(2).also { terminal.getLocationInWindow(it) }
        val middle = left + terminal.width / 2f
        // As EDGE_ZONE_ALIGNMENT and EDGE_ZONE_HEIGHT place it.
        val edgeX = left + 8 * density
        val edgeY = top + 0.75f * (terminal.height - 192 * density) + 96 * density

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

    private val isFlinging: Boolean
        get() = TerminalView::class.java.getDeclaredField("mFlingRunnable")
            .apply { isAccessible = true }.get(terminal) != null

    private val isKeyboardShown: Boolean
        get() = shadowOf(app.getSystemService(InputMethodManager::class.java)).isSoftInputVisible

    private fun idle(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    private fun touch(action: Int, downTime: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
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
