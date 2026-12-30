package com.ivarna.akassh.ui

import android.content.ActivityNotFoundException
import com.ivarna.akassh.core.utils.SafFileHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class SafFileHelperTest {

    @Test
    fun sizeConstants_preserveExpectedLimits() {
        assertEquals(1024 * 1024, SafFileHelper.MAX_SSH_CONFIG_BYTES)
        assertEquals(64 * 1024, SafFileHelper.MAX_PRIVATE_KEY_BYTES)
        assertEquals(50L * 1024 * 1024, SafFileHelper.MAX_FONT_BYTES)
    }

    @Test
    fun readBoundedUtf8Text_acceptsEmptyAndExactMaxBytes() {
        assertEquals("", SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(ByteArray(0)), maxBytes = 0))
        assertEquals("", SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(ByteArray(0)), maxBytes = 64))

        val exactSmall = "0123456789"
        assertEquals(
            exactSmall,
            SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(exactSmall.toByteArray()), maxBytes = 10),
        )

        // Multi-chunk exact boundary (> 8 KB read chunk)
        val exactMultiChunk = "a".repeat(16 * 1024)
        assertEquals(
            exactMultiChunk,
            SafFileHelper.readBoundedUtf8Text(
                ByteArrayInputStream(exactMultiChunk.toByteArray()),
                maxBytes = 16 * 1024,
            ),
        )
    }

    @Test
    fun readBoundedUtf8Text_rejectsMaxBytesPlusOne() {
        assertNull(SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(byteArrayOf('a'.code.toByte())), maxBytes = 0))

        val elevenBytes = "01234567890".toByteArray()
        assertNull(SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(elevenBytes), maxBytes = 10))

        // Multi-chunk overflow by 1 byte
        val multiChunkPlusOne = "a".repeat(16 * 1024 + 1).toByteArray()
        assertNull(SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(multiChunkPlusOne), maxBytes = 16 * 1024))
    }

    @Test
    fun readBoundedUtf8Text_stopsReadingSoonAfterLimitExceeded() {
        var bytesRead = 0
        val infiniteAscii = object : InputStream() {
            override fun read(): Int {
                bytesRead++
                return 'x'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill('x'.code.toByte(), off, off + len)
                bytesRead += len
                return len
            }
        }

        assertNull(SafFileHelper.readBoundedUtf8Text(infiniteAscii, maxBytes = 32))
        assertEquals(33, bytesRead)
    }

    @Test
    fun readBoundedUtf8Text_rejectsNulBytesAtAnyPosition() {
        val cases = listOf(
            byteArrayOf(0),
            byteArrayOf(0, 'a'.code.toByte(), 'b'.code.toByte()),
            byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte()),
            byteArrayOf('a'.code.toByte(), 'b'.code.toByte(), 0),
        )
        for (bytes in cases) {
            assertNull(SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(bytes), maxBytes = bytes.size))
        }
    }

    @Test
    fun readBoundedUtf8Text_acceptsValidMultiByteUtf8AndRejectsInvalidUtf8() {
        val unicode = "Host 茜色-server\n  # café 🔑\n"
        val utf8Bytes = unicode.toByteArray(Charsets.UTF_8)
        assertEquals(unicode, SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(utf8Bytes), maxBytes = utf8Bytes.size))
        // 1 byte shorter than the encoded UTF-8 length must be rejected
        assertNull(SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(utf8Bytes), maxBytes = utf8Bytes.size - 1))

        val invalidSequences = listOf(
            byteArrayOf(0xFF.toByte()), // never valid in UTF-8
            byteArrayOf(0xFE.toByte(), 0xFF.toByte()), // UTF-16 BOM, invalid UTF-8
            byteArrayOf('a'.code.toByte(), 0xC3.toByte()), // truncated 2-byte sequence
            byteArrayOf(0xE2.toByte(), 0x82.toByte()), // truncated 3-byte sequence
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()), // overlong encoding of '/'
            byteArrayOf(0x80.toByte()), // unexpected continuation byte
        )
        for (invalid in invalidSequences) {
            assertNull(SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(invalid), maxBytes = 64))
        }
    }

    @Test
    fun readBoundedUtf8Text_returnsNullOnIoException() {
        val failingAtStart = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("boom")
        }
        assertNull(SafFileHelper.readBoundedUtf8Text(failingAtStart, maxBytes = 64))

        val failingMidStream = object : InputStream() {
            private var first = true
            override fun read(): Int = throw IOException("mid-stream")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (first) {
                    first = false
                    b[off] = 'H'.code.toByte()
                    return 1
                }
                throw IOException("mid-stream")
            }
        }
        assertNull(SafFileHelper.readBoundedUtf8Text(failingMidStream, maxBytes = 64))
    }

    @Test(expected = IllegalArgumentException::class)
    fun readBoundedUtf8Text_rejectsNegativeMaxBytes() {
        SafFileHelper.readBoundedUtf8Text(ByteArrayInputStream(ByteArray(0)), maxBytes = -1)
    }

    @Test
    fun launchSafPicker_handlesActivityNotFoundAndPropagatesOtherExceptions() {
        var launched = false
        var fallbackCalled = false
        val ok = SafFileHelper.launchSafPicker(
            launch = { launched = true },
            onActivityNotFound = { fallbackCalled = true },
        )
        assertTrue(ok)
        assertTrue(launched)
        assertFalse(fallbackCalled)

        var notFoundHandled = false
        val handled = SafFileHelper.launchSafPicker(
            launch = { throw ActivityNotFoundException("No Activity found to handle Intent") },
            onActivityNotFound = { notFoundHandled = true },
        )
        assertFalse(handled)
        assertTrue(notFoundHandled)

        try {
            SafFileHelper.launchSafPicker(
                launch = { throw IllegalStateException("unexpected failure") },
                onActivityNotFound = { fail("onActivityNotFound must not run for unrelated exceptions") },
            )
            fail("Expected IllegalStateException to propagate")
        } catch (_: IllegalStateException) {
            // Expected.
        }
    }

    @Test
    fun sanitizeDisplayName_stripsPathsControlAndBidiChars() {
        assertEquals("id_ed25519", SafFileHelper.sanitizeDisplayName("id_ed25519"))
        assertEquals("id_ed25519", SafFileHelper.sanitizeDisplayName("../../.ssh/id_ed25519"))
        assertEquals("key.pem", SafFileHelper.sanitizeDisplayName("C:\\Users\\akane\\key.pem"))
        assertEquals("mykey", SafFileHelper.sanitizeDisplayName("my\nkey\t"))
        assertEquals("notes[31m.txt", SafFileHelper.sanitizeDisplayName("notes\u001b[31m\r\n.txt"))
        assertEquals("invoicefdp.exe", SafFileHelper.sanitizeDisplayName("invoice\u202efdp.exe"))
        assertEquals("safe.txt", SafFileHelper.sanitizeDisplayName("\ufeff\u2066safe\u2069\u200f\u061c.txt"))
        assertEquals("tag.txt", SafFileHelper.sanitizeDisplayName("tag\uDB40\uDC01.txt"))
        assertEquals("line.txt", SafFileHelper.sanitizeDisplayName("line\u2028\u2029.txt"))
        assertNull(SafFileHelper.sanitizeDisplayName(null))
        assertNull(SafFileHelper.sanitizeDisplayName(""))
        assertNull(SafFileHelper.sanitizeDisplayName("   "))
        assertNull(SafFileHelper.sanitizeDisplayName("."))
        assertNull(SafFileHelper.sanitizeDisplayName(".."))
        assertNull(SafFileHelper.sanitizeDisplayName(".\u202e."))
        assertNull(SafFileHelper.sanitizeDisplayName("\u001b\r\n\u202e"))
        assertNull(SafFileHelper.sanitizeDisplayName("bad\u0000name"))
    }

    @Test
    fun truncateCodePoints_preservesSurrogatePairsAtBoundary() {
        assertEquals("abc", SafFileHelper.truncateCodePoints("abc", 5))
        assertEquals("abc", SafFileHelper.truncateCodePoints("abcdef", 3))
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units
        assertEquals("a", SafFileHelper.truncateCodePoints("a${emoji}z", 2))
        assertEquals("a$emoji", SafFileHelper.truncateCodePoints("a${emoji}z", 3))
    }
}
