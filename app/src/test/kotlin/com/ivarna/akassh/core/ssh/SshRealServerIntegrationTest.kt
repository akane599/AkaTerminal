package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.RealServerTestGate
import com.ivarna.akassh.core.sftp.SftpRepository
import com.ivarna.akassh.core.tunnel.TunnelManager
import com.ivarna.akassh.core.tunnel.TunnelStatus
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SshKeyManager
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.ivarna.akassh.core.vault.canonicalHostKeyId
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Talks to an sshd that it starts for itself; skips locally when absent, fails in CI. */
class SshRealServerIntegrationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val deaths = CountDownLatch(1)
    private lateinit var server: Process
    private lateinit var network: Network
    private lateinit var manager: SshConnectionManager
    private lateinit var profile: HostProfile
    private lateinit var lookup: HostLookup
    private lateinit var baseConfig: String
    private lateinit var config: File
    private lateinit var sshdLog: File
    private var serverPort = 0

    @Before
    fun startServer() {
        checkSshServerPrerequisite(
            File(SSHD).canExecute() && File(SFTP_SERVER).canExecute(),
            "Missing executable $SSHD or $SFTP_SERVER",
        )
        val hostKey = temp.newFile("host_key").apply {
            writeText(SshKeyManager.generateKey("host", KeyAlgorithm.ED25519).privateKeyPem)
            Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        val key = SshKeyManager.generateKey("user", KeyAlgorithm.ED25519)
        val authorized = temp.newFile("authorized_keys").apply { writeText(key.publicKeyOpenSsh + "\n") }
        serverPort = ServerSocket(0).use { it.localPort }
        baseConfig = """
            ListenAddress 127.0.0.1:$serverPort
            HostKey $hostKey
            AuthorizedKeysFile $authorized
            PidFile none
            StrictModes no
            UsePAM no
            Subsystem sftp $SFTP_SERVER
        """.trimIndent() + "\n"
        config = temp.newFile("sshd_config")
        sshdLog = temp.newFile("sshd.log")
        launchServer()

        network = Network(serverPort)
        profile = HostProfile(
            id = "local",
            name = "local",
            hostname = "127.0.0.1",
            port = network.port,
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
            onDeadSessionDetected = deaths::countDown,
            probeTimeoutMs = 1_000,
        )
    }

    /** Starts sshd with [extraConfig] ahead of the base settings, which it overrides, in place of any that runs. */
    private fun launchServer(extraConfig: String = "") {
        if (::server.isInitialized) {
            server.destroy()
            server.waitFor()
        }
        // sshd keeps the first value it reads for a keyword.
        config.writeText(extraConfig + baseConfig)
        server = ProcessBuilder(SSHD, "-D", "-e", "-f", config.path)
            .redirectErrorStream(true).redirectOutput(sshdLog).start()
        awaitTrue { runCatching { Socket("127.0.0.1", serverPort).close() }.isSuccess || !server.isAlive }
        checkSshServerPrerequisite(
            server.isAlive,
            if (server.isAlive) "" else "sshd doesn't run without root here: ${sshdLog.readText().trim()}",
        )
    }

    @After
    fun stopServer() {
        if (::manager.isInitialized) manager.closeAll()
        if (::network.isInitialized) network.close()
        if (::server.isInitialized) server.destroy()
    }

    private suspend fun acquire() = manager.acquire(profile, lookup, FakeInteraction())

    private fun returnToForeground() {
        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        // Until the reader waits without a timeout, as it does after a while in the background.
        Thread.sleep(100)
        manager.updateKeepAliveForAll(isInBackground = false, foregroundSeconds = 45, backgroundSeconds = 0)
    }

    @Test(timeout = TIMEOUT_MS)
    fun silentConnection_isCutOffOnReturn_andReplaced() = runBlocking {
        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        val lease = manager.acquire(profile, lookup, FakeInteraction(), SshConnectOptions(isInBackground = true))

        returnToForeground()
        Thread.sleep(1_500)
        assertTrue("a server that answers keeps its connection", lease.isConnected)

        network.isSilent = true
        returnToForeground()
        assertTrue(deaths.await(5, TimeUnit.SECONDS))
        assertFalse(lease.isConnected)

        network.isSilent = false
        assertTrue(acquire().isConnected)
        lease.close()
    }

    /** The keepalive that wakes a connection dialed in the background is answered with a failure by OpenSSH. */
    @Test(timeout = TIMEOUT_MS)
    fun remoteForward_onAConnectionDialedInTheBackground_isAccepted() = runBlocking {
        network.delayMs = 20
        manager.updateKeepAliveForAll(isInBackground = false, foregroundSeconds = 45, backgroundSeconds = 0)
        val dialedInBackground = SshConnectOptions(isInBackground = true, isolated = true)
        val failures = List(10) {
            val lease = manager.acquire(profile, lookup, FakeInteraction(), dialedInBackground)
            val port = ServerSocket(0).use { it.localPort }
            runCatching { lease.setPortForwardingR(null, port, "127.0.0.1", 9) }
                .exceptionOrNull()
                .also { lease.close() }
        }.filterNotNull()
        assertEquals(emptyList<String>(), failures.map { it.message })
    }

    @Test(timeout = TIMEOUT_MS)
    fun stoppedForward_endsItsOpenConnections_andLeavesTheTerminalAlone() = runBlocking {
        val terminal = acquire()
        val tunnels = TunnelManager(manager)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { service ->
            val rule = PortForwardRule(
                "r", "r", profile.id, ForwardDirection.LOCAL, localPort = 0, remotePort = service.localPort,
            )
            val tunnel = tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()
            Socket("127.0.0.1", tunnel.boundPort).use { client ->
                service.accept().use { remote ->
                    client.getOutputStream().write(7)
                    assertEquals(7, remote.getInputStream().read())

                    tunnels.stopTunnel(rule.id)

                    assertEquals(-1, runCatching { remote.getInputStream().read() }.getOrDefault(-1))
                    assertEquals(-1, runCatching { client.getInputStream().read() }.getOrDefault(-1))
                }
            }
        }
        assertTrue(terminal.isConnected)
        assertEquals(0, manager.execCommand(profile, lookup, FakeInteraction(), "true").exitCode)
    }

    /** Nothing else fails an idle tunnel whose connection of its own is gone. */
    @Test(timeout = TIMEOUT_MS)
    fun tunnelWhoseConnectionTheNetworkEnds_failsByItself_whileOneTheAppClosesIsNotReported() = runBlocking {
        val lost = AtomicInteger()
        val dialer = JschDialer(HostKeyVerifier(FakeKnownHosts()))
        val closedByApp = dialer.dial(profile, lookup, FakeInteraction(), SshConnectOptions(), via = null)
        closedByApp.setOnLost { lost.incrementAndGet() }
        closedByApp.disconnect()
        assertEquals(0, lost.get())

        val counts = LinkedBlockingQueue<Int>()
        lateinit var tunnels: TunnelManager
        val connections = SshConnectionManager(
            dialer,
            Dispatchers.IO,
            onConnectionLost = {
                lost.incrementAndGet()
                tunnels.refreshLiveness()
            },
        )
        tunnels = TunnelManager(connections, { counts += it })
        val rule = PortForwardRule("r", "r", profile.id, ForwardDirection.LOCAL, localPort = 0, remotePort = 9)
        tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()
        assertEquals(1, counts.poll(5, TimeUnit.SECONDS))

        network.close()

        assertEquals(0, counts.poll(5, TimeUnit.SECONDS))
        assertEquals(TunnelStatus.ERROR, tunnels.activeTunnels.value.single().status)
        assertEquals(1, lost.get())
        connections.closeAll()
    }

    @Test(timeout = TIMEOUT_MS)
    fun stalledForward_doesntHoldUpTheTerminalsConnection() = runBlocking {
        acquire()
        val tunnels = TunnelManager(manager)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { service ->
            val rule = PortForwardRule(
                "r", "r", profile.id, ForwardDirection.LOCAL, localPort = 0, remotePort = service.localPort,
            )
            val tunnel = tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()
            // Never reads what the service sends without end.
            Socket("127.0.0.1", tunnel.boundPort).use {
                val remote = service.accept()
                thread(isDaemon = true) {
                    runCatching { while (true) remote.getOutputStream().write(ByteArray(64 * 1024)) }
                }
                Thread.sleep(1_000)
                val result = manager.execCommand(profile, lookup, FakeInteraction(), "echo hi", timeoutMs = 5_000)
                assertEquals("hi\n", result.stdout)
                tunnels.stopTunnel(rule.id)
                remote.close()
            }
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun upload_replacesTheFileInOneStep_orNotAtAll() = runBlocking {
        val dir = temp.newFolder("a [strange] *dir?")
        val file = File(dir, "run.sh").apply { writeText("old") }
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-x---"))
        val link = File(dir, "link").toPath()
        Files.createSymbolicLink(link, file.toPath())
        val session = SftpRepository(manager).open(profile, lookup, FakeInteraction())

        val broken = object : InputStream() {
            var sent = 0
            override fun read(): Int = if (sent++ < 100_000) 'x'.code else throw IOException("The file is gone")
        }
        val failure = runCatching { session.upload(broken, file.path) }.exceptionOrNull()
        assertEquals("The file is gone", failure?.message)
        assertEquals("old", file.readText())
        assertEquals(setOf("run.sh", "link"), dir.list()?.toSet())

        val content = ByteArray(300_000) { it.toByte() }
        session.upload(ByteArrayInputStream(content), link.toString())

        assertArrayEquals(content, file.readBytes())
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("rwxr-x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        assertEquals(setOf("run.sh", "link"), dir.list()?.toSet())
        session.close()
    }

    private class Answers(private val trust: Boolean, private val password: String?) : SshInteraction {
        override suspend fun confirmHostKey(prompt: HostKeyPrompt) = trust
        override suspend fun promptPassword(hostLabel: String, username: String) = password
        override suspend fun promptPassphrase(keyName: String): String? = null
        override suspend fun promptKeyboardInteractive(
            name: String,
            instruction: String,
            fields: List<KeyboardInteractiveField>,
        ): List<String>? = password?.let { answer -> fields.map { answer } }
    }

    @Test
    fun refusedLogin_isToldFromALostConnection() {
        val changed = KnownHostEntry(
            hostKeyId = canonicalHostKeyId("127.0.0.1", network.port),
            algorithm = "ssh-ed25519",
            fingerprintSha256 = "SHA256:old",
            keyBase64 = SshKeyManager.generateKey("other", KeyAlgorithm.ED25519).publicKeyOpenSsh.split(" ")[1],
            trustedAt = 1,
        )
        fun failure(answers: Answers, known: FakeKnownHosts = FakeKnownHosts()): Throwable {
            val connections = SshConnectionManager(JschDialer(HostKeyVerifier(known)), Dispatchers.IO)
            val wrongPassword = profile.copy(authMethod = AuthMethod.PASSWORD, keyId = null, password = "wrong")
            return try {
                runBlocking { connections.acquire(wrongPassword, lookup, answers) }
                throw AssertionError("Logged in with a wrong password")
            } catch (e: Exception) {
                e
            } finally {
                connections.closeAll()
            }
        }
        val refusals = mapOf(
            "wrong passwords" to failure(Answers(trust = true, password = "wrong too")),
            "dismissed prompt" to failure(Answers(trust = true, password = null)),
            "refused new host key" to failure(Answers(trust = false, password = null)),
            "refused changed host key" to failure(Answers(trust = false, password = null), FakeKnownHosts(changed)),
        )
        server.destroy()
        server.waitFor()
        val lost = failure(Answers(trust = true, password = null))

        for ((what, error) in refusals) assertTrue("$what: $error", isLoginRefused(error))
        assertFalse(lost.toString(), isLoginRefused(lost))
    }

    @Test
    fun connectionLostDuringLogin_isNotARefusal() {
        fun failure(timeoutMs: Int = 15_000): Throwable? {
            val connections = SshConnectionManager(JschDialer(HostKeyVerifier(FakeKnownHosts())), Dispatchers.IO)
            val options = SshConnectOptions(connectTimeoutMs = timeoutMs, loginTimeoutMs = timeoutMs)
            return runCatching { runBlocking { connections.acquire(profile, lookup, FakeInteraction(), options) } }
                .exceptionOrNull().also { connections.closeAll() }
        }
        // sshd sends more right after the login: the shortest one has none of it.
        val loginBytes = (1..5).minOf {
            assertEquals(null, failure())
            network.receivedBytes
        }
        val lost = mutableMapOf<String, Throwable?>()
        for (missing in listOf(1, 60, 100, 140, 1_000)) {
            network.byteLimit = loginBytes - missing
            lost["cut $missing bytes before the end"] = failure()
        }
        network.byteLimit = loginBytes - 60
        network.isSilentAtLimit = true
        lost["no answer"] = failure(timeoutMs = 1_000)

        for ((what, error) in lost) {
            assertTrue(what, error != null)
            assertFalse("$what: $error", isLoginRefused(checkNotNull(error)))
        }
    }

    /** Like a push that has to be approved on a phone: the server answers the login after the connect timeout. */
    @Test(timeout = TIMEOUT_MS)
    fun slowLoginAnswer_isWaitedForBeyondTheConnectTimeout() {
        val authorized = File(config.parentFile, "authorized_keys")
        launchServer(
            "AuthorizedKeysFile none\n" +
                "AuthorizedKeysCommand /bin/sh -c \"sleep 2; cat $authorized\"\n" +
                "AuthorizedKeysCommandUser ${profile.username}\n",
        )
        val options = SshConnectOptions(connectTimeoutMs = 1_000, loginTimeoutMs = 10_000)
        val lease = runBlocking { manager.acquire(profile, lookup, FakeInteraction(), options) }
        assertTrue(lease.isConnected)
        lease.close()
    }

    /** A command, as Mosh's start, a second tab and the file browser, while a server that allows one channel per connection has one. */
    @Test(timeout = TIMEOUT_MS)
    fun fullMaxSessions_opensTheNextChannelsOnAConnectionOfTheirOwn() {
        launchServer("MaxSessions 1\n")
        val terminal = runBlocking { acquire() }
        val held = terminal.openChannel("shell").apply { connect(5_000) }

        val result = runBlocking { manager.execCommand(profile, lookup, FakeInteraction(), "echo hi") }
        assertEquals("hi\n", result.stdout)

        val output = StringBuffer()
        val secondTab = SshShellTransport(manager, profile, lookup, FakeInteraction())
        secondTab.start(
            80, 24,
            object : TerminalTransport.Listener {
                override fun onOutput(data: ByteArray, offset: Int, length: Int) {
                    output.append(String(data, offset, length))
                }

                override fun onClosed(exitCode: Int, reason: String?) {
                    output.append("CLOSED $reason")
                }
            },
        )
        val command = "echo SECOND TAB\n".toByteArray()
        secondTab.write(command, 0, command.size)
        awaitTrue { "SECOND TAB" in output || "CLOSED" in output }
        assertFalse(output.toString(), "CLOSED" in output)

        runBlocking {
            val files = SftpRepository(manager).open(profile, lookup, FakeInteraction())
            assertTrue(files.pwd().startsWith("/"))
            files.close()
        }

        secondTab.close()
        held.disconnect()
        terminal.close()
    }

    /** Else the stored password, which the server has refused, would be sent again without being asked for. */
    @Test(timeout = TIMEOUT_MS)
    fun connectionLostAfterTheStoredPasswordWasRefused_isARefusal() {
        profile = profile.copy(authMethod = AuthMethod.PASSWORD, keyId = null, password = "out of date")
        val interaction = object : SshInteraction by FakeInteraction() {
            override suspend fun promptPassword(hostLabel: String, username: String): String {
                network.close()
                return "the new one"
            }
        }
        val error = runCatching { runBlocking { manager.acquire(profile, lookup, interaction) } }.exceptionOrNull()
        assertTrue("$error", isLoginRefused(checkNotNull(error)))
    }

    /** A shell on the server that counts the SIGWINCHs it gets, one at a time. */
    private inner class WinchCounter : Closeable {
        private val output = StringBuffer()
        private val transport = SshShellTransport(manager, profile, lookup, FakeInteraction())

        init {
            val script = temp.newFile("winch.sh").apply {
                writeText("trap 'echo WINCH' WINCH\necho READY\nwhile :; do sleep 0.05; done\n")
            }
            transport.start(
                80, 24,
                object : TerminalTransport.Listener {
                    override fun onOutput(data: ByteArray, offset: Int, length: Int) {
                        output.append(String(data, offset, length))
                    }

                    override fun onClosed(exitCode: Int, reason: String?) = Unit
                },
            )
            val command = "exec sh ${script.path}\n".toByteArray()
            transport.write(command, 0, command.size)
            awaitTrue { output.contains("READY") }
        }

        /** How many signals [action] causes: waits for one, and then for any more. */
        fun signalsOf(action: SshShellTransport.() -> Unit): Int {
            val before = count()
            transport.action()
            runCatching { awaitTrue(seconds = 2) { count() > before } }
            Thread.sleep(200)
            return count() - before
        }

        private fun count() = Regex("WINCH").findAll(output).count()

        override fun close() = transport.close()
    }

    @Test(timeout = TIMEOUT_MS)
    fun refreshSize_sendsSigwinchAtTheSameSize() = WinchCounter().use { shell ->
        assertEquals(List(3) { 1 }, List(3) { shell.signalsOf { refreshSize(80, 24) } })
    }

    @Test(timeout = TIMEOUT_MS)
    fun refreshAfterRefreshAndResize_sendsSigwinch() = WinchCounter().use { shell ->
        val signals = listOf(
            shell.signalsOf { refreshSize(80, 24) },
            shell.signalsOf { resize(80, 12) },
            shell.signalsOf { refreshSize(80, 12) },
            shell.signalsOf { refreshSize(80, 12) },
        )
        assertEquals(listOf(1, 1, 1, 1), signals)
    }

    private fun awaitTrue(seconds: Long = 5, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            check(System.nanoTime() < end) { "Waited too long" }
            Thread.sleep(10)
        }
    }

    /** The way to the server. While [isSilent] everything sent gets lost, though connections look fine. */
    private class Network(private val serverPort: Int) : Closeable {
        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int get() = listener.localPort

        @Volatile
        var isSilent = false

        /** After this much from the server a connection is closed, or with [isSilentAtLimit] only falls silent. */
        @Volatile
        var byteLimit = Long.MAX_VALUE

        @Volatile
        var isSilentAtLimit = false

        /** Latency added to everything passed on, each way. */
        @Volatile
        var delayMs = 0L

        /** From the server, over the latest connection. */
        @Volatile
        var receivedBytes = 0L
            private set

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val client = listener.accept().also { sockets += it }
                        val server = Socket("127.0.0.1", serverPort).also { sockets += it }
                        thread(isDaemon = true) { relay(client, server) { true } }
                        var received = 0L
                        thread(isDaemon = true) {
                            relay(server, client) { count ->
                                received += count
                                receivedBytes = received
                                received <= byteLimit
                            }
                        }
                    }
                }
            }
        }

        private fun relay(from: Socket, to: Socket, isLet: (count: Int) -> Boolean) {
            runCatching {
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = from.getInputStream().read(buffer)
                    if (count < 0) break
                    if (!isLet(count)) {
                        if (isSilentAtLimit) continue
                        from.close()
                        break
                    }
                    if (delayMs > 0) Thread.sleep(delayMs)
                    if (!isSilent) to.getOutputStream().write(buffer, 0, count)
                }
            }
            if (!isSilent) runCatching { to.close() }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    internal companion object {
        const val SSHD = "/usr/sbin/sshd"
        const val SFTP_SERVER = "/usr/lib/openssh/sftp-server"
        const val REQUIRE_REAL_SERVER_PROP = RealServerTestGate.REQUIRE_REAL_SERVER_PROP
        const val TIMEOUT_MS = 30_000L

        internal fun checkSshServerPrerequisite(
            available: Boolean,
            message: String,
            ciEnv: String? = System.getenv("CI"),
            requireProp: String? = System.getProperty(REQUIRE_REAL_SERVER_PROP),
        ) = RealServerTestGate.require(available, message, ciEnv, requireProp)
    }
}

class SshRealServerGateTest {

    @Test
    fun missingServer_failsInCi() {
        assertThrows(AssertionError::class.java) {
            SshRealServerIntegrationTest.checkSshServerPrerequisite(
                available = false,
                message = "sshd missing",
                ciEnv = "true",
                requireProp = null,
            )
        }
    }

    @Test
    fun missingServer_failsWhenExplicitlyRequired() {
        assertThrows(AssertionError::class.java) {
            SshRealServerIntegrationTest.checkSshServerPrerequisite(
                available = false,
                message = "sshd missing",
                ciEnv = null,
                requireProp = "true",
            )
        }
    }

    @Test
    fun missingServer_skipsLocallyWhenNotInCi() {
        assertThrows(AssumptionViolatedException::class.java) {
            SshRealServerIntegrationTest.checkSshServerPrerequisite(
                available = false,
                message = "sshd missing",
                ciEnv = null,
                requireProp = null,
            )
        }
    }
}
