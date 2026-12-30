package com.ivarna.akassh.core.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class TerminalFontTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun equalWidths_areMonospace() {
        assertTrue(TerminalFont.isMonospace(floatArrayOf(28.8f, 28.8f, 28.8f, 28.8f)))
    }

    @Test
    fun subPixelRounding_isStillMonospace() {
        assertTrue(TerminalFont.isMonospace(floatArrayOf(28.8f, 28.9f, 28.75f)))
    }

    @Test
    fun proportionalWidths_areRejected() {
        // Roboto-like: i is far narrower than W.
        assertFalse(TerminalFont.isMonospace(floatArrayOf(11f, 41f, 38f, 12f)))
    }

    @Test
    fun emptyOrZeroWidths_areRejected() {
        assertFalse(TerminalFont.isMonospace(floatArrayOf()))
        assertFalse(TerminalFont.isMonospace(floatArrayOf(0f, 0f)))
    }

    /** Stream that delivers [firstChunk], signals [entered], waits for [release], then delivers [secondChunk]. */
    private fun gatedStream(
        firstChunk: String,
        secondChunk: String,
        entered: CountDownLatch,
        release: CountDownLatch,
    ): InputStream {
        val parts = arrayOf(firstChunk.toByteArray(), secondChunk.toByteArray())
        var idx = 0
        return object : InputStream() {
            override fun read(): Int = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int = when (idx) {
                0 -> {
                    idx++
                    val bytes = parts[0]
                    System.arraycopy(bytes, 0, b, off, bytes.size)
                    bytes.size
                }
                1 -> {
                    entered.countDown()
                    assertTrue("Timed out waiting for release", release.await(5, TimeUnit.SECONDS))
                    idx++
                    val bytes = parts[1]
                    System.arraycopy(bytes, 0, b, off, bytes.size)
                    bytes.size
                }
                else -> -1
            }
        }
    }

    @Test
    fun concurrentImports_useIsolatedStagingAndPreventStaleOverwrite() {
        val dir = File(temp.root, "terminal")
        val target = File(dir, "font.ttf")
        val committedName = AtomicReference<String?>(null)

        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val oldResult = AtomicReference<TerminalFont.ImportResult>()

        val oldThread = thread {
            oldResult.set(
                TerminalFont.importStream(
                    target = target,
                    openStream = { gatedStream("OLD-", "FONT-A", oldStarted, releaseOld) },
                    validate = { TerminalFont.ImportResult.Ok },
                    onCommit = { committedName.set("old.ttf") },
                ),
            )
        }
        assertTrue("Old import did not start", oldStarted.await(5, TimeUnit.SECONDS))

        // While the first import is blocked mid-read, a second import runs and completes.
        val newResult = TerminalFont.importStream(
            target = target,
            openStream = { ByteArrayInputStream("NEW-FONT-B".toByteArray()) },
            validate = { file ->
                assertEquals("NEW-FONT-B", file.readText())
                TerminalFont.ImportResult.Ok
            },
            onCommit = { committedName.set("new.ttf") },
        )
        assertEquals(TerminalFont.ImportResult.Ok, newResult)

        // Now let the older slow import finish: it must not overwrite the newer font or its name.
        releaseOld.countDown()
        oldThread.join(5_000)
        assertFalse(oldThread.isAlive)

        assertTrue(target.isFile)
        assertEquals("NEW-FONT-B", target.readText())
        assertEquals("new.ttf", committedName.get())
        assertEquals(listOf("font.ttf"), dir.list()?.toList())
    }

    @Test
    fun staleImport_cannotResurrectFontAfterReset() {
        val dir = File(temp.root, "terminal").apply { mkdirs() }
        val target = File(dir, "font.ttf").apply { writeText("EXISTING") }
        val committedName = AtomicReference<String?>("existing.ttf")

        val importStarted = CountDownLatch(1)
        val releaseImport = CountDownLatch(1)

        val worker = thread {
            TerminalFont.importStream(
                target = target,
                openStream = { gatedStream("STALE-", "FONT", importStarted, releaseImport) },
                validate = { TerminalFont.ImportResult.Ok },
                onCommit = { committedName.set("stale.ttf") },
            )
        }
        assertTrue("Import did not start", importStarted.await(5, TimeUnit.SECONDS))

        // User navigates back, re-enters settings, and taps Reset while the slow import is in flight.
        TerminalFont.resetTarget(target) { committedName.set(null) }
        assertFalse(target.exists())
        assertNull(committedName.get())

        // The old import finishes reading: it must not resurrect the custom font.
        releaseImport.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)

        assertFalse("Stale import resurrected deleted custom font", target.exists())
        assertNull(committedName.get())
        assertEquals(emptyList<String>(), dir.list()?.toList().orEmpty())
    }

    @Test
    fun cancelledImport_abortsWithoutCommittingTargetOrPrefs() {
        val dir = File(temp.root, "terminal")
        val target = File(dir, "font.ttf")
        val committedName = AtomicReference<String?>(null)
        val cancelled = AtomicBoolean(false)

        val importStarted = CountDownLatch(1)
        val releaseImport = CountDownLatch(1)

        val worker = thread {
            TerminalFont.importStream(
                target = target,
                openStream = { gatedStream("PARTIAL-", "CANCELLED", importStarted, releaseImport) },
                validate = { TerminalFont.ImportResult.Ok },
                onCommit = { committedName.set("cancelled.ttf") },
                isCancelled = { cancelled.get() },
            )
        }
        assertTrue("Import did not start", importStarted.await(5, TimeUnit.SECONDS))

        // User leaves TerminalSettingsScreen -> coroutine is cancelled before read unblocks.
        cancelled.set(true)
        releaseImport.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)

        assertFalse("Cancelled import must not commit target font", target.exists())
        assertNull(committedName.get())
        assertEquals(emptyList<String>(), dir.list()?.toList().orEmpty())
    }

    @Test
    fun generation_incrementsOnImportAndReset_andNotOnFailedImport() {
        val dir = File(temp.root, "terminal")
        val target = File(dir, "font.ttf")
        val initialGen = TerminalFont.generation.value

        val failed = TerminalFont.importStream(
            target = target,
            openStream = { ByteArrayInputStream("BAD".toByteArray()) },
            validate = { TerminalFont.ImportResult.NotMonospace },
            onCommit = {},
        )
        assertEquals(TerminalFont.ImportResult.NotMonospace, failed)
        assertEquals(initialGen, TerminalFont.generation.value)

        val ok = TerminalFont.importStream(
            target = target,
            openStream = { ByteArrayInputStream("GOOD".toByteArray()) },
            validate = { TerminalFont.ImportResult.Ok },
            onCommit = {},
        )
        assertEquals(TerminalFont.ImportResult.Ok, ok)
        assertEquals(initialGen + 1, TerminalFont.generation.value)

        TerminalFont.resetTarget(target) {}
        assertEquals(initialGen + 2, TerminalFont.generation.value)
    }

    @Test
    fun terminalScreen_offloadsFontLoadOffMainThreadAndDoesNotStatInAppliedStyle() {
        val screenSrc = File("src/main/kotlin/com/ivarna/akassh/ui/screens/TerminalScreen.kt").readText()
        val appliedStyle = screenSrc.substringAfter("private class AppliedTerminalStyle")
            .substringBefore("private class AkaTerminalViewClient")
        assertFalse(
            "AppliedTerminalStyle.apply must not call TerminalFont.load synchronously on the main thread",
            appliedStyle.contains("TerminalFont.load("),
        )
        assertTrue(
            "TerminalScreen must resolve TerminalFont.load asynchronously on Dispatchers.IO",
            screenSrc.contains("withContext(Dispatchers.IO)") && screenSrc.contains("TerminalFont.load("),
        )
    }

    @Test
    fun terminalFont_sharesSafFileHelperAndTerminalPreferences_andSettingsBoundsFontLabel() {
        val fontSrc = File("src/main/kotlin/com/ivarna/akassh/core/terminal/TerminalFont.kt").readText()
        assertFalse(
            "TerminalFont must reuse SafFileHelper.MAX_FONT_BYTES instead of duplicating it",
            fontSrc.contains("const val MAX_FONT_BYTES"),
        )
        assertFalse(
            "TerminalFont must reuse TerminalPreferences.PREFS_NAME instead of duplicating it",
            fontSrc.contains("const val PREFS_NAME"),
        )
        assertFalse(
            "TerminalFont must delegate SAF metadata queries to SafFileHelper rather than querying OpenableColumns directly",
            fontSrc.contains("OpenableColumns"),
        )
        assertTrue(fontSrc.contains("SafFileHelper.MAX_FONT_BYTES"))
        assertTrue(fontSrc.contains("SafFileHelper.queryDisplayName("))
        assertTrue(fontSrc.contains("TerminalPreferences.PREFS_NAME"))

        val settingsSrc = File("src/main/kotlin/com/ivarna/akassh/ui/screens/TerminalSettingsScreen.kt").readText()
        val fontTile = settingsSrc.substringAfter("private fun FontTile(")
            .substringBefore("private fun SettingTile(")
        assertTrue(
            "TerminalSettingsScreen must bound customFont label with maxLines = 2 and TextOverflow.Ellipsis",
            fontTile.contains("maxLines = 2") && fontTile.contains("TextOverflow.Ellipsis"),
        )
    }
}
