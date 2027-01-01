package com.ivarna.akassh.ui.terminal

import android.content.ContextWrapper
import android.content.Intent
import android.view.KeyEvent
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TerminalClipboardTest {

    @Test
    fun pasteShortcut_ctrlShiftVAndPasteKeyOnly() {
        assertTrue(TerminalClipboard.isPasteShortcut(KeyEvent.KEYCODE_V, ctrl = true, shift = true))
        assertTrue(TerminalClipboard.isPasteShortcut(KeyEvent.KEYCODE_PASTE, ctrl = false, shift = false))
        // Ctrl+V is the terminal's literal-next (^V); plain V is typing.
        assertFalse(TerminalClipboard.isPasteShortcut(KeyEvent.KEYCODE_V, ctrl = true, shift = false))
        assertFalse(TerminalClipboard.isPasteShortcut(KeyEvent.KEYCODE_V, ctrl = false, shift = true))
        assertFalse(TerminalClipboard.isPasteShortcut(KeyEvent.KEYCODE_C, ctrl = true, shift = true))
    }

    @Test
    fun copyToast_onlyBelowAndroid13() {
        assertFalse(TerminalClipboard.systemConfirmsCopy(32))
        assertTrue(TerminalClipboard.systemConfirmsCopy(33))
        assertTrue(TerminalClipboard.systemConfirmsCopy(36))
    }

    @Test
    fun share_keepsNewestOutputWithinLimit() {
        val short = "ls\nREADME.md"
        assertSame(short, TerminalClipboard.tailForShare(short, limit = 100))
        assertEquals("6789", TerminalClipboard.tailForShare("0123456789", limit = 4))
        assertEquals(
            TerminalClipboard.SHARE_LIMIT_CHARS,
            TerminalClipboard.tailForShare("x".repeat(TerminalClipboard.SHARE_LIMIT_CHARS + 10)).length
        )
        assertEquals("line3", TerminalClipboard.tailForShare("line1\nline2\nline3", limit = 10))
        // The end of one long line, rather than only the prompt after it.
        assertEquals("xxxxxxx\n$ ", TerminalClipboard.tailForShare("x".repeat(20) + "\n$ ", limit = 10))
    }

    @Test
    fun linkAt_ignoresInvisibleSgr8Url() {
        val output = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun titleChanged(oldTitle: String?, newTitle: String?) {}
            override fun onCopyTextToClipboard(text: String?) {}
            override fun onPasteTextFromClipboard() {}
            override fun onBell() {}
            override fun onColorsChanged() {}
        }
        val client = object : TerminalSessionClient {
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
        val emulator = TerminalEmulator(output, 40, 10, 100, client)
        val hidden = "\u001b[8mhttps://evil.example/?p=1234567890\u001b[0m\r\n"
        val visible = "https://visible.example/docs\r\n"
        emulator.append(hidden.toByteArray(Charsets.UTF_8), hidden.length)
        emulator.append(visible.toByteArray(Charsets.UTF_8), visible.length)

        assertNull(TerminalClipboard.linkAt(emulator.screen, 5, 0))
        assertEquals("https://visible.example/docs", TerminalClipboard.linkAt(emulator.screen, 5, 1))
    }

    @Test
    fun openLink_rejectsNonHttpSchemesWithoutStartingActivity() {
        var startedCount = 0
        val fakeCtx = object : ContextWrapper(null) {
            override fun startActivity(intent: Intent?) {
                startedCount++
            }
        }
        val blocked = listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "intent://host#Intent;scheme=https;end",
            "tel:12345",
            "ftp://example.com/a",
            "https://",
            "http://",
            "   ",
            "https://example.com/bad space",
        )
        for (url in blocked) {
            assertFalse("Expected openLink to reject: $url", TerminalClipboard.openLink(fakeCtx, url))
        }
        assertEquals("startActivity must never be called for non-http(s) URLs", 0, startedCount)
    }

    @Test
    fun validatedWebUri_acceptsHttpHttpsAndWww_andRejectsOthers() {
        assertEquals("https://example.com/path?a=1", TerminalClipboard.validatedWebUri("https://example.com/path?a=1"))
        assertEquals("http://127.0.0.1:8080/status", TerminalClipboard.validatedWebUri("http://127.0.0.1:8080/status"))
        assertEquals("https://www.example.org", TerminalClipboard.validatedWebUri("www.example.org"))
        assertEquals("https://Example.COM/Path", TerminalClipboard.validatedWebUri("HTTPS://Example.COM/Path"))
        assertEquals("http://[::1]:8080", TerminalClipboard.validatedWebUri("http://[::1]:8080"))

        assertNull(TerminalClipboard.validatedWebUri("javascript:alert(1)"))
        assertNull(TerminalClipboard.validatedWebUri("file:///etc/passwd"))
        assertNull(TerminalClipboard.validatedWebUri("intent://host#Intent;scheme=https;end"))
        assertNull(TerminalClipboard.validatedWebUri("https://"))
        assertNull(TerminalClipboard.validatedWebUri("https://example.com/\nnewline"))
    }

    @Test
    fun validatedWebUri_rejectsBidiFormatUnicodeWhitespaceControlsAndOversizedUrls() {
        val disallowed = listOf(
            "https://example.com/dl/doc_\u202Efdp.kpa",
            "https://example.com/\u2066isolate",
            "https://example.com/\u200Bzwsp",
            "https://example.com/\uFEFFbom",
            "https://example.com/a\u00A0nbsp",
            "https://example.com/a\u202Fnnbsp",
            "https://example.com/a\u3000ideographic",
            "https://example.com/a\u0085nel",
            "https://example.com/a\uDB40\uDC01tag",
            "https://example.com/" + "a".repeat(8_193),
            "www.example.com/" + "a".repeat(8_192 - 8 - "www.example.com/".length + 1),
        )
        for (url in disallowed) {
            assertNull("Expected validatedWebUri to reject: ${url.take(80)}", TerminalClipboard.validatedWebUri(url))
        }

        val maxHttps = "https://example.com/" + "a".repeat(8_192 - "https://example.com/".length)
        assertEquals(maxHttps, TerminalClipboard.validatedWebUri(maxHttps))
    }

    @Test
    fun singleTapUp_doesNotOpenLinkDirectlyWithoutConfirmation() {
        val src = File("src/main/kotlin/com/ivarna/akassh/ui/screens/TerminalScreen.kt").readText()
        val tapHandler = src.substringAfter("override fun onSingleTapUp(").substringBefore("override fun onKeyDown(")
        assertFalse(
            "onSingleTapUp must route tapped links through a confirmation dialog instead of calling openLink directly",
            tapHandler.contains("TerminalClipboard.openLink("),
        )
        assertTrue(
            "onSingleTapUp must delegate tapped links to onLinkTap confirmation callback",
            tapHandler.contains("onLinkTap(url)"),
        )
    }

    @Test
    fun terminalLinksDialog_routesOpenThroughConfirmation_usesLazyColumn_andOffloadsExtraction() {
        val screenSrc = File("src/main/kotlin/com/ivarna/akassh/ui/screens/TerminalScreen.kt").readText()
        val linksDialogCall = screenSrc.substringAfter("linkChoices?.let { links ->")
            .substringBefore("pendingLink?.let { url ->")
        assertFalse(
            "TerminalLinksDialog.onOpen must not call TerminalClipboard.openLink directly without confirmation",
            linksDialogCall.contains("TerminalClipboard.openLink("),
        )
        assertTrue(
            "TerminalLinksDialog.onOpen must route through pendingLink (ConfirmOpenLinkDialog)",
            linksDialogCall.contains("pendingLink = url"),
        )

        val linksDialogBody = screenSrc.substringAfter("internal fun TerminalLinksDialog(")
            .substringBefore("internal fun ConfirmOpenLinkDialog(")
        assertTrue(
            "TerminalLinksDialog must render links lazily in a LazyColumn",
            linksDialogBody.contains("LazyColumn("),
        )
        assertFalse(
            "TerminalLinksDialog must not eagerly compose links with links.forEach",
            linksDialogBody.contains("links.forEach"),
        )

        val showLinksBody = screenSrc.substringAfter("fun showLinks(")
            .substringBefore("// By id:")
        assertTrue(
            "showLinks must run link extraction off the main thread on Dispatchers.Default",
            showLinksBody.contains("Dispatchers.Default"),
        )

        val clipboardSrc = File("src/main/kotlin/com/ivarna/akassh/ui/terminal/TerminalClipboard.kt").readText()
        val contextMenuBody = clipboardSrc.substringAfter("fun installContextMenu(")
        assertFalse(
            "installContextMenu must not eagerly materialize full transcript on menu creation",
            contextMenuBody.contains("val output = transcript(tv)"),
        )
    }

    @Test
    fun visibleScreenText_capturesViewportJoinsWrappedLinesAndHidesSgr8() {
        val output = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun titleChanged(oldTitle: String?, newTitle: String?) {}
            override fun onCopyTextToClipboard(text: String?) {}
            override fun onPasteTextFromClipboard() {}
            override fun onBell() {}
            override fun onColorsChanged() {}
        }
        val client = object : TerminalSessionClient {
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
        val emulator = TerminalEmulator(output, 12, 4, 100, client)
        val lines = listOf(
            "old-1\r\n",
            "old-2\r\n",
            "  indented\r\n",
            "abcdefghijklMNOP\r\n", // wraps across 2 rows of width 12
            "vis \u001b[8msecret\u001b[0m!",
        )
        for (chunk in lines) {
            emulator.append(chunk.toByteArray(Charsets.UTF_8), chunk.length)
        }

        // Bottom viewport (topRow = 0, 4 rows): excludes old-1/old-2, keeps indentation, joins wrapped row, strips SGR 8.
        val bottom = TerminalClipboard.visibleScreenText(emulator.screen, topRow = 0, viewportRows = 4)
        assertEquals("  indented\nabcdefghijklMNOP\nvis       !", bottom)

        // Scrolled back (topRow = -2, 2 rows): captures old-1 and old-2 from transcript.
        val scrolled = TerminalClipboard.visibleScreenText(emulator.screen, topRow = -2, viewportRows = 2)
        assertEquals("old-1\nold-2", scrolled)
    }

    @Test
    fun copyScreen_keepsLineBreaksOfFullWidthRows() {
        val output = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun titleChanged(oldTitle: String?, newTitle: String?) {}
            override fun onCopyTextToClipboard(text: String?) {}
            override fun onPasteTextFromClipboard() {}
            override fun onBell() {}
            override fun onColorsChanged() {}
        }
        val emulator = TerminalEmulator(output, 12, 5, 100, null)
        val box = "┌──────────┐\r\n│ rm a     │\r\n│ ls b     │\r\n└──────────┘\r\n".toByteArray()
        emulator.append(box, box.size)
        assertEquals(
            "┌──────────┐\n│ rm a     │\n│ ls b     │\n└──────────┘",
            TerminalClipboard.visibleScreenText(emulator.screen, topRow = 0, viewportRows = 5),
        )

        // Links still join them: programs break long URLs at the right edge themselves.
        val linkEmulator = TerminalEmulator(output, 12, 5, 100, null)
        val url = "https://a.io\r\n/long/path\r\n".toByteArray()
        linkEmulator.append(url, url.size)
        assertEquals(listOf("https://a.io/long/path"), TerminalClipboard.links(linkEmulator.screen))
    }

    @Test
    fun trimBlankLines_preservesFirstLineIndent_andTailForSelect_alignsToLineBoundary() {
        assertEquals("  alpha\n  beta", TerminalClipboard.trimBlankLines("\n   \n  alpha\n  beta\n\n"))
        assertEquals("", TerminalClipboard.trimBlankLines("   \n\t\n "))

        val text = "line1\nline2\nline3"
        assertEquals(text, TerminalClipboard.tailForSelect(text, limit = 50))
        // Keeping last 10 chars yields "ne2\nline3", so tailForSelect advances past '\n' to "line3".
        assertEquals("line3", TerminalClipboard.tailForSelect(text, limit = 10))
    }
}
