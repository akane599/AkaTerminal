package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.ssh.SshDirectStream
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ServerSocketFactory
import com.jcraft.jsch.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun afterClose_connectedFailsImmediatelyWithoutOpeningNewChannel() {
        val openChannelCalls = AtomicInteger(0)
        val connectCalls = AtomicInteger(0)
        val lease = RecordingSftpLease(openChannelCalls) { StubChannelSftp(connectCalls) }

        val sftp = JschSftpChannel(lease, connectTimeoutMs = 5_000)
        assertEquals(1, openChannelCalls.get())
        assertEquals(1, connectCalls.get())

        sftp.close()
        assertNull(sftp.activeChannel)

        for (op in listOf<() -> Unit>(
            { sftp.rm("/remote/.stage/upload.tmp") },
            { sftp.rmdir("/remote/.stage") },
            { sftp.pwd() },
        )) {
            val error = runCatching(op).exceptionOrNull()
            assertTrue("Expected IOException after close, got $error", error is IOException)
            assertEquals("The SFTP session is closed", error?.message)
        }

        assertEquals("Must not open any new SFTP channels after close()", 1, openChannelCalls.get())
        assertEquals("Must not connect any new SFTP channels after close()", 1, connectCalls.get())
    }

    @Test
    fun concurrentCloseDuringReconnect_discardsChannelAndNeverReopens() {
        val openChannelCalls = AtomicInteger(0)
        val connectCalls = AtomicInteger(0)
        lateinit var sftp: JschSftpChannel
        var secondChannel: StubChannelSftp? = null
        val lease = RecordingSftpLease(openChannelCalls) {
            StubChannelSftp(connectCalls) {
                if (connectCalls.get() == 2) {
                    secondChannel = this
                    sftp.close()
                }
            }
        }

        sftp = JschSftpChannel(lease, connectTimeoutMs = 5_000)
        // Force channel discard as on a transport failure so the next call reconnects.
        sftp.handleSftpException(
            "/remote/file",
            SftpException(ChannelSftp.SSH_FX_FAILURE, "transport error", IOException("eof")),
        )
        assertNull(sftp.activeChannel)

        val err = runCatching { sftp.pwd() }.exceptionOrNull()
        assertTrue("Expected IOException when closed during reconnect", err is IOException)
        assertEquals("The SFTP session is closed", err?.message)
        assertFalse("Reconnected channel must be disconnected after concurrent close()", secondChannel!!.isConnected)
        assertNull(sftp.activeChannel)

        // Subsequent cleanup call must make 0 additional openChannel attempts.
        val after = runCatching { sftp.rm("/remote/staged") }.exceptionOrNull()
        assertTrue(after is IOException)
        assertEquals(2, openChannelCalls.get())
        assertEquals(2, connectCalls.get())
    }

    private class StubChannelSftp(
        private val connectCalls: AtomicInteger,
        private val onConnect: StubChannelSftp.() -> Unit = {},
    ) : ChannelSftp() {
        @Volatile
        private var connectedFlag = false

        override fun connect(connectTimeout: Int) {
            connectCalls.incrementAndGet()
            connectedFlag = true
            onConnect()
        }

        override fun isConnected(): Boolean = connectedFlag

        override fun disconnect() {
            connectedFlag = false
        }

        override fun pwd(): String = "/remote"

        override fun rm(path: String) = Unit

        override fun rmdir(path: String) = Unit
    }

    private class RecordingSftpLease(
        private val openChannelCalls: AtomicInteger,
        private val createChannel: () -> ChannelSftp,
    ) : SshSessionLease {
        override val hostProfile = host("web")
        override val resolvedRemoteAddress = "192.0.2.1"
        override val isConnected = true

        override fun setKeepAliveSeconds(seconds: Int) = Unit

        override fun openChannel(type: String): Channel {
            assertEquals("sftp", type)
            openChannelCalls.incrementAndGet()
            return createChannel()
        }

        override fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream =
            error("unused")

        override fun setPortForwardingL(
            bindAddress: String,
            lport: Int,
            host: String,
            rport: Int,
            serverSocketFactory: ServerSocketFactory?,
            connectTimeoutMs: Int,
        ): Int = error("unused")

        override fun delPortForwardingL(bindAddress: String, lport: Int) = error("unused")

        override fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int) =
            error("unused")

        override fun delPortForwardingR(bindAddress: String?, rport: Int) = error("unused")

        override fun close() = Unit
    }
}
