package com.ivarna.akassh.ui

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.terminal.TerminalFont
import com.ivarna.akassh.ui.components.aka.SafFileHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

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
        AppRuntime.resetForTest()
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
