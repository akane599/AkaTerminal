package com.ivarna.akassh.ui.terminal

import android.app.Application
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.Intent
import android.os.TransactionTooLargeException
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.ivarna.akassh.R
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalClipboardOpenLinkRobolectricTest {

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
    fun openLink_catchesRuntimeBinderException_andShowsToast() {
        var startedCount = 0
        val failingCtx = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent?) {
                startedCount++
                throw RuntimeException("Failure from system", TransactionTooLargeException("Binder parcel too large"))
            }
        }

        val opened = TerminalClipboard.openLink(failingCtx, "https://example.com/docs")

        assertFalse("openLink must catch RuntimeException from Binder/startActivity", opened)
        assertEquals(1, startedCount)
        assertEquals(app.getString(R.string.terminal_link_no_app), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun openLink_rejectsOversizedAndBidiUrlsWithoutStartingActivity() {
        var startedCount = 0
        val ctx = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent?) {
                startedCount++
            }
        }

        val oversized = "https://example.com/" + "a".repeat(600_000)
        assertFalse(TerminalClipboard.openLink(ctx, oversized))
        assertFalse(TerminalClipboard.openLink(ctx, "https://example.com/dl/doc_\u202Efdp.kpa"))
        assertFalse(TerminalClipboard.openLink(ctx, "https://example.com/a\u00A0b"))
        assertEquals(0, startedCount)
    }

    @Test
    fun links_stripsSgr8InvisibleUrlsAndInvisibleSuffixes() {
        val view = createViewWithOutput(
            columns = 80,
            rows = 10,
            transcriptRows = 100,
            output = "\u001b[8mhttps://hidden.example/phish\u001b[0m\r\n" +
                "https://trusted.example\u001b[8m.evil.example/p\u001b[0m\r\n" +
                "https://visible.example/ok\r\n",
        )

        assertEquals(
            listOf("https://visible.example/ok", "https://trusted.example"),
            TerminalClipboard.links(view),
        )
    }

    @Test
    fun links_cappedAt200MostRecentDistinctUrls() {
        val lines = buildString {
            for (i in 1..300) {
                append("https://h.example/").append(i).append("\r\n")
            }
        }
        val view = createViewWithOutput(columns = 40, rows = 20, transcriptRows = 500, output = lines)

        val links = TerminalClipboard.links(view)

        assertEquals(200, links.size)
        assertEquals("https://h.example/300", links.first())
        assertEquals("https://h.example/101", links.last())
    }

    @Test
    fun hasTranscript_detectsBlankAndNonBlankScreensWithoutAllocatingTranscript() {
        val blankView = createViewWithOutput(columns = 40, rows = 10, transcriptRows = 100, output = "")
        assertFalse(TerminalClipboard.hasTranscript(blankView))

        val nonBlankView = createViewWithOutput(columns = 40, rows = 10, transcriptRows = 100, output = "hello\r\n")
        assertTrue(TerminalClipboard.hasTranscript(nonBlankView))
    }

    @Test
    fun copyAndShare_sayWhenOnlyTheNewestPartFits() {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        var shared: String? = null
        val ctx = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                shared = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.getStringExtra(Intent.EXTRA_TEXT)
            }
        }
        val output = (1..12_000).joinToString("\n") { "line-$it" }

        TerminalClipboard.copy(ctx, output, R.string.terminal_output_copied)
        assertTrue("${ShadowToast.getTextOfLatestToast()}", "newest" in ShadowToast.getTextOfLatestToast().orEmpty())
        val copied = clipboard.primaryClip?.getItemAt(0)?.text.toString()
        assertTrue(copied.length <= TerminalClipboard.SHARE_LIMIT_CHARS && copied.startsWith("line-"))
        assertTrue(copied.endsWith("line-12000"))

        ShadowToast.reset()
        TerminalClipboard.share(ctx, output)
        assertTrue("${ShadowToast.getTextOfLatestToast()}", "newest" in ShadowToast.getTextOfLatestToast().orEmpty())
        assertEquals(copied, shared)

        ShadowToast.reset()
        TerminalClipboard.share(ctx, "short")
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    private fun createViewWithOutput(
        columns: Int,
        rows: Int,
        transcriptRows: Int,
        output: String,
    ): TerminalView {
        val noOpTransport = object : TerminalTransport {
            override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) {}
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun resize(columns: Int, rows: Int) {}
            override fun close() {}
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
        val session = TerminalSession(noOpTransport, transcriptRows, client)
        createdSessions += session
        session.updateSize(columns, rows, 0, 0)
        val bytes = output.toByteArray(Charsets.UTF_8)
        session.emulator.append(bytes, bytes.size)
        val view = TerminalView(app, null)
        view.attachSession(session)
        return view
    }
}
