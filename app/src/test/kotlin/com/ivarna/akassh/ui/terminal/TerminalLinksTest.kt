package com.ivarna.akassh.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLinksTest {

    @Test
    fun urlIn_plainHttpsWord() {
        assertEquals("https://ubuntu.com/download", TerminalLinks.urlIn("https://ubuntu.com/download"))
    }

    @Test
    fun urlIn_trimsSentencePunctuation() {
        assertEquals("https://ubuntu.com", TerminalLinks.urlIn("https://ubuntu.com."))
        assertEquals("http://example.org/a", TerminalLinks.urlIn("http://example.org/a,"))
        assertEquals("https://x.io/q?a=1", TerminalLinks.urlIn("https://x.io/q?a=1?!"))
    }

    @Test
    fun urlIn_trimsUnbalancedClosersButKeepsBalancedOnes() {
        assertEquals("https://ubuntu.com", TerminalLinks.urlIn("(https://ubuntu.com)."))
        assertEquals("https://ubuntu.com", TerminalLinks.urlIn("[docs](https://ubuntu.com)"))
        assertEquals(
            "https://en.wikipedia.org/wiki/Unix_(disambiguation)",
            TerminalLinks.urlIn("https://en.wikipedia.org/wiki/Unix_(disambiguation)")
        )
    }

    @Test
    fun urlIn_stopsAtQuotesAndAngleBrackets() {
        assertEquals("https://a.example/x", TerminalLinks.urlIn("\"https://a.example/x\""))
        assertEquals("https://a.example/x", TerminalLinks.urlIn("<https://a.example/x>"))
        assertEquals("https://a.example/x", TerminalLinks.urlIn("url='https://a.example/x'"))
        assertEquals("https://a.example/x", TerminalLinks.urlIn("│https://a.example/x│"))
        assertEquals("http://localhost:5173/", TerminalLinks.urlIn("|http://localhost:5173/|"))
    }

    @Test
    fun urlIn_findsLinkGluedToOtherText() {
        assertEquals("https://github.com/x", TerminalLinks.urlIn("remote:https://github.com/x"))
    }

    @Test
    fun urlIn_bareWww() {
        assertEquals("www.ubuntu.com", TerminalLinks.urlIn("www.ubuntu.com"))
        assertEquals("https://www.ubuntu.com", TerminalLinks.toUri("www.ubuntu.com"))
        assertEquals("http://a.b", TerminalLinks.toUri("http://a.b"))
    }

    @Test
    fun urlIn_rejectsNonWebAndHostless() {
        assertNull(TerminalLinks.urlIn("file:///etc/passwd"))
        assertNull(TerminalLinks.urlIn("ftp://mirror.example"))
        assertNull(TerminalLinks.urlIn("https://"))
        assertNull(TerminalLinks.urlIn("https://."))
        assertNull(TerminalLinks.urlIn("www."))
        assertNull(TerminalLinks.urlIn("ls -la /home/akane"))
        assertNull(TerminalLinks.urlIn(""))
    }

    @Test
    fun urlIn_isCaseInsensitiveOnScheme() {
        assertEquals("HTTPS://Ubuntu.com", TerminalLinks.urlIn("HTTPS://Ubuntu.com"))
    }

    @Test
    fun toUri_lowercasesTheSchemeOnly() {
        // Android matches intent schemes case-sensitively: HTTPS:// would find no browser.
        assertEquals("https://Ubuntu.com/Download", TerminalLinks.toUri("HTTPS://Ubuntu.com/Download"))
        assertEquals("http://A.b/C", TerminalLinks.toUri("Http://A.b/C"))
        assertEquals("https://WWW.kernel.org", TerminalLinks.toUri("WWW.kernel.org"))
    }

    @Test
    fun findAll_distinctInOrder() {
        val text = """
            Cloning from https://github.com/ohmyzsh/ohmyzsh.git
            see https://ubuntu.com, and https://github.com/ohmyzsh/ohmyzsh.git again
            docs: www.kernel.org.
        """.trimIndent()
        assertEquals(
            listOf("https://github.com/ohmyzsh/ohmyzsh.git", "https://ubuntu.com", "www.kernel.org"),
            TerminalLinks.findAll(text)
        )
    }

    @Test
    fun clean_80kTrailingBracketsAndDots_completesInLinearTime() {
        val closers = "https://a" + ")".repeat(80_000)
        val dots = "https://a" + ".".repeat(80_000)
        val started = System.nanoTime()
        assertEquals("https://a", TerminalLinks.clean(closers))
        assertEquals("https://a", TerminalLinks.clean(dots))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("O(N) clean should finish well under 500 ms, took $tookMs ms", tookMs < 500)
    }

    @Test
    fun urlIn_stopsAtUnicodeWhitespaceControlAndBidiFormatChars() {
        // BiDi RLO (U+202E) spoofing filename suffix must not enter extracted URL.
        assertEquals("https://example.com/dl/doc_", TerminalLinks.urlIn("https://example.com/dl/doc_\u202Efdp.kpa"))
        // BiDi isolates (U+2066..U+2069) and invisible format chars (ZWSP U+200B, BOM U+FEFF).
        assertEquals("https://example.com/a", TerminalLinks.urlIn("https://example.com/a\u2066spoof"))
        assertEquals("https://example.com/b", TerminalLinks.urlIn("https://example.com/b\u200Bhidden"))
        assertEquals("https://example.com/c", TerminalLinks.urlIn("https://example.com/c\uFEFFtail"))
        // Unicode whitespace (NBSP U+00A0, narrow NBSP U+202F, ideographic space U+3000) and C1 control (U+0085).
        assertEquals("https://example.com/d", TerminalLinks.urlIn("https://example.com/d\u00A0trailingword"))
        assertEquals("https://example.com/e", TerminalLinks.urlIn("https://example.com/e\u202Fmore"))
        assertEquals("https://example.com/f", TerminalLinks.urlIn("https://example.com/f\u3000more"))
        assertEquals("https://example.com/g", TerminalLinks.urlIn("https://example.com/g\u0085next"))
        // Supplementary Unicode Format character (U+E0001 Language Tag).
        assertEquals("https://example.com/h", TerminalLinks.urlIn("https://example.com/h\uDB40\uDC01tag"))
        // Host starting directly with a BiDi control yields no link.
        assertNull(TerminalLinks.urlIn("https://\u202Eevil.example"))
    }

    @Test
    fun urlIn_rejectsOversizedUrlsExceedingMaxLength() {
        val exactMax = "https://example.com/" + "a".repeat(8_192 - "https://example.com/".length)
        assertEquals(exactMax, TerminalLinks.urlIn(exactMax))

        val tooLong = exactMax + "a"
        assertNull(TerminalLinks.urlIn(tooLong))

        // Bare www. adds 8 chars ("https://") on normalization; enforce cap on normalized URI length.
        val exactWww = "www.example.com/" + "a".repeat(8_192 - 8 - "www.example.com/".length)
        assertEquals(exactWww, TerminalLinks.urlIn(exactWww))
        assertNull(TerminalLinks.urlIn(exactWww + "a"))
    }
}
