package com.ivarna.akassh.core.sftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class JschSftpChannelTest {

    @Test
    fun `literal escapes glob wildcards and backslashes while leaving other characters intact`() {
        val cases = mapOf(
            "/home/akane/file.txt" to "/home/akane/file.txt",
            "/dir/*" to """/dir/\*""",
            "/dir/?" to """/dir/\?""",
            """/dir/a\b""" to """/dir/a\\b""",
            """/dir/\*""" to """/dir/\\\*""",
            """/dir/\\?""" to """/dir/\\\\\?""",
            "/a [strange] *dir?/file?" to """/a [strange] \*dir\?/file\?""",
            "/ü/日本/name with spaces" to "/ü/日本/name with spaces",
            "" to "",
        )
        for ((input, expected) in cases) {
            assertEquals(input, expected, JschSftpChannel.literal(input))
        }
    }

    @Test
    fun `StreamGuard invokes onFailure on IOException and latches closed`() {
        var failures = 0
        val guard = JschSftpChannel.StreamGuard { failures++ }

        assertEquals(42, guard.run { 42 })
        assertEquals(0, failures)

        val boom = IOException("broken pipe")
        val caught = runCatching { guard.run<Int> { throw boom } }.exceptionOrNull()
        assertTrue(caught === boom)
        assertEquals(1, failures)

        // Subsequent operations fail immediately without running or invoking onFailure again.
        var bodyRan = false
        val after = runCatching { guard.run { bodyRan = true } }.exceptionOrNull()
        assertTrue(after is IOException)
        assertEquals("The stream is closed", after?.message)
        assertEquals(false, bodyRan)
        assertEquals(1, failures)

        // Closing after failure is a no-op.
        guard.close { bodyRan = true }
        assertEquals(false, bodyRan)
        assertEquals(1, failures)
    }

    @Test
    fun `StreamGuard wraps non-IOException failures in IOException and discards once`() {
        var failures = 0
        val guard = JschSftpChannel.StreamGuard { failures++ }

        val caught = runCatching {
            guard.run<Unit> { throw IllegalStateException("corrupt framing") }
        }.exceptionOrNull()

        assertTrue(caught is IOException)
        assertTrue(caught?.cause is IllegalStateException)
        assertEquals(1, failures)
    }

    @Test
    fun `StreamGuard close runs once and prevents later reads or writes`() {
        var closeCalls = 0
        var failures = 0
        val guard = JschSftpChannel.StreamGuard { failures++ }

        guard.close { closeCalls++ }
        guard.close { closeCalls++ }

        assertEquals(1, closeCalls)
        assertEquals(0, failures)
        try {
            guard.run { 1 }
            fail("Expected IOException after close")
        } catch (e: IOException) {
            assertEquals("The stream is closed", e.message)
        }
        assertEquals(0, failures)
    }
}
