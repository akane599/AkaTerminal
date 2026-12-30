package com.ivarna.akassh.ui.terminal

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalLinkOpenRobolectricTest {

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun openLink_launchesBrowsableViewIntentForHttpHttpsAndWww() {
        val cases = listOf(
            "https://ubuntu.com/download" to "https://ubuntu.com/download",
            "http://192.168.1.10:8080/status" to "http://192.168.1.10:8080/status",
            "www.kernel.org" to "https://www.kernel.org",
            "HTTPS://Example.COM/Path" to "https://Example.COM/Path",
        )
        val shadowApp = Shadows.shadowOf(app)
        for ((input, expectedUri) in cases) {
            assertTrue("openLink($input)", TerminalClipboard.openLink(app, input))
            val started = shadowApp.nextStartedActivity
            assertNotNull("Expected browser intent for $input", started)
            assertEquals(Intent.ACTION_VIEW, started.action)
            assertEquals(expectedUri, started.dataString)
            assertTrue(started.categories.orEmpty().contains(Intent.CATEGORY_BROWSABLE))
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        }
    }

    @Test
    fun openLink_handlesMissingBrowserGracefully() {
        val noBrowserCtx = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent?) {
                throw ActivityNotFoundException("no browser")
            }
        }
        assertFalse(TerminalClipboard.openLink(noBrowserCtx, "https://example.com"))
    }
}
