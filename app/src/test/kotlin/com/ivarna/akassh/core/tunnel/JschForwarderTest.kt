package com.ivarna.akassh.core.tunnel

import com.ivarna.akassh.RealServerTestGate
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeKnownHosts
import com.ivarna.akassh.core.ssh.HostKeyVerifier
import com.ivarna.akassh.core.ssh.JschDialer
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnectionManager
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SshKeyManager
import com.ivarna.akassh.core.vault.SshKeyRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Exercises [JschForwarder] (-L, -R, -D / [JschDirectTcpStream]) against a local sshd. */
class JschForwarderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val resources = mutableListOf<Closeable>()
    private lateinit var server: Process
    private lateinit var manager: SshConnectionManager
    private lateinit var profile: HostProfile
    private lateinit var lookup: HostLookup

    @Before
    fun startServer() {
        RealServerTestGate.require(File(SSHD).canExecute(), "Missing executable $SSHD")
        val hostKey = temp.newFile("host_key").apply {
            writeText(SshKeyManager.generateKey("host", KeyAlgorithm.ED25519).privateKeyPem)
            Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        val key = SshKeyManager.generateKey("user", KeyAlgorithm.ED25519)
        val authorized = temp.newFile("authorized_keys").apply { writeText(key.publicKeyOpenSsh + "\n") }
        val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val config = temp.newFile("sshd_config").apply {
            writeText(
                """
                ListenAddress 127.0.0.1:$port
                HostKey $hostKey
                AuthorizedKeysFile $authorized
                PidFile none
                StrictModes no
                UsePAM no
                AllowTcpForwarding yes
                """.trimIndent() + "\n",
            )
        }
        val sshdLog = temp.newFile("sshd.log")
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
            id = "local",
            name = "local",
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
        resources.asReversed().forEach { runCatching { it.close() } }
        if (::manager.isInitialized) manager.closeAll()
        if (::server.isInitialized) server.destroy()
    }

    @Test(timeout = TIMEOUT_MS)
    fun `local forward with blank bindAddress binds loopback only`() = runBlocking {
        val echoPort = startEchoServer()
        val tunnels = TunnelManager(manager)

        for (blank in listOf("", "   ")) {
            val rule = PortForwardRule(
                id = "local-blank-${blank.length}",
                name = "local-blank",
                hostId = profile.id,
                direction = ForwardDirection.LOCAL,
                bindAddress = blank,
                localPort = 0,
                remoteHost = "127.0.0.1",
                remotePort = echoPort,
            )
            val tunnel = tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()

            // Reachable via 127.0.0.1.
            Socket("127.0.0.1", tunnel.boundPort).use { client ->
                client.assertEchoes("loopback-ok".encodeToByteArray())
            }
            // Must NOT be bound on 0.0.0.0 (127.0.0.2 is distinct on Linux loopback/8).
            assertConnectRefused("127.0.0.2", tunnel.boundPort)

            tunnels.stopTunnel(rule.id)
            awaitConnectRefused("127.0.0.1", tunnel.boundPort)
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun `local forward with wildcard bindAddress binds all interfaces and tears down cleanly`() = runBlocking {
        val echoPort = startEchoServer()
        val tunnels = TunnelManager(manager)
        val rule = PortForwardRule(
            id = "local-wildcard",
            name = "local-wildcard",
            hostId = profile.id,
            direction = ForwardDirection.LOCAL,
            bindAddress = "*",
            localPort = 0,
            remoteHost = "127.0.0.1",
            remotePort = echoPort,
        )
        val tunnel = tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()
        val port = tunnel.boundPort

        Socket("127.0.0.1", port).use { it.assertEchoes("v1".encodeToByteArray()) }
        Socket("127.0.0.2", port).use { it.assertEchoes("v2".encodeToByteArray()) }

        tunnels.stopTunnel(rule.id)
        awaitConnectRefused("127.0.0.1", port)
        // Verifies delPortForwardingL used "0.0.0.0" (matching setPortForwardingL) and freed the port.
        ServerSocket(port, 1, InetAddress.getByName("0.0.0.0")).close()
    }

    @Test(timeout = TIMEOUT_MS)
    fun `requirePort rejects invalid ports for local and remote forwards`() = runBlocking {
        val lease = manager.acquire(profile, lookup, FakeInteraction(), SshConnectOptions(isolated = true))
        try {
            for (badPort in listOf(0, -1, 65536)) {
                val badLocal = PortForwardRule(
                    id = "bad-local-$badPort",
                    name = "bad-local",
                    hostId = profile.id,
                    direction = ForwardDirection.LOCAL,
                    localPort = 0,
                    remotePort = badPort,
                )
                assertThrows(IllegalArgumentException::class.java) {
                    JschForwarder.open(lease, badLocal, SshConnectOptions())
                }

                val badRemoteTarget = PortForwardRule(
                    id = "bad-remote-local-$badPort",
                    name = "bad-remote",
                    hostId = profile.id,
                    direction = ForwardDirection.REMOTE,
                    localPort = badPort,
                    remotePort = 12345,
                )
                assertThrows(IllegalArgumentException::class.java) {
                    JschForwarder.open(lease, badRemoteTarget, SshConnectOptions())
                }

                val badRemotePort = PortForwardRule(
                    id = "bad-remote-port-$badPort",
                    name = "bad-remote",
                    hostId = profile.id,
                    direction = ForwardDirection.REMOTE,
                    localPort = 12345,
                    remotePort = badPort,
                )
                assertThrows(IllegalArgumentException::class.java) {
                    JschForwarder.open(lease, badRemotePort, SshConnectOptions())
                }
            }
        } finally {
            lease.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun `remote forward forwards bidirectional traffic, clears interrupt flag and tears down`() = runBlocking {
        val localServicePort = startEchoServer()
        val remotePort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val rule = PortForwardRule(
            id = "remote-1",
            name = "remote-1",
            hostId = profile.id,
            direction = ForwardDirection.REMOTE,
            bindAddress = "",
            localHost = "127.0.0.1",
            localPort = localServicePort,
            remotePort = remotePort,
        )

        val lease = manager.acquire(profile, lookup, FakeInteraction(), SshConnectOptions(isolated = true))
        try {
            val forward = JschForwarder.open(lease, rule, SshConnectOptions())
            assertFalse(
                "JschForwarder.open must clear thread interrupt flag left by JSch setPortForwardingR",
                Thread.currentThread().isInterrupted,
            )
            assertEquals(remotePort, forward.boundPort)

            Socket("127.0.0.1", remotePort).use { client ->
                client.assertEchoes("reverse-tunnel-payload".encodeToByteArray())
            }

            forward.close()
            awaitConnectRefused("127.0.0.1", remotePort)
        } finally {
            lease.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun `dynamic forward bridges SOCKS5 through JschDirectTcpStream and enforces loopback default`() = runBlocking {
        val echoPort = startEchoServer()
        val closedPort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val tunnels = TunnelManager(manager)

        val rule = PortForwardRule(
            id = "dynamic-blank",
            name = "dynamic-blank",
            hostId = profile.id,
            direction = ForwardDirection.DYNAMIC,
            bindAddress = "",
            localPort = 0,
        )
        val tunnel = tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()

        // Blank bindAddress must bind loopback only.
        assertConnectRefused("127.0.0.2", tunnel.boundPort)

        // Successful SOCKS5 CONNECT -> JschDirectTcpStream -> echo server (including half-close).
        Socket("127.0.0.1", tunnel.boundPort).use { client ->
            client.soTimeout = 5_000
            client.socks5Greet()
            client.socks5ConnectIpv4(byteArrayOf(127, 0, 0, 1), echoPort)
            assertArrayEquals(SOCKS_SUCCESS, client.readFully(10))
            client.assertEchoes("socks5-over-jsch".encodeToByteArray())

            client.send("final".encodeToByteArray())
            client.shutdownOutput()
            assertEquals("final", client.getInputStream().readBytes().decodeToString())
        }

        // Refused target -> JschDirectTcpStream maps exitStatus >= 0 to ConnectException -> REPLY_CONNECTION_REFUSED (5).
        Socket("127.0.0.1", tunnel.boundPort).use { client ->
            client.soTimeout = 5_000
            client.socks5Greet()
            client.socks5ConnectIpv4(byteArrayOf(127, 0, 0, 1), closedPort)
            assertArrayEquals(socksFailure(5), client.readFully(10))
        }

        // Closing the tunnel while a JschDirectTcpStream is open must tear down cleanly without deadlock.
        Socket("127.0.0.1", tunnel.boundPort).use { active ->
            active.soTimeout = 5_000
            active.socks5Greet()
            active.socks5ConnectIpv4(byteArrayOf(127, 0, 0, 1), echoPort)
            assertArrayEquals(SOCKS_SUCCESS, active.readFully(10))
            active.assertEchoes("live".encodeToByteArray())

            tunnels.stopTunnel(rule.id)

            assertEquals(-1, runCatching { active.getInputStream().read() }.getOrDefault(-1))
        }
        awaitConnectRefused("127.0.0.1", tunnel.boundPort)
    }

    @Test(timeout = TIMEOUT_MS)
    fun `dynamic forward with wildcard bindAddress listens on all interfaces`() = runBlocking {
        val echoPort = startEchoServer()
        val tunnels = TunnelManager(manager)
        val rule = PortForwardRule(
            id = "dynamic-wildcard",
            name = "dynamic-wildcard",
            hostId = profile.id,
            direction = ForwardDirection.DYNAMIC,
            bindAddress = "*",
            localPort = 0,
        )
        val tunnel = tunnels.startTunnel(rule, profile, lookup, FakeInteraction()).getOrThrow()

        Socket("127.0.0.2", tunnel.boundPort).use { client ->
            client.soTimeout = 5_000
            client.socks5Greet()
            client.socks5ConnectIpv4(byteArrayOf(127, 0, 0, 1), echoPort)
            assertArrayEquals(SOCKS_SUCCESS, client.readFully(10))
            client.assertEchoes("wildcard-socks".encodeToByteArray())
        }

        tunnels.stopTunnel(rule.id)
        awaitConnectRefused("127.0.0.2", tunnel.boundPort)
    }

    private fun startEchoServer(): Int {
        val listener = ServerSocket(0, 50, LOOPBACK).also { resources += it }
        thread(isDaemon = true) {
            while (true) {
                val client = try {
                    listener.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    runCatching { client.use { it.getInputStream().copyTo(it.getOutputStream()) } }
                }
            }
        }
        return listener.localPort
    }

    private fun assertConnectRefused(host: String, port: Int) {
        val error = runCatching {
            Socket().use { it.connect(InetSocketAddress(host, port), 1_000) }
        }.exceptionOrNull()
        assertTrue(
            "expected ConnectException connecting to $host:$port, got $error",
            error is ConnectException,
        )
    }

    private fun awaitConnectRefused(host: String, port: Int) {
        awaitTrue {
            runCatching {
                Socket().use { it.connect(InetSocketAddress(host, port), 200) }
            }.exceptionOrNull() is ConnectException
        }
    }

    private fun Socket.send(bytes: ByteArray) = getOutputStream().run {
        write(bytes)
        flush()
    }

    private fun Socket.readFully(count: Int): ByteArray =
        ByteArray(count).also { DataInputStream(getInputStream()).readFully(it) }

    private fun Socket.assertEchoes(bytes: ByteArray) {
        send(bytes)
        assertArrayEquals(bytes, readFully(bytes.size))
    }

    private fun Socket.socks5Greet() {
        send(byteArrayOf(5, 1, 0))
        assertArrayEquals(byteArrayOf(5, 0), readFully(2))
    }

    private fun Socket.socks5ConnectIpv4(address: ByteArray, port: Int) {
        send(
            byteArrayOf(5, 1, 0, 1) + address + byteArrayOf((port shr 8).toByte(), port.toByte()),
        )
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < end) { "Waited too long" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val SSHD = "/usr/sbin/sshd"
        const val TIMEOUT_MS = 30_000L
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val SOCKS_SUCCESS = socksFailure(0)

        fun socksFailure(code: Int) = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)
    }
}
