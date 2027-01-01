package com.ivarna.akassh.ui.terminal

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.ivarna.akassh.ui.theme.Iro
import com.ivarna.akassh.ui.theme.TerminalBackground
import com.ivarna.akassh.AppRuntimeResetRule
import com.termux.terminal.TerminalColorScheme
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalRenderer
import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * The vendored emulator's default text, background and cursor colours are the app's Compose
 * tokens (the app never loads a colors.properties into it), so the shell can't drift back to an
 * older palette when the theme changes: the risograph Bone/Red outlived the Akane-iro redesign.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalDefaultColorsTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private fun hex(argb: Int) = "%08x".format(argb)

    private fun assertDefault(token: Color, index: Int) {
        assertEquals(hex(token.toArgb()), hex(TerminalColorScheme().mDefaultColors[index]))
        // What a new session's renderer paints with.
        assertEquals(hex(token.toArgb()), hex(TerminalColors().mCurrentColors[index]))
    }

    @Test
    fun foreground_isShironeri() = assertDefault(Iro.Shironeri, TextStyle.COLOR_INDEX_FOREGROUND)

    @Test
    fun background_isTerminalBackground() = assertDefault(TerminalBackground, TextStyle.COLOR_INDEX_BACKGROUND)

    @Test
    fun cursor_isAkane() = assertDefault(Iro.Akane, TextStyle.COLOR_INDEX_CURSOR)

    /** Runs [block] with a 20 x 4 terminal that shows [output]. */
    private fun withScreen(output: String, block: (TerminalEmulator) -> Unit) {
        val transport = object : TerminalTransport {
            override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) = Unit
            override fun write(data: ByteArray, offset: Int, length: Int) = Unit
            override fun resize(columns: Int, rows: Int) = Unit
            override fun close() = Unit
        }
        val client = Proxy.newProxyInstance(
            TerminalSessionClient::class.java.classLoader, arrayOf(TerminalSessionClient::class.java),
        ) { _, _, _ -> null } as TerminalSessionClient
        val session = TerminalSession(transport, 100, client)
        try {
            session.updateSize(20, 4, 0, 0)
            val bytes = output.toByteArray()
            session.emulator.append(bytes, bytes.size)
            block(session.emulator)
        } finally {
            session.finishIfRunning()
        }
    }

    /** Light themes set it with OSC 11 at login; nothing behind the view paints it. */
    @Test
    fun backgroundSetByTheProgram_isPainted() =
        withScreen("\u001b]11;#ffffff\u0007\u001b]10;#000000\u0007hello") { emulator ->
            val painted = mutableListOf<String>()
            val canvas = object : Canvas() {
                override fun drawColor(color: Int, mode: PorterDuff.Mode) {
                    painted += hex(color)
                }
            }
            TerminalRenderer(24, Typeface.MONOSPACE).render(emulator, canvas, 0, -1, -1, -1, -1)
            assertEquals(listOf("ffffffff"), painted)
        }

    /** U+FE0F makes the sign before it an emoji, which is drawn wider than the one cell it has. */
    @Test
    fun textAfterAnEmoji_isDrawnInItsOwnCells() = withScreen("\u26a0\ufe0f warning") { emulator ->
        val drawn = mutableListOf<Pair<String, Float>>()
        val canvas = object : Canvas() {
            override fun drawTextRun(
                text: CharArray, index: Int, count: Int, contextIndex: Int, contextCount: Int,
                x: Float, y: Float, isRtl: Boolean, paint: Paint,
            ) {
                drawn += String(text, index, count).trimEnd() to x
            }
        }
        val renderer = TerminalRenderer(24, Typeface.MONOSPACE)
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1)
        assertEquals("$drawn", renderer.fontWidth, drawn.single { it.first == " warning" }.second)
    }
}
