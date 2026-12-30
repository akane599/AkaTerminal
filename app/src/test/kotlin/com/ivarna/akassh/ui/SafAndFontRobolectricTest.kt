package com.ivarna.akassh.ui

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.AppRuntimeResetRule
import com.ivarna.akassh.core.terminal.TerminalFont
import com.ivarna.akassh.core.utils.SafFileHelper
import com.ivarna.akassh.core.utils.SafFileMetadata
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Robolectric tests exercising SAF ContentResolver / ContentProvider / MatrixCursor handling
 * in SafFileHelper and TerminalFont's 50 MB import cap + staging cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafAndFontRobolectricTest {

    private companion object {
        const val AUTHORITY = "com.ivarna.akassh.test.saf"
    }

    @get:Rule
    val runtimeReset = AppRuntimeResetRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var fakeProvider: FakeSafContentProvider

    @Before
    fun setUp() {
        fakeProvider = FakeSafContentProvider()
        ShadowContentResolver.registerProviderInternal(AUTHORITY, fakeProvider)
    }

    @After
    fun tearDown() {
        TerminalFont.reset(app)
    }

    private fun uriFor(path: String): Uri = Uri.parse("content://$AUTHORITY/$path")

    @Test
    fun queryDisplayName_readsMatrixCursorAndSanitizesUntrustedValues() {
        val cases = listOf(
            "normal" to ("id_ed25519" to "id_ed25519"),
            "posix-traversal" to ("../../.ssh/id_rsa" to "id_rsa"),
            "windows-traversal" to ("C:\\Users\\akane\\my\nkey.pem" to "mykey.pem"),
            "nul-byte" to ("evil\u0000key.pem" to null),
            "dotdot" to (".." to null),
            "blank" to ("   " to null),
            "bidi-rlo" to ("report\u202efdp.exe" to "reportfdp.exe"),
            "bidi-isolates-and-bom" to ("\ufeff\u2066id_ed25519\u2069\u200f" to "id_ed25519"),
            "bidi-only" to ("\u202e\u200f\u2066" to null),
            "line-separator" to ("font\u2028name\u2029.ttf" to "fontname.ttf"),
        )

        for ((path, pair) in cases) {
            val (rawName, expected) = pair
            val uri = uriFor(path)
            fakeProvider.cursors[uri] = {
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                    addRow(arrayOf<Any?>(rawName))
                }
            }
            assertEquals("case=$path", expected, SafFileHelper.queryDisplayName(app, uri))
        }
    }

    @Test
    fun queryDisplayName_handlesEmptyCursorMissingColumnNullValueAndProviderException() {
        val emptyUri = uriFor("empty")
        fakeProvider.cursors[emptyUri] = { MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)) }
        assertNull(SafFileHelper.queryDisplayName(app, emptyUri))

        val missingColumnUri = uriFor("no-col")
        fakeProvider.cursors[missingColumnUri] = {
            MatrixCursor(arrayOf("other_col")).apply { addRow(arrayOf("ignored")) }
        }
        assertNull(SafFileHelper.queryDisplayName(app, missingColumnUri))

        val nullValueUri = uriFor("null-val")
        fakeProvider.cursors[nullValueUri] = {
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf<Any?>(null)) }
        }
        assertNull(SafFileHelper.queryDisplayName(app, nullValueUri))

        val throwingUri = uriFor("throws")
        fakeProvider.cursors[throwingUri] = { throw SecurityException("denied") }
        assertNull(SafFileHelper.queryDisplayName(app, throwingUri))
    }

    @Test
    fun queryDisplayNameAndSize_resolvesByColumnIndexSanitizesNameAndNormalizesSize() {
        val uri = uriFor("meta-reordered")
        fakeProvider.cursors[uri] = {
            MatrixCursor(arrayOf("_id", OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf<Any?>("99", 4096L, "dir/notes\u001b[31m\u202e\r\n.txt"))
            }
        }
        assertEquals(
            SafFileMetadata(displayName = "notes[31m.txt", sizeBytes = 4096L),
            SafFileHelper.queryDisplayNameAndSize(app.contentResolver, uri),
        )

        val zeroSizeUri = uriFor("meta-zero")
        fakeProvider.cursors[zeroSizeUri] = {
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf<Any?>("empty.txt", 0L))
            }
        }
        assertEquals(
            SafFileMetadata(displayName = "empty.txt", sizeBytes = 0L),
            SafFileHelper.queryDisplayNameAndSize(app.contentResolver, zeroSizeUri),
        )

        val negativeAndNullUri = uriFor("meta-neg")
        fakeProvider.cursors[negativeAndNullUri] = {
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf<Any?>(null, -42L))
            }
        }
        assertEquals(
            SafFileMetadata(displayName = null, sizeBytes = -1L),
            SafFileHelper.queryDisplayNameAndSize(app.contentResolver, negativeAndNullUri),
        )

        val throwingUri = uriFor("meta-throws")
        fakeProvider.cursors[throwingUri] = { throw SecurityException("denied") }
        assertEquals(
            SafFileMetadata(displayName = null, sizeBytes = -1L),
            SafFileHelper.queryDisplayNameAndSize(app.contentResolver, throwingUri),
        )
    }

    @Test
    fun readBoundedUtf8Text_throughContentResolver_enforcesCapAndRejectsNul() {
        val resolver = Shadows.shadowOf(app.contentResolver)

        val validUri = uriFor("valid-config")
        val configText = "Host prod\n  HostName 10.0.0.10\n  User deploy\n"
        resolver.registerInputStream(validUri, ByteArrayInputStream(configText.toByteArray()))
        assertEquals(
            configText,
            SafFileHelper.readBoundedUtf8Text(app, validUri, SafFileHelper.MAX_SSH_CONFIG_BYTES),
        )

        val oversizedUri = uriFor("oversized")
        resolver.registerInputStream(oversizedUri, ByteArrayInputStream("12345".toByteArray()))
        assertNull(SafFileHelper.readBoundedUtf8Text(app, oversizedUri, maxBytes = 4))

        val binaryUri = uriFor("binary")
        resolver.registerInputStream(binaryUri, ByteArrayInputStream(byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte())))
        assertNull(SafFileHelper.readBoundedUtf8Text(app, binaryUri, maxBytes = 64))
    }

    @Test
    fun terminalFont_import_enforces50MbCap_preservesExistingFont_andCleansUpStagingFiles() {
        val terminalDir = File(app.filesDir, "terminal").apply { mkdirs() }
        val existingFont = File(terminalDir, "font.ttf").apply { writeText("existing-custom-font") }

        val oversizedUri = uriFor("huge-font.ttf")
        val over50MbStream = syntheticSizedStream(SafFileHelper.MAX_FONT_BYTES + 1L)
        Shadows.shadowOf(app.contentResolver).registerInputStream(oversizedUri, over50MbStream)

        val result = TerminalFont.import(app, oversizedUri)

        assertEquals(TerminalFont.ImportResult.Unreadable, result)
        assertTrue("Existing font must remain intact on oversized import", existingFont.isFile)
        assertEquals("existing-custom-font", existingFont.readText())
        val remainingFiles = terminalDir.list()?.toList().orEmpty()
        assertEquals("Staging temp files must be deleted after failure", listOf("font.ttf"), remainingFiles)
    }

    @Test
    fun terminalFont_import_rejectsEmptyStreamWithoutLeavingStagingFiles_andResetClearsFont() {
        val terminalDir = File(app.filesDir, "terminal")
        val emptyUri = uriFor("empty-font.ttf")
        Shadows.shadowOf(app.contentResolver).registerInputStream(emptyUri, ByteArrayInputStream(ByteArray(0)))

        val result = TerminalFont.import(app, emptyUri)
        assertEquals(TerminalFont.ImportResult.Unreadable, result)
        assertFalse(File(terminalDir, "font.ttf").exists())
        assertEquals(emptyList<String>(), terminalDir.list()?.toList().orEmpty())

        // Reset deletes an existing custom font and clears customName.
        terminalDir.mkdirs()
        File(terminalDir, "font.ttf").writeText("custom")
        assertEquals("font.ttf", TerminalFont.customName(app))
        TerminalFont.reset(app)
        assertFalse(File(terminalDir, "font.ttf").exists())
        assertNull(TerminalFont.customName(app))
    }

    @Test
    fun terminalFont_import_retainsValidatedTypefaceInCacheWithoutReStat() {
        val fontBytes = app.assets.open("fonts/font.ttf").use { it.readBytes() }
        val fontUri = uriFor("bundled-copy.ttf")
        Shadows.shadowOf(app.contentResolver).registerInputStream(fontUri, ByteArrayInputStream(fontBytes))

        val genBefore = TerminalFont.generation.value
        val result = TerminalFont.import(app, fontUri)
        assertEquals(TerminalFont.ImportResult.Ok, result)
        assertEquals(genBefore + 1, TerminalFont.generation.value)

        // The validated Typeface is retained directly in cache on import (not cleared to null),
        // so load() returns it directly without re-stat()ing or re-parsing filesDir/terminal/font.ttf.
        val cachedAfterImport = TerminalFont.cached()
        assertTrue("Expected validated Typeface to be cached immediately after import", cachedAfterImport != null)
        val cachedBeforeDelete = TerminalFont.load(app)
        assertTrue(cachedAfterImport === cachedBeforeDelete)

        val diskFile = File(app.filesDir, "terminal/font.ttf")
        assertTrue(diskFile.isFile)
        assertTrue(diskFile.delete())

        val loadedAfterDiskChange = TerminalFont.load(app)
        assertTrue(
            "TerminalFont.load must serve the cached Typeface without re-stat()ing disk",
            cachedBeforeDelete === loadedAfterDiskChange,
        )

        TerminalFont.reset(app)
        assertNull(TerminalFont.cached())
        assertEquals(genBefore + 2, TerminalFont.generation.value)
    }

    @Test
    fun terminalFont_import_queriesDisplayNameByColumnOutsideCommitLock_withoutBlockingCustomName() {
        val fontBytes = app.assets.open("fonts/font.ttf").use { it.readBytes() }
        val fontUri = uriFor("slow-provider-font.ttf")
        Shadows.shadowOf(app.contentResolver).registerInputStream(fontUri, ByteArrayInputStream(fontBytes))

        val queryEntered = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        fakeProvider.cursors[fontUri] = {
            queryEntered.countDown()
            assertTrue("Timed out waiting to release query", releaseQuery.await(5, TimeUnit.SECONDS))
            // Provider ignores requested projection and returns _id at column 0, DISPLAY_NAME at column 1.
            MatrixCursor(arrayOf("_id", OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf<Any?>("WRONG_COL_0_ID", "JetBrainsMono.ttf"))
            }
        }

        val importResult = AtomicReference<TerminalFont.ImportResult>()
        val importThread = thread {
            importResult.set(TerminalFont.import(app, fontUri))
        }
        assertTrue("Expected TerminalFont.import to invoke ContentProvider.query", queryEntered.await(5, TimeUnit.SECONDS))

        // While ContentProvider.query() is stalled, customName() must NOT block on commitLock.
        val customNameDone = CountDownLatch(1)
        val observedName = AtomicReference<String?>()
        val readerThread = thread {
            observedName.set(TerminalFont.customName(app))
            customNameDone.countDown()
        }
        val didNotBlock = customNameDone.await(1, TimeUnit.SECONDS)
        releaseQuery.countDown()
        importThread.join(5_000)
        readerThread.join(5_000)

        assertTrue(
            "TerminalFont.customName() must not block on commitLock while ContentProvider.query() is in flight",
            didNotBlock,
        )
        assertEquals(TerminalFont.ImportResult.Ok, importResult.get())
        assertEquals(
            "TerminalFont.import must look up DISPLAY_NAME by column index rather than hardcoded column 0",
            "JetBrainsMono.ttf",
            TerminalFont.customName(app),
        )
    }

    @Test
    fun terminalFont_import_sanitizesAndCapsDisplayName_andCustomNameRejectsBlankPrefs() {
        val fontBytes = app.assets.open("fonts/font.ttf").use { it.readBytes() }
        val hostileUri = uriFor("hostile-name-font.ttf")
        Shadows.shadowOf(app.contentResolver).registerInputStream(hostileUri, ByteArrayInputStream(fontBytes))

        val hugeUntrusted = "../../../evil\u001b[31m\r\n\u202e" + "a".repeat(10_000) + ".ttf"
        fakeProvider.cursors[hostileUri] = {
            MatrixCursor(arrayOf("_id", OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf<Any?>("42", hugeUntrusted))
            }
        }

        assertEquals(TerminalFont.ImportResult.Ok, TerminalFont.import(app, hostileUri))
        val savedName = TerminalFont.customName(app)
        assertTrue("Expected sanitized customName to be non-null", savedName != null)
        assertTrue("Expected customName length <= 255, was ${savedName!!.length}", savedName.length <= 255)
        assertEquals(255, savedName.length)
        assertTrue("Expected traversal prefix and control/BiDi chars stripped, was: $savedName", savedName.startsWith("evil[31m"))
        assertFalse(savedName.contains('/'))
        assertFalse(savedName.contains('\\'))
        assertFalse(savedName.contains('\u001b'))
        assertFalse(savedName.contains('\r'))
        assertFalse(savedName.contains('\n'))
        assertFalse(savedName.contains('\u202e'))

        // Blank, control-only, or NUL-containing display names must fall back to "font.ttf".
        for ((path, rawName) in listOf(
            "blank-font" to "   ",
            "control-only-font" to "\u001b\r\n\u202e",
            "nul-font" to "bad\u0000font.ttf",
        )) {
            val uri = uriFor(path)
            Shadows.shadowOf(app.contentResolver).registerInputStream(uri, ByteArrayInputStream(fontBytes))
            fakeProvider.cursors[uri] = {
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                    addRow(arrayOf<Any?>(rawName))
                }
            }
            assertEquals(TerminalFont.ImportResult.Ok, TerminalFont.import(app, uri))
            assertEquals("case=$path", "font.ttf", TerminalFont.customName(app))
        }

        // Pre-existing blank string persisted in SharedPreferences must also fall back to "font.ttf".
        app.getSharedPreferences("akassh_terminal_prefs", Application.MODE_PRIVATE)
            .edit()
            .putString("custom_font_name", "   ")
            .commit()
        assertEquals("font.ttf", TerminalFont.customName(app))
    }

    @Test
    fun terminalFont_resetWhileQueryBlocked_completesImmediatelyAndPreventsStaleResurrection() {
        val fontBytes = app.assets.open("fonts/font.ttf").use { it.readBytes() }
        val fontUri = uriFor("reset-during-query.ttf")
        Shadows.shadowOf(app.contentResolver).registerInputStream(fontUri, ByteArrayInputStream(fontBytes))

        val queryEntered = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        fakeProvider.cursors[fontUri] = {
            queryEntered.countDown()
            assertTrue("Timed out waiting to release query", releaseQuery.await(5, TimeUnit.SECONDS))
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf<Any?>("StaleFont.ttf"))
            }
        }

        val importResult = AtomicReference<TerminalFont.ImportResult>()
        val importThread = thread {
            importResult.set(TerminalFont.import(app, fontUri))
        }
        assertTrue("Expected import to enter ContentProvider.query", queryEntered.await(5, TimeUnit.SECONDS))

        // Reset must NOT block on commitLock while query() is stalled, and must supersede the stale import.
        val resetDone = CountDownLatch(1)
        val resetThread = thread {
            TerminalFont.reset(app)
            resetDone.countDown()
        }
        val resetCompleted = resetDone.await(1, TimeUnit.SECONDS)
        releaseQuery.countDown()
        importThread.join(5_000)
        resetThread.join(5_000)

        assertTrue("TerminalFont.reset must not block while ContentProvider.query is stalled", resetCompleted)
        assertEquals(TerminalFont.ImportResult.Unreadable, importResult.get())
        assertNull("Stale import must not resurrect custom font after reset", TerminalFont.customName(app))
        assertFalse(File(app.filesDir, "terminal/font.ttf").exists())
    }

    /** Streams [totalBytes] deterministic non-zero bytes without allocating a large buffer in memory. */
    private fun syntheticSizedStream(totalBytes: Long): InputStream = object : InputStream() {
        private var remaining = totalBytes

        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining--
            return 0x41
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            b.fill(0x41, off, off + count)
            remaining -= count
            return count
        }
    }

    private class FakeSafContentProvider : ContentProvider() {
        val cursors = HashMap<Uri, () -> Cursor?>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = cursors[uri]?.invoke()

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
