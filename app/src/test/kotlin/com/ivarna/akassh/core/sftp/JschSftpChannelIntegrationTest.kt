package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.RealServerTestGate
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeKnownHosts
import com.ivarna.akassh.core.ssh.HostKeyVerifier
import com.ivarna.akassh.core.ssh.JschDialer
import com.ivarna.akassh.core.ssh.SshConnectionManager
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.SshKeyManager
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/**
 * Exercises [JschSftpChannel] against a real local OpenSSH `sshd` + `sftp-server`; skips locally
 * when absent, fails in CI or when `-Dakassh.requireRealServerTests=true`.
 */
class JschSftpChannelIntegrationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: Process
    private lateinit var manager: SshConnectionManager
    private lateinit var profile: HostProfile
    private lateinit var lookup: HostLookup
    private lateinit var sshdLog: File

    @Before
    fun startServer() {
        RealServerTestGate.require(
            File(SSHD).canExecute() && File(SFTP_SERVER).canExecute(),
            "Missing executable $SSHD or $SFTP_SERVER",
        )
        val hostKey = temp.newFile("host_key").apply {
            writeText(SshKeyManager.generateKey("host", KeyAlgorithm.ED25519).privateKeyPem)
            Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        val key = SshKeyManager.generateKey("user", KeyAlgorithm.ED25519)
        val authorized = temp.newFile("authorized_keys").apply { writeText(key.publicKeyOpenSsh + "\n") }
        val port = ServerSocket(0).use { it.localPort }
        val config = temp.newFile("sshd_config").apply {
            writeText(
                """
                ListenAddress 127.0.0.1:$port
                HostKey $hostKey
                AuthorizedKeysFile $authorized
                PidFile none
                StrictModes no
                UsePAM no
                LogLevel DEBUG1
                Subsystem sftp $SFTP_SERVER
                """.trimIndent() + "\n",
            )
        }
        sshdLog = temp.newFile("sshd.log")
        server = ProcessBuilder(SSHD, "-D", "-e", "-f", config.path)
            .redirectErrorStream(true)
            .redirectOutput(sshdLog)
            .start()
        awaitTrue { runCatching { Socket("127.0.0.1", port).close() }.isSuccess || !server.isAlive }
        RealServerTestGate.require(
            server.isAlive,
            if (server.isAlive) "" else "sshd doesn't run without root here: ${sshdLog.readText().trim()}",
        )

        profile = HostProfile(
            id = "local-sftp",
            name = "local-sftp",
            hostname = "127.0.0.1",
            port = port,
            username = System.getProperty("user.name").orEmpty(),
            authMethod = AuthMethod.KEY,
            keyId = key.id,
        )
        lookup = object : HostLookup {
            override fun findHost(hostId: String): HostProfile? = profile.takeIf { it.id == hostId }
            override fun findKey(keyId: String): SshKeyRecord = key
        }
        manager = SshConnectionManager(
            JschDialer(HostKeyVerifier(FakeKnownHosts())),
            Dispatchers.IO,
        )
    }

    @After
    fun stopServer() {
        if (::manager.isInitialized) manager.closeAll()
        if (::server.isInitialized) server.destroy()
    }

    @Test(timeout = TIMEOUT_MS)
    fun globMetacharacterFilenames_affectOnlyExactFile() = runBlocking {
        val dir = temp.newFolder("glob-test")
        val star = File(dir, "*").apply { writeText("star-content") }
        val qmark = File(dir, "?").apply { writeText("qmark-content") }
        val backslash = File(dir, """a\b""").apply { writeText("backslash-content") }
        val pattern = File(dir, "a*b").apply { writeText("pattern-content") }
        val keep = File(dir, "keep.txt").apply { writeText("keep-content") }
        Files.setPosixFilePermissions(keep.toPath(), PosixFilePermissions.fromString("rw-r--r--"))

        val starDir = File(dir, "*dir").apply { mkdir() }
        File(starDir, "inside.txt").writeText("inside-star-dir")
        val qmarkDir = File(dir, "?dir").apply { mkdir() }
        val keepDir = File(dir, "keep-dir").apply { mkdir() }
        val safeInKeepDir = File(keepDir, "safe.txt").apply { writeText("safe-content") }

        val session = SftpRepository(manager).open(profile, lookup, FakeInteraction())
        try {
            // list sees every literal metacharacter filename
            val listed = session.list(dir.path).map { it.name }.toSet()
            assertEquals(setOf("*", "?", """a\b""", "a*b", "keep.txt", "*dir", "?dir", "keep-dir"), listed)

            // download reads exact metacharacter files
            val starOut = ByteArrayOutputStream()
            session.download(star.path, starOut)
            assertEquals("star-content", starOut.toString(Charsets.UTF_8.name()))

            val backslashOut = ByteArrayOutputStream()
            session.download(backslash.path, backslashOut)
            assertEquals("backslash-content", backslashOut.toString(Charsets.UTF_8.name()))

            // rename moves only `?` without touching siblings
            val renamedQmark = File(dir, "renamed?")
            session.rename(qmark.path, renamedQmark.path)
            assertFalse(qmark.exists())
            assertEquals("qmark-content", renamedQmark.readText())
            assertEquals("keep-content", keep.readText())

            // chmod via JschSftpChannel affects only `a*b`, not `keep.txt`
            val lease = manager.acquire(profile, lookup, FakeInteraction())
            try {
                JschSftpChannel(lease, 5_000).use { raw ->
                    raw.chmod(pattern.path, 0x180)
                }
            } finally {
                lease.close()
            }
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(pattern.toPath())))
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(keep.toPath())))

            // delete("*") removes ONLY the literal `*` file, leaving every sibling untouched
            session.delete(star.path)
            assertFalse(star.exists())
            assertTrue(keep.exists())
            assertEquals("keep-content", keep.readText())
            assertEquals("qmark-content", renamedQmark.readText())
            assertEquals("backslash-content", backslash.readText())
            assertEquals("pattern-content", pattern.readText())

            // delete("*dir", recursive = true) removes ONLY `*dir`, leaving `?dir` and `keep-dir` intact
            session.delete(starDir.path, recursive = true)
            assertFalse(starDir.exists())
            assertTrue(qmarkDir.exists())
            assertTrue(keepDir.exists())
            assertEquals("safe-content", safeInKeepDir.readText())

            // non-recursive delete of empty `?dir` removes only `?dir`
            session.delete(qmarkDir.path, recursive = false)
            assertFalse(qmarkDir.exists())
            assertTrue(keepDir.exists())
            assertEquals("safe-content", safeInKeepDir.readText())
        } finally {
            session.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun abortedDownload_recoversCleanlyOnSameSession() = runBlocking {
        val dir = temp.newFolder("abort-download")
        val payload = ByteArray(2 * 1024 * 1024) { (it * 31).toByte() }
        val bigFile = File(dir, "big.bin").apply { writeBytes(payload) }
        File(dir, "sibling.txt").writeText("ok")

        val session = SftpRepository(manager).open(profile, lookup, FakeInteraction())
        try {
            val failingOutput = object : OutputStream() {
                private var written = 0
                override fun write(b: Int) {
                    write(byteArrayOf(b.toByte()), 0, 1)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    written += len
                    if (written >= 128 * 1024) throw IOException("Local storage full")
                }
            }
            val failure = runCatching { session.download(bigFile.path, failingOutput) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("Local storage full", failure?.message)

            // Subsequent operations on the same session must succeed cleanly without hanging or desync.
            assertTrue(session.pwd().startsWith("/"))
            assertEquals(setOf("big.bin", "sibling.txt"), session.list(dir.path).map { it.name }.toSet())

            val full = ByteArrayOutputStream()
            session.download(bigFile.path, full)
            assertArrayEquals(payload, full.toByteArray())
        } finally {
            session.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun streamErrorAndTransportException_discardChannelAndReopenCleanly() = runBlocking {
        val dir = temp.newFolder("channel-recovery")
        val payload = ByteArray(2 * 1024 * 1024) { (it * 17).toByte() }
        val bigFile = File(dir, "big.bin").apply { writeBytes(payload) }

        val lease = manager.acquire(profile, lookup, FakeInteraction())
        try {
            JschSftpChannel(lease, 5_000).use { channel ->
                val first = channel.activeChannel
                assertNotNull(first)

                // A normal server refusal (no cause) must keep the healthy channel alive.
                val missing = runCatching { channel.stat(File(dir, "does-not-exist").path) }.exceptionOrNull()
                assertTrue(missing is FileNotFoundException)
                assertSame(first, channel.activeChannel)

                // An SftpException with a non-null cause indicates a transport/protocol error and must discard.
                val transportErr = channel.handleSftpException(
                    bigFile.path,
                    SftpException(ChannelSftp.SSH_FX_FAILURE, "transport failure", IOException("eof")),
                )
                assertTrue(transportErr.message.orEmpty().contains("transport failure"))
                assertNull(channel.activeChannel)

                // Next call transparently opens a fresh ChannelSftp.
                assertTrue(channel.pwd().startsWith("/"))
                val second = channel.activeChannel
                assertNotNull(second)
                assertNotSame(first, second)

                // Mid-download stream error triggers StreamGuard -> discard() -> latches stream closed.
                val input = channel.openRead(bigFile.path)
                val buf = ByteArray(4096)
                assertTrue(input.read(buf) > 0)
                second!!.disconnect()
                val readFailure = runCatching {
                    while (input.read(buf) >= 0) {
                        // Drain buffered bytes until JSch sees the disconnected channel.
                    }
                    input.close()
                }.exceptionOrNull()
                assertTrue(
                    "Expected IOException after mid-download channel disconnect, got $readFailure",
                    readFailure is IOException,
                )
                assertNull(channel.activeChannel)
                val afterClosed = runCatching { input.read(buf) }.exceptionOrNull()
                assertTrue(afterClosed is IOException)
                assertEquals("The stream is closed", afterClosed?.message)

                // Subsequent operations reopen a brand-new healthy ChannelSftp and return intact data.
                assertTrue(channel.pwd().startsWith("/"))
                val third = channel.activeChannel
                assertNotNull(third)
                assertNotSame(second, third)
                assertTrue(third!!.isConnected)
                assertEquals(setOf("big.bin"), channel.list(dir.path).map { it.name }.filter { it != "." && it != ".." }.toSet())

                // Mid-upload server write error (/dev/full -> ENOSPC) triggers GuardedOutput -> discard() -> recovers.
                val devFull = File("/dev/full")
                RealServerTestGate.require(
                    devFull.exists() && devFull.canWrite(),
                    "Writable /dev/full required to verify SFTP server ENOSPC error recovery",
                )
                val output = channel.openWrite(devFull.path)
                val writeFailure = runCatching {
                    output.write(ByteArray(64 * 1024) { 2 })
                    output.close()
                }.exceptionOrNull()
                assertTrue("Expected IOException writing to /dev/full, got $writeFailure", writeFailure is IOException)
                assertNull(channel.activeChannel)
                val afterDevFullClosed = runCatching { output.write(1) }.exceptionOrNull()
                assertTrue(afterDevFullClosed is IOException)
                assertEquals("The stream is closed", afterDevFullClosed?.message)

                assertTrue(channel.pwd().startsWith("/"))
                val fourth = channel.activeChannel
                assertNotNull(fourth)
                assertNotSame(third, fourth)
                assertTrue(fourth!!.isConnected)
                val verifyOut = ByteArrayOutputStream()
                channel.openRead(bigFile.path).use { it.copyTo(verifyOut) }
                assertArrayEquals(payload, verifyOut.toByteArray())
            }
        } finally {
            lease.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun writingAfterClose_failsWithoutEndingTheConnection() = runBlocking {
        val file = temp.newFile("upload.bin")
        val lease = manager.acquire(profile, lookup, FakeInteraction())
        try {
            val channel = JschSftpChannel(lease, 5_000)
            val output = channel.openWrite(file.path)
            output.write(ByteArray(64 * 1024))
            channel.close()
            awaitChannelFreed()

            val failure = runCatching { output.write(ByteArray(64 * 1024)) }.exceptionOrNull()

            // sshd ends the whole connection over data for a channel that is gone.
            JschSftpChannel(lease, 5_000).use { assertTrue(it.pwd().startsWith("/")) }
            assertEquals("The SFTP session is closed", failure?.message)
        } finally {
            lease.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun closingADownloadAfterClose_doesNotEndTheConnection() = runBlocking {
        val file = temp.newFile("download.bin").apply { writeBytes(ByteArray(2 * 1024 * 1024)) }
        val lease = manager.acquire(profile, lookup, FakeInteraction())
        try {
            val channel = JschSftpChannel(lease, 5_000)
            val input = channel.openRead(file.path)
            assertTrue(input.read(ByteArray(64 * 1024)) > 0)
            channel.close()
            awaitChannelFreed()

            val failure = runCatching { input.close() }.exceptionOrNull()

            JschSftpChannel(lease, 5_000).use { assertTrue(it.pwd().startsWith("/")) }
            assertEquals("The SFTP session is closed", failure?.message)
        } finally {
            lease.close()
        }
    }

    private fun awaitChannelFreed() = awaitTrue { "channel 0: free" in sshdLog.readText() }

    private fun awaitTrue(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < end) { "Waited too long" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val SSHD = "/usr/sbin/sshd"
        const val SFTP_SERVER = "/usr/lib/openssh/sftp-server"
        const val TIMEOUT_MS = 30_000L
    }
}
