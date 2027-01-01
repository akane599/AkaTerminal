package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.sftp.JschSftpChannel.Companion.toAttributes
import com.ivarna.akassh.core.ssh.SshDirectStream
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ServerSocketFactory
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Vector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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

    @Test
    fun closeDuringRead_disconnectsOnlyOnceTheReadIsOver() {
        val stub = StubChannelSftp(AtomicInteger(0))
        val sftp = JschSftpChannel(RecordingSftpLease(AtomicInteger(0)) { stub }, 5_000, closeWaitMs = 10_000)
        val reading = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        var wasConnected = false
        stub.inputToReturn = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                assertTrue(finishRead.await(5, TimeUnit.SECONDS))
                wasConnected = stub.isConnected
                return 1
            }
        }
        val input = sftp.openRead("/remote/file")
        val reader = thread { input.read() }
        assertTrue(reading.await(5, TimeUnit.SECONDS))

        val closer = thread { sftp.close() }
        awaitBlockedOrDone(closer)
        finishRead.countDown()
        reader.join(5_000)
        closer.join(5_000)

        assertTrue("The channel was closed while a read could still send", wasConnected)
        assertFalse(stub.isConnected)
        assertEquals("The SFTP session is closed", runCatching { input.read() }.exceptionOrNull()?.message)
    }

    @Test
    fun closeDuringAListing_endsItWithTheEntriesAtHand() {
        val stub = StubChannelSftp(AtomicInteger(0))
        val sftp = JschSftpChannel(RecordingSftpLease(AtomicInteger(0)) { stub }, 5_000, closeWaitMs = 10_000)
        val listing = CountDownLatch(1)
        val finishBatch = CountDownLatch(1)
        var answer: Int? = null
        var wasConnected = false
        stub.onList = { selector ->
            listing.countDown()
            assertTrue(finishBatch.await(5, TimeUnit.SECONDS))
            answer = selector.select(stub.entry("file"))
            wasConnected = stub.isConnected
        }
        var failure: Throwable? = null
        val lister = thread { failure = runCatching { sftp.list("/remote") }.exceptionOrNull() }
        assertTrue(listing.await(5, TimeUnit.SECONDS))

        val closer = thread { sftp.close() }
        awaitBlockedOrDone(closer)
        finishBatch.countDown()
        lister.join(5_000)
        closer.join(5_000)

        assertEquals("JSch would ask for the next batch", ChannelSftp.LsEntrySelector.BREAK, answer)
        assertTrue("The channel was closed while the listing could still send", wasConnected)
        assertFalse(stub.isConnected)
        assertEquals("The SFTP session is closed", failure?.message)
    }

    @Test
    fun closeDuringAWrite_sendsNoFurtherPacket() {
        val stub = StubChannelSftp(AtomicInteger(0))
        val sftp = JschSftpChannel(RecordingSftpLease(AtomicInteger(0)) { stub }, 5_000, closeWaitMs = 10_000)
        val writing = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val written = ByteArrayOutputStream()
        stub.outputToReturn = object : OutputStream() {
            override fun write(b: Int) = error("Too slow")

            override fun write(b: ByteArray, off: Int, len: Int) {
                writing.countDown()
                assertTrue(finishWrite.await(5, TimeUnit.SECONDS))
                written.write(b, off, len)
            }
        }
        val output = sftp.openWrite("/remote/file")
        var failure: Throwable? = null
        val writer = thread { failure = runCatching { output.write(ByteArray(64 * 1024)) }.exceptionOrNull() }
        assertTrue(writing.await(5, TimeUnit.SECONDS))

        val closer = thread { sftp.close() }
        awaitBlockedOrDone(closer)
        finishWrite.countDown()
        writer.join(5_000)
        closer.join(5_000)

        assertTrue("More than one packet: ${written.size()}", written.size() in 1..32 * 1024)
        assertEquals("The SFTP session is closed", failure?.message)
    }

    @Test
    fun closeDuringAStuckRead_disconnectsAfterAShortWait() {
        val stub = StubChannelSftp(AtomicInteger(0))
        val sftp = JschSftpChannel(RecordingSftpLease(AtomicInteger(0)) { stub }, 5_000, closeWaitMs = 20)
        val reading = CountDownLatch(1)
        stub.inputToReturn = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                // Like JSch's pipe: only the disconnect ends it.
                assertTrue(stub.disconnected.await(5, TimeUnit.SECONDS))
                throw IOException("Pipe closed")
            }
        }
        val input = sftp.openRead("/remote/file")
        var failure: Throwable? = null
        val reader = thread { failure = runCatching { input.read() }.exceptionOrNull() }
        assertTrue(reading.await(5, TimeUnit.SECONDS))

        sftp.close()
        reader.join(5_000)

        assertFalse(stub.isConnected)
        assertEquals("Pipe closed", failure?.message)
    }

    @Test
    fun chown_runsChgrpBeforeChown_escapesWildcards_andStopsIfChgrpFails() {
        val openChannelCalls = AtomicInteger(0)
        val connectCalls = AtomicInteger(0)
        val stub = StubChannelSftp(connectCalls)
        val sftp = JschSftpChannel(RecordingSftpLease(openChannelCalls) { stub }, connectTimeoutMs = 5_000)

        sftp.chown("""/dir/a*b?c\d""", uid = 1001, gid = 2002)
        assertEquals(
            listOf("""chgrp:2002:/dir/a\*b\?c\\d""", """chown:1001:/dir/a\*b\?c\\d"""),
            stub.recordedOps,
        )

        // If chgrp fails with a server permission error, chown must not run and the channel stays reusable.
        stub.recordedOps.clear()
        stub.chgrpError = SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "denied")
        val error = runCatching { sftp.chown("/dir/file", uid = 1001, gid = 2002) }.exceptionOrNull()
        assertTrue("Expected IOException, got $error", error is IOException)
        assertTrue(error?.message.orEmpty().contains("Permission denied"))
        assertEquals(listOf("chgrp:2002:/dir/file"), stub.recordedOps)
        assertNotNull("Server-side SftpException without cause must not discard active channel", sftp.activeChannel)
    }

    @Test
    fun toAttributes_handlesUnsignedMTimeAndMissingFlags() {
        // Unset flags: mode, uid, gid are null; type predicates false.
        val empty = SftpATTRS().toAttributes()
        assertFalse(empty.isDirectory)
        assertFalse(empty.isSymlink)
        assertEquals(0L, empty.sizeBytes)
        assertEquals(0L, empty.modifiedEpochSec)
        assertNull(empty.mode)
        assertNull(empty.uid)
        assertNull(empty.gid)

        // Unsigned 32-bit mTime values (post-2038 bit 31 set, and max uint32 in 2106) stay positive.
        val year2038 = SftpATTRS().apply { setACMODTIME(0, Int.MIN_VALUE) }.toAttributes()
        assertEquals(0x8000_0000L, year2038.modifiedEpochSec)
        assertNull(year2038.mode)
        assertNull(year2038.uid)
        assertNull(year2038.gid)

        val year2106 = SftpATTRS().apply { setACMODTIME(0, -1) }.toAttributes()
        assertEquals(0xFFFF_FFFFL, year2106.modifiedEpochSec)

        // UID/GID set (including root 0/0) without PERMISSIONS flag keeps mode null.
        val uidGidOnly = SftpATTRS().apply { setUIDGID(0, 0) }.toAttributes()
        assertEquals(0, uidGidOnly.uid)
        assertEquals(0, uidGidOnly.gid)
        assertNull(uidGidOnly.mode)

        // Regular file with setuid bit (0104755): mode keeps 0xfff (04755), strips file-type bits.
        val suidFile = attrsWithMode(0b100_000_100_111_101_101, size = 4096L, uid = 1000, gid = 100, mTime = 1_700_000_000)
            .toAttributes()
        assertFalse(suidFile.isDirectory)
        assertFalse(suidFile.isSymlink)
        assertEquals(4096L, suidFile.sizeBytes)
        assertEquals(1_700_000_000L, suidFile.modifiedEpochSec)
        assertEquals(0b100_111_101_101, suidFile.mode) // 04755
        assertEquals(1000, suidFile.uid)
        assertEquals(100, suidFile.gid)
        assertTrue(suidFile.permissionsString.isNotEmpty())

        // Directory (0040755) and symlink (0120777) flags without UID/GID.
        val dir = attrsWithMode(0x41ED).toAttributes() // 0040755
        assertTrue(dir.isDirectory)
        assertFalse(dir.isSymlink)
        assertEquals(0x1ED, dir.mode)
        assertNull(dir.uid)
        assertNull(dir.gid)

        val link = attrsWithMode(0xA1FF).toAttributes() // 0120777
        assertFalse(link.isDirectory)
        assertTrue(link.isSymlink)
        assertEquals(0x1FF, link.mode)
    }

    @Test
    fun handleSftpException_mapsStatusCodes_andDiscardsOnlyWhenCausePresent() {
        val openChannelCalls = AtomicInteger(0)
        val connectCalls = AtomicInteger(0)
        val stub = StubChannelSftp(connectCalls)
        val sftp = JschSftpChannel(RecordingSftpLease(openChannelCalls) { stub }, connectTimeoutMs = 5_000)

        val noSuchFile = sftp.handleSftpException("/missing", SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "no file"))
        assertTrue(noSuchFile is FileNotFoundException)
        assertEquals("/missing: No such file or directory", noSuchFile.message)
        assertNotNull("Missing file error without cause must not discard channel", sftp.activeChannel)

        val denied = sftp.handleSftpException("/secret", SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "denied"))
        assertFalse(denied is FileNotFoundException)
        assertEquals("/secret: Permission denied", denied.message)
        assertNotNull("Permission denied without cause must not discard channel", sftp.activeChannel)

        val serverFailure = sftp.handleSftpException("/op", SftpException(ChannelSftp.SSH_FX_FAILURE, "disk full"))
        assertEquals("/op: disk full", serverFailure.message)
        assertNotNull("Server failure without cause must not discard channel", sftp.activeChannel)

        val transportFailure = sftp.handleSftpException(
            "/broken",
            SftpException(ChannelSftp.SSH_FX_FAILURE, "eof", IOException("pipe broken")),
        )
        assertEquals("/broken: eof", transportFailure.message)
        assertNull("SftpException with transport cause must discard active channel", sftp.activeChannel)
        assertFalse("Discarded channel must be disconnected", stub.isConnected)
    }

    @Test
    fun wildcardEscaping_andGuardedStreams_escapeGlobOps_keepRealpathMkdirLiteral_andDiscardOnError() {
        val openChannelCalls = AtomicInteger(0)
        val connectCalls = AtomicInteger(0)
        val stub = StubChannelSftp(connectCalls)
        val sftp = JschSftpChannel(RecordingSftpLease(openChannelCalls) { stub }, connectTimeoutMs = 5_000)

        val globPath = """/a*b?c\d"""
        val escapedPath = """/a\*b\?c\\d"""
        sftp.stat(globPath)
        sftp.lstat(globPath)
        sftp.chmod(globPath, 0x1A4)
        sftp.rename(globPath, """/x*y""")
        sftp.rm(globPath)
        sftp.rmdir(globPath)
        sftp.list(globPath)
        assertEquals(globPath, sftp.realpath(globPath))
        sftp.mkdir(globPath)

        assertEquals(
            listOf(
                "stat:$escapedPath",
                "lstat:$escapedPath",
                "chmod:420:$escapedPath",
                """rename:$escapedPath:/x\*y""",
                "rm:$escapedPath",
                "rmdir:$escapedPath",
                "ls:$escapedPath",
                "realpath:$globPath",
                "mkdir:$globPath",
            ),
            stub.recordedOps,
        )

        // GuardedInput discards channel when underlying read fails.
        stub.inputToReturn = object : InputStream() {
            override fun read(): Int = throw IOException("truncated read")
        }
        val input = sftp.openRead(globPath)
        assertEquals("get:$escapedPath", stub.recordedOps.last())
        assertTrue(runCatching { input.read() }.exceptionOrNull() is IOException)
        assertNull("Failed read on GuardedInput must discard channel", sftp.activeChannel)

        // GuardedOutput reconnects and discards channel when underlying write fails.
        stub.outputToReturn = object : OutputStream() {
            override fun write(b: Int) = throw IOException("broken write")
        }
        val output = sftp.openWrite(globPath)
        assertEquals("put:$escapedPath", stub.recordedOps.last())
        assertNotNull(sftp.activeChannel)
        assertTrue(runCatching { output.write(1) }.exceptionOrNull() is IOException)
        assertNull("Failed write on GuardedOutput must discard channel", sftp.activeChannel)
    }

    private fun awaitBlockedOrDone(thread: Thread) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != Thread.State.TIMED_WAITING && thread.isAlive) {
            check(System.nanoTime() < end) { "Waited too long" }
            Thread.onSpinWait()
        }
    }

    private fun attrsWithMode(
        rawPermissions: Int,
        size: Long? = null,
        uid: Int? = null,
        gid: Int? = null,
        mTime: Int? = null,
    ): SftpATTRS {
        val attrs = SftpATTRS()
        size?.let { attrs.setSIZE(it) }
        if (uid != null && gid != null) attrs.setUIDGID(uid, gid)
        mTime?.let { attrs.setACMODTIME(0, it) }
        attrs.setPERMISSIONS(rawPermissions)
        // setPERMISSIONS sets SSH_FILEXFER_ATTR_PERMISSIONS but masks off file-type bits; restore them.
        SftpATTRS::class.java.getDeclaredField("permissions").apply {
            isAccessible = true
            setInt(attrs, rawPermissions)
        }
        return attrs
    }

    private class StubChannelSftp(
        private val connectCalls: AtomicInteger,
        private val onConnect: StubChannelSftp.() -> Unit = {},
    ) : ChannelSftp() {
        @Volatile
        private var connectedFlag = false
        val recordedOps = mutableListOf<String>()
        val disconnected = CountDownLatch(1)
        var chgrpError: SftpException? = null
        var onList: (LsEntrySelector) -> Unit = {}
        var inputToReturn: InputStream = ByteArrayInputStream(ByteArray(0))
        var outputToReturn: OutputStream = ByteArrayOutputStream()

        override fun connect(connectTimeout: Int) {
            connectCalls.incrementAndGet()
            connectedFlag = true
            onConnect()
        }

        override fun isConnected(): Boolean = connectedFlag

        override fun disconnect() {
            connectedFlag = false
            disconnected.countDown()
        }

        override fun pwd(): String = "/remote"

        fun entry(name: String): LsEntry = LsEntry::class.java.declaredConstructors.single()
            .apply { isAccessible = true }
            .newInstance(name, name, SftpATTRS()) as LsEntry

        override fun ls(path: String): Vector<LsEntry> = Vector<LsEntry>().also { entries ->
            ls(path) {
                entries += it
                LsEntrySelector.CONTINUE
            }
        }

        override fun ls(path: String, selector: LsEntrySelector) {
            recordedOps += "ls:$path"
            onList(selector)
        }

        override fun stat(path: String): SftpATTRS {
            recordedOps += "stat:$path"
            return SftpATTRS()
        }

        override fun lstat(path: String): SftpATTRS {
            recordedOps += "lstat:$path"
            return SftpATTRS()
        }

        override fun realpath(path: String): String {
            recordedOps += "realpath:$path"
            return path
        }

        override fun get(src: String): InputStream {
            recordedOps += "get:$src"
            return inputToReturn
        }

        override fun put(dst: String): OutputStream {
            recordedOps += "put:$dst"
            return outputToReturn
        }

        override fun mkdir(path: String) {
            recordedOps += "mkdir:$path"
        }

        override fun rename(oldpath: String, newpath: String) {
            recordedOps += "rename:$oldpath:$newpath"
        }

        override fun chmod(permissions: Int, path: String) {
            recordedOps += "chmod:$permissions:$path"
        }

        override fun chgrp(gid: Int, path: String) {
            recordedOps += "chgrp:$gid:$path"
            chgrpError?.let { throw it }
        }

        override fun chown(uid: Int, path: String) {
            recordedOps += "chown:$uid:$path"
        }

        override fun rm(path: String) {
            recordedOps += "rm:$path"
        }

        override fun rmdir(path: String) {
            recordedOps += "rmdir:$path"
        }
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
