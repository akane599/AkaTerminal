package com.ivarna.akassh.ui.terminal

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.os.TransactionTooLargeException
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.R
import com.ivarna.akassh.core.runtime.AppRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalClipboardOpenLinkRobolectricTest {

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        AppRuntime.resetForTest()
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
}
