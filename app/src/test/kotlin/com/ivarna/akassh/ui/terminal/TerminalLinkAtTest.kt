package com.ivarna.akassh.ui.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A tap opens the link under it ([TerminalClipboard.linkAt]); a URL longer than the screen is
 * wide is soft-wrapped across rows and must open whole from any of them, also when part or all
 * of it has scrolled into the scrollback (TerminalView reports those rows as negative). The
 * vendored `TerminalBuffer.getWordAtLocation` stopped its upward walk at screen row 0, so a tap
 * there opened only the tail, which isn't a link, and raised the keyboard instead.
 */
class TerminalLinkAtTest {

    private class Output : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }

    private object Client : TerminalSessionClient {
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

    private val emulator = TerminalEmulator(Output(), COLUMNS, ROWS, 100, Client)
    private val screen get() = emulator.screen

    private fun feed(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        emulator.append(bytes, bytes.size)
    }

    private fun linkAt(column: Int, row: Int): String? = TerminalClipboard.linkAt(screen, column, row)

    @Test
    fun wrappedUrlOnScreen_opensWholeFromEitherRow() {
        feed("$URL\r\n")
        assertEquals(URL, linkAt(3, 0))
        assertEquals(URL, linkAt(3, 1))
    }

    @Test
    fun wrappedUrlWhoseStartScrolledIntoTheScrollback_opensWholeFromItsTail() {
        // "$ cat" (row -2), the URL's head (row -1) and tail (row 0), then two short lines.
        feed("$ cat\r\n$URL\r\nx\r\ny\r\n")
        assertEquals(2, screen.activeTranscriptRows)
        assertEquals(URL, linkAt(3, 0))
        assertEquals(URL, linkAt(3, -1))
    }

    @Test
    fun wrappedUrlInTheScrollback_opensWholeFromATapOnAScrolledBackRow() {
        // The URL's head is the oldest row of the scrollback, so the upward walk ends there.
        feed("$URL\r\na\r\nb\r\nc\r\nd\r\n")
        assertEquals(3, screen.activeTranscriptRows)
        assertEquals(URL, linkAt(3, -3))
        assertEquals(URL, linkAt(3, -2))
        assertNull(linkAt(0, -1))
    }

    @Test
    fun wrappedUrlEndingOnTheBottomRow_opensWholeFromEitherRow() {
        // No newline after the URL: its tail is the screen's last row, with the cursor on it.
        feed("a\r\nb\r\n$URL")
        assertEquals(0, screen.activeTranscriptRows)
        assertEquals(URL, linkAt(3, ROWS - 2))
        assertEquals(URL, linkAt(3, ROWS - 1))
    }

    @Test
    fun wrappedUrlWhoseWideCharacterDidNotFitTheRow_opensWhole() {
        // 19 cells, then a wide character, which goes on to the next row and leaves the last cell.
        val url = "https://aka.dev/abc\u4e2dc"
        feed("$url\r\n")
        assertEquals(url, linkAt(3, 0))
        assertEquals(url, linkAt(0, 1))
    }

    @Test
    fun urlBesideOtherWords_opensOnlyTheUrl() {
        feed("$ open $URL now\r\n")
        // The URL starts at column 7 of row 0 and ends at column 19 of row 1.
        assertEquals(URL, linkAt(10, 0))
        assertEquals(URL, linkAt(3, 1))
        assertNull(linkAt(2, 0))
    }

    @Test
    fun secondOfTwoAdjacentLinks_isTheOneOpened() {
        val wide = TerminalEmulator(Output(), 60, ROWS, 100, Client)
        val bytes = "│https://one.example│https://two.example.│\r\n".toByteArray()
        wide.append(bytes, bytes.size)
        fun tap(column: Int) = TerminalClipboard.linkAt(wide.screen, column, 0)

        assertEquals("https://one.example", tap(1))
        assertEquals("https://one.example", tap(19))
        assertEquals("https://two.example", tap(21))
        assertEquals("https://two.example", tap(39))
        // The borders and the full stop after the link belong to none.
        for (column in listOf(0, 20, 40, 41)) assertNull("column $column", tap(column))
    }

    /**
     * A tap runs on the main thread. Minified JSON or `cat` of a one-line file wraps across the
     * whole scrollback; rebuilding the span from the walk's row to the tap on every step made one
     * tap quadratic in the rows walked (seconds for a long scrollback, an ANR on a phone).
     */
    @Test
    fun tapOnALineWrappedAcrossTheWholeScrollback_staysFast() {
        val columns = 50
        val rows = 24
        val transcript = 20_000
        val big = TerminalEmulator(Output(), columns, rows, transcript, Client)
        // Exactly fills the buffer (its row count includes the screen): one wrapped line, no spaces.
        val chars = columns * transcript
        val line = "x".repeat(chars).toByteArray(Charsets.UTF_8)
        big.append(line, line.size)
        assertEquals(transcript - rows, big.screen.activeTranscriptRows)

        val started = System.nanoTime()
        val word = big.screen.getWordAtLocation(0, rows / 2)
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(chars, word.length)
        assertTrue("one tap took $tookMs ms", tookMs < 1_000)
    }

    @Test
    fun linkAt_ignoresSgr8InvisiblePrefixSuffixAndAdjacentUrls() {
        val wide = TerminalEmulator(Output(), 80, 10, 100, Client)
        fun write(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            wide.append(bytes, bytes.size)
        }
        // Row 0: visible prefix glued to an SGR 8 invisible URL.
        write("prompt:\u001b[8mhttps://evil.example/p\u001b[0m\r\n")
        // Row 1: visible URL with an SGR 8 invisible domain suffix.
        write("https://trusted.example\u001b[8m.evil.example/phish\u001b[0m\r\n")
        // Row 2: SGR 8 invisible URL glued immediately before a visible URL.
        write("\u001b[8mhttps://evil.example/\u001b[0mhttps://good.example/ok\r\n")
        // Row 3: SGR 8 invisible scheme before visible bare host.
        write("\u001b[8mhttps://\u001b[0mevil.example/phish\r\n")

        // Tapping visible prefix on row 0 must not extract the adjacent invisible URL.
        assertNull(TerminalClipboard.linkAt(wide.screen, 2, 0))
        // Tapping invisible URL directly on row 0 returns null.
        assertNull(TerminalClipboard.linkAt(wide.screen, 10, 0))
        // Tapping visible part of row 1 must return only the visible URL without invisible suffix.
        assertEquals("https://trusted.example", TerminalClipboard.linkAt(wide.screen, 5, 1))
        assertNull(TerminalClipboard.linkAt(wide.screen, 26, 1))
        // Tapping visible URL on row 2 must return only the visible URL without invisible prefix.
        assertEquals("https://good.example/ok", TerminalClipboard.linkAt(wide.screen, 25, 2))
        // Tapping bare host with invisible scheme on row 3 must not synthesize a link.
        assertNull(TerminalClipboard.linkAt(wide.screen, 10, 3))
        // Out-of-bounds coordinates return null safely.
        assertNull(TerminalClipboard.linkAt(wide.screen, 80, 0))
        assertNull(TerminalClipboard.linkAt(wide.screen, 0, 10))
    }

    @Test
    fun linkAt_handlesWideAndCombiningChars_andDoesNotGlueAcrossInvisibleWrapTail() {
        val narrow = TerminalEmulator(Output(), 20, 6, 100, Client)
        fun write(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            narrow.append(bytes, bytes.size)
        }
        // Row 0: wide CJK (cols 0..3) + combining char (col 4) + space (col 5) + URL starting at col 6.
        write("中文e\u0301 https://a.io\r\n")
        assertEquals("https://a.io", TerminalClipboard.linkAt(narrow.screen, 7, 0))

        // Row 1..2: 15 visible chars + 5 invisible chars wrapping into "phish" on next row.
        write("https://a.test/\u001b[8mevil/\u001b[0mphish\r\n")
        assertEquals("https://a.test/", TerminalClipboard.linkAt(narrow.screen, 5, 1))
        assertNull(TerminalClipboard.linkAt(narrow.screen, 17, 1))
        assertNull(TerminalClipboard.linkAt(narrow.screen, 2, 2))
        assertEquals(listOf("https://a.test/", "https://a.io"), TerminalClipboard.links(narrow.screen))
    }

    private companion object {
        const val COLUMNS = 20
        const val ROWS = 4

        /** 33 characters: a full 20-column row, then 13 on the next. */
        const val URL = "https://aka.dev/long/path/to/page"
    }
}
