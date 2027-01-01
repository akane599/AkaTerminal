package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.jcraft.jsch.JSchException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class JschDialerTest {

    private class EmptyLookup(override val isUnlocked: Boolean) : HostLookup {
        override fun findHost(hostId: String): HostProfile? = null
        override fun findKey(keyId: String): SshKeyRecord? = null
    }

    private suspend fun failureOf(lookup: HostLookup): String? {
        val profile = host("a").copy(authMethod = AuthMethod.KEY, keyId = "k")
        try {
            JschDialer(HostKeyVerifier(FakeKnownHosts()))
                .dial(profile, lookup, FakeInteraction(), SshConnectOptions(), via = null)
        } catch (e: JSchException) {
            return e.message
        }
        fail("Connected without a key")
        return null
    }

    @Test
    fun `a locked vault isn't mistaken for a deleted key`() = runTest {
        assertEquals("Unlock the vault to use this SSH key", failureOf(EmptyLookup(isUnlocked = false)))
        assertEquals("The SSH key of a no longer exists", failureOf(EmptyLookup(isUnlocked = true)))
    }

    @Test(timeout = 10_000)
    fun `the socket tells when it is waiting and when something arrived`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val sockets = TrackingSocketFactory(connectTimeoutMs = 5_000)
            val socket = sockets.createSocket(server.inetAddress.hostAddress, server.localPort)
            val peer = server.accept()
            val input = sockets.getInputStream(socket)
            val start = System.nanoTime()
            assertFalse(sockets.isAwaitingData)

            var count = 0
            val reader = thread { count = input.read(ByteArray(8), 0, 8) }
            while (!sockets.isAwaitingData) Thread.sleep(1)
            assertTrue(sockets.lastReadAtNanos - start < 0)
            peer.getOutputStream().write(byteArrayOf(1, 2))
            reader.join()

            assertEquals(2, count)
            assertFalse(sockets.isAwaitingData)
            assertTrue(sockets.lastReadAtNanos - start > 0)

            // Cutting it off ends a read that would wait forever, and isn't taken for an answer.
            val readAt = sockets.lastReadAtNanos
            val blocked = thread { runCatching { input.read() } }
            while (!sockets.isAwaitingData) Thread.sleep(1)
            sockets.abort()
            blocked.join()
            assertEquals(readAt, sockets.lastReadAtNanos)
            peer.close()
        }
    }

    @Test
    fun `keyboard interactive prompt carries app-trusted host label and username`() {
        var capturedHost = ""
        var capturedUser = ""
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = false
            override suspend fun promptPassword(hostLabel: String, username: String): String? = null
            override suspend fun promptPassphrase(keyName: String): String? = null
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? = listOf("ok")

            override suspend fun promptKeyboardInteractive(
                hostLabel: String,
                username: String,
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? {
                capturedHost = hostLabel
                capturedUser = username
                return listOf("ok")
            }
        }
        val profile = host("bastion", name = "Bastion Jump").copy(username = "jumpuser")
        val prompts = AuthPrompts(profile, interaction)

        val result = prompts.promptKeyboardInteractive(
            destination = "root@prod",
            name = "Prod Server",
            instruction = "Password for root",
            prompt = arrayOf("Password:"),
            echo = booleanArrayOf(false),
        )

        assertEquals(listOf("ok"), result?.toList())
        assertEquals("Bastion Jump", capturedHost)
        assertEquals("jumpuser", capturedUser)
    }

    @Test
    fun `keyboard interactive rejects excessive prompt count without calling UI`() {
        var called = false
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = false
            override suspend fun promptPassword(hostLabel: String, username: String): String? = null
            override suspend fun promptPassphrase(keyName: String): String? = null
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? {
                called = true
                return List(fields.size) { "" }
            }
        }
        val prompts = AuthPrompts(host("a"), interaction)
        val many = Array(100) { "Prompt $it:" }
        val echoes = BooleanArray(100) { false }

        val result = prompts.promptKeyboardInteractive(null, "name", "instr", many, echoes)

        assertNull(result)
        assertFalse(called)
        assertTrue(prompts.isCancelled)
    }

    @Test
    fun `keyboard interactive bounds text lengths and strips control and bidi characters`() {
        var capturedName = ""
        var capturedInstruction = ""
        var capturedFields = emptyList<KeyboardInteractiveField>()
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = false
            override suspend fun promptPassword(hostLabel: String, username: String): String? = null
            override suspend fun promptPassphrase(keyName: String): String? = null
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? {
                capturedName = name
                capturedInstruction = instruction
                capturedFields = fields
                return List(fields.size) { "x" }
            }
        }
        val prompts = AuthPrompts(host("a"), interaction)

        val result = prompts.promptKeyboardInteractive(
            destination = null,
            name = "A\u001b\u202e" + "n".repeat(1_000),
            instruction = "Line1\nLine2\u0007\u2066" + "i".repeat(20_000),
            prompt = arrayOf("P\u202e\u0000" + "p".repeat(1_000), "Second:"),
            echo = booleanArrayOf(true), // shorter than prompt array
        )

        assertEquals(listOf("x", "x"), result?.toList())
        assertTrue("name must be bounded", capturedName.length <= 256)
        assertFalse(capturedName.contains('\u001b'))
        assertFalse(capturedName.contains('\u202e'))
        assertTrue("instruction must be bounded", capturedInstruction.length <= 2048)
        assertTrue(capturedInstruction.startsWith("Line1\nLine2"))
        assertFalse(capturedInstruction.contains('\u0007'))
        assertFalse(capturedInstruction.contains('\u2066'))
        assertEquals(2, capturedFields.size)
        assertTrue("prompt label must be bounded", capturedFields[0].prompt.length <= 256)
        assertFalse(capturedFields[0].prompt.contains('\u202e'))
        assertFalse(capturedFields[0].prompt.contains('\u0000'))
        assertTrue(capturedFields[0].echo)
        assertFalse(capturedFields[1].echo)
    }

    @Test(timeout = 10_000)
    fun `one shot server socket rejects unexpected local client and closes immediately after accept`() {
        val expectedPort = AtomicInteger(0)
        var acceptedCalls = 0
        val loopback = InetAddress.getLoopbackAddress()
        OneShotServerSocket(0, loopback, expectedPort::get) { acceptedCalls++ }.use { server ->
            var acceptedSocket: Socket? = null
            val acceptor = thread { acceptedSocket = server.accept() }

            // Rogue local client connects with an unexpected source port: must be closed, not accepted.
            Socket(loopback, server.localPort).use { rogue ->
                assertEquals(-1, rogue.getInputStream().read())
            }
            assertEquals(0, acceptedCalls)

            // Expected client binds first, publishes its port, then connects.
            Socket().use { client ->
                client.bind(InetSocketAddress(loopback, 0))
                expectedPort.set(client.localPort)
                client.connect(InetSocketAddress(loopback, server.localPort), 2_000)
                acceptor.join()

                assertEquals(1, acceptedCalls)
                assertTrue("listening socket must close on accept", server.isClosed)
                assertEquals(client.localPort, acceptedSocket?.port)
                acceptedSocket?.close()
            }
        }
    }

    @Test(timeout = 10_000)
    fun oneShotServerSocket_rejectsNon127001LoopbackAndClearsPortOnError() {
        val expectedPort = AtomicInteger(0)
        var acceptedCalls = 0
        val loopback = InetAddress.getByName("127.0.0.1")
        val altLoopback = InetAddress.getByName("127.0.0.2")
        OneShotServerSocket(0, loopback, expectedPort::get) { acceptedCalls++ }.use { server ->
            var acceptedSocket: Socket? = null
            val acceptor = thread { acceptedSocket = server.accept() }

            Socket().use { client ->
                client.bind(InetSocketAddress(loopback, 0))
                expectedPort.set(client.localPort)

                // A co-resident process binding 127.0.0.2 with the exact expected port must be rejected.
                Socket().use { spoof ->
                    spoof.bind(InetSocketAddress(altLoopback, client.localPort))
                    spoof.connect(InetSocketAddress(loopback, server.localPort), 2_000)
                    spoof.soTimeout = 2_000
                    assertEquals("127.0.0.2 spoof must be rejected and closed", -1, spoof.getInputStream().read())
                }
                assertEquals("spoof from 127.0.0.2 must not trigger onAccepted", 0, acceptedCalls)
                assertFalse("server must stay listening for real 127.0.0.1 client", server.isClosed)

                // The genuine 127.0.0.1 client with expectedPort is still accepted.
                client.connect(InetSocketAddress(loopback, server.localPort), 2_000)
                acceptor.join()

                assertEquals(1, acceptedCalls)
                assertTrue(server.isClosed)
                assertEquals(loopback, acceptedSocket?.inetAddress)
                assertEquals(client.localPort, acceptedSocket?.port)
                acceptedSocket?.close()
            }
        }

        // Part 2: on a failed connect(), TrackingSocketFactory must invoke onConnectFailed BEFORE socket.close()
        // so the released local port is never left authorized for reuse.
        val trackedPort = AtomicInteger(0)
        var portAtClose = -1
        val factory = TrackingSocketFactory(
            connectTimeoutMs = 2_000,
            onBeforeConnect = { socket, addr ->
                socket.bind(InetSocketAddress(addr, 0))
                trackedPort.set(socket.localPort)
            },
            onConnectFailed = { trackedPort.set(0) },
            resolveAddresses = { arrayOf(loopback) },
            openSocket = {
                object : Socket() {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) {
                        throw java.io.IOException("simulated connect refusal")
                    }

                    override fun close() {
                        portAtClose = trackedPort.get()
                        super.close()
                    }
                }
            },
        )
        val failure = runCatching { factory.createSocket("127.0.0.1", 1) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertEquals("expectedClientPort must be cleared before socket.close()", 0, portAtClose)
        assertEquals(0, trackedPort.get())
    }

    @Test
    fun `multi record DNS connect stays within single overall connectTimeoutMs deadline`() {
        val addresses = arrayOf(
            InetAddress.getByName("192.0.2.1"),
            InetAddress.getByName("192.0.2.2"),
            InetAddress.getByName("192.0.2.3"),
            InetAddress.getByName("192.0.2.4"),
        )
        var nowNanos = 0L
        val recordedTimeouts = mutableListOf<Int>()
        val factory = TrackingSocketFactory(
            connectTimeoutMs = 10_000,
            resolveAddresses = { addresses },
            openSocket = {
                object : Socket() {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) {
                        recordedTimeouts += timeout
                        nowNanos += timeout * 1_000_000L
                        throw SocketTimeoutException("blackholed")
                    }
                }
            },
            nanoTime = { nowNanos },
        )

        val failure = runCatching { factory.createSocket("multi.example.com", 22) }.exceptionOrNull()

        assertTrue("expected SocketTimeoutException, got $failure", failure is SocketTimeoutException)
        assertTrue(
            "total connect timeout ${recordedTimeouts.sum()} ms exceeded 10_000 ms budget ($recordedTimeouts)",
            recordedTimeouts.sum() <= 10_000,
        )
        assertTrue("expected all addresses to get a share of the budget", recordedTimeouts.size == 4)
    }

    @Test
    fun `blackholed first DNS record does not starve second record within connectTimeoutMs`() {
        val first = InetAddress.getByName("192.0.2.1")
        val second = InetAddress.getByName("192.0.2.2")
        var nowNanos = 0L
        val attempted = mutableListOf<Pair<InetAddress, Int>>()
        val factory = TrackingSocketFactory(
            connectTimeoutMs = 10_000,
            resolveAddresses = { arrayOf(first, second) },
            openSocket = {
                object : Socket() {
                    private var connectedAddr: InetAddress? = null

                    override fun connect(endpoint: SocketAddress?, timeout: Int) {
                        val addr = (endpoint as InetSocketAddress).address
                        attempted += addr to timeout
                        if (addr == first) {
                            nowNanos += timeout * 1_000_000L
                            throw SocketTimeoutException("AAAA blackholed")
                        }
                        connectedAddr = addr
                    }

                    override fun getInetAddress(): InetAddress? = connectedAddr
                }
            },
            nanoTime = { nowNanos },
        )

        factory.createSocket("dualstack.example.com", 22)

        assertEquals(listOf(first, second), attempted.map { it.first })
        assertTrue("first attempt should leave budget for second: $attempted", attempted[0].second < 10_000)
        assertTrue("second attempt should still have positive timeout: $attempted", attempted[1].second > 0)
        assertEquals("192.0.2.2", factory.remoteAddress)
    }

    @Test
    fun `spaced Turkish Unicode usernames are preserved in JSch session and auth prompts`() {
        val username = "ACİL DR"
        val jschSession = com.jcraft.jsch.JSch().getSession(username, "127.0.0.1", 22)
        assertEquals(username, jschSession.userName)

        var promptedPasswordUser = ""
        var promptedKbiUser = ""
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = false
            override suspend fun promptPassword(hostLabel: String, username: String): String? {
                promptedPasswordUser = username
                return "pw"
            }

            override suspend fun promptPassphrase(keyName: String): String? = null
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? = listOf("ok")

            override suspend fun promptKeyboardInteractive(
                hostLabel: String,
                username: String,
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? {
                promptedKbiUser = username
                return listOf("ok")
            }
        }
        val profile = host("acil", name = "Acil PC").copy(username = username)
        val prompts = AuthPrompts(profile, interaction)
        assertTrue(prompts.promptPassword("Password:"))
        assertEquals(listOf("ok"), prompts.promptKeyboardInteractive(null, "", "", arrayOf("Code:"), booleanArrayOf(true))?.toList())
        assertEquals(username, promptedPasswordUser)
        assertEquals(username, promptedKbiUser)
    }

    @Test
    fun `auth prompts clears password on read, handles empty KBI, and suppresses prompts after cancel`() {
        var passwordCalls = 0
        var kbiCalls = 0
        var nextPassword: String? = "s3cr3t"
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = false
            override suspend fun promptPassword(hostLabel: String, username: String): String? {
                passwordCalls++
                return nextPassword
            }

            override suspend fun promptPassphrase(keyName: String): String? = null
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? {
                kbiCalls++
                return fields.map { if (it.echo) "visible" else "hidden" }
            }
        }
        val prompts = AuthPrompts(host("prod", name = "Prod"), interaction)

        // Password prompt stores password once and clears it on getPassword().
        assertTrue(prompts.promptPassword("Password:"))
        assertEquals("s3cr3t", prompts.password)
        assertNull("getPassword must clear stored secret after one read", prompts.password)
        assertFalse(prompts.isCancelled)

        // Empty keyboard-interactive challenge returns emptyArray without invoking UI.
        val emptyReply = prompts.promptKeyboardInteractive(null, "Banner", "Welcome", emptyArray(), booleanArrayOf())
        assertEquals(0, emptyReply?.size)
        assertEquals(0, kbiCalls)

        // Multi-field KBI preserves echo flags.
        val kbiReply = prompts.promptKeyboardInteractive(
            null, "2FA", "Verify", arrayOf("Code:", "PIN:"), booleanArrayOf(true, false),
        )
        assertEquals(listOf("visible", "hidden"), kbiReply?.toList())
        assertEquals(1, kbiCalls)

        // Cancelling once sets isCancelled and suppresses all subsequent password/KBI prompts.
        nextPassword = null
        assertFalse(prompts.promptPassword("Retry:"))
        assertTrue(prompts.isCancelled)
        assertEquals(2, passwordCalls)

        assertFalse(prompts.promptPassword("Should not ask again:"))
        assertNull(prompts.promptKeyboardInteractive(null, "2FA", "Verify", arrayOf("Code:"), booleanArrayOf(true)))
        assertEquals(2, passwordCalls)
        assertEquals(1, kbiCalls)
    }

    @Test
    fun configure_zeroesTransientPasswordBytes_andLeavesSessionPasswordUnsetBeforeConnect() {
        val dialer = JschDialer(HostKeyVerifier(FakeKnownHosts()))
        val session = com.jcraft.jsch.JSch().getSession("alice", "127.0.0.1", 22)
        val profile = host("pw").copy(authMethod = AuthMethod.PASSWORD, password = "super-secret-password")
        val options = SshConnectOptions()
        val sockets = TrackingSocketFactory(connectTimeoutMs = 1_000)
        val interaction = FakeInteraction()
        val prompts = AuthPrompts(profile, interaction)

        dialer.configure(session, profile, options, sockets, prompts, interaction)

        // Simulating cancellation before Session.connect() runs: disconnect() must not leave password in Session.
        session.disconnect()

        val passwordField = com.jcraft.jsch.Session::class.java.getDeclaredField("password").apply {
            isAccessible = true
        }
        val retained = passwordField.get(session) as? ByteArray
        assertTrue(
            "configure() must not populate session.password before Session.connect()",
            retained == null || retained.isEmpty(),
        )

        // Applying password bytes right before connect must zero the transient caller buffer immediately.
        val transientBuf = "super-secret-password".encodeToByteArray()
        JschDialer.applySessionPassword(session, transientBuf)
        assertTrue(
            "applySessionPassword() must zero the caller's transient ByteArray",
            transientBuf.all { it == 0.toByte() },
        )
        val copied = passwordField.get(session) as? ByteArray
        assertEquals("super-secret-password", copied?.decodeToString())
    }

    @Test
    fun `being asked for the password means that the stored one was refused`() {
        val interaction = FakeInteraction()
        fun promptsFor(method: AuthMethod, password: String?) = AuthPrompts(
            host("a").copy(authMethod = method, password = password),
            object : SshInteraction by interaction {
                override suspend fun promptPassword(hostLabel: String, username: String) = "typed"
                override suspend fun promptKeyboardInteractive(
                    hostLabel: String,
                    username: String,
                    name: String,
                    instruction: String,
                    fields: List<KeyboardInteractiveField>,
                ) = fields.map { "typed" }
            },
        )
        fun AuthPrompts.ask(text: String) = promptKeyboardInteractive(null, "", "", arrayOf(text), booleanArrayOf(false))

        val stored = promptsFor(AuthMethod.PASSWORD, "stored")
        stored.ask("Verification code: ")
        assertFalse("a second factor follows a password that was right", stored.isStoredPasswordRefused)
        // JSch answers this one itself as long as it has the stored password.
        stored.ask("(me@host) Password: ")
        assertTrue(stored.isStoredPasswordRefused)

        assertTrue(promptsFor(AuthMethod.PASSWORD, "stored").also { it.promptPassword("") }.isStoredPasswordRefused)
        assertFalse(promptsFor(AuthMethod.PASSWORD, null).also { it.promptPassword("") }.isStoredPasswordRefused)
        assertFalse(promptsFor(AuthMethod.KEY, "stored").also { it.promptPassword("") }.isStoredPasswordRefused)
    }

    @Test
    fun `a server without further login methods has refused the login`() {
        assertTrue(isLoginRefused(disconnectBy(reasonCode = 14, "No more auth methods available")))
        assertFalse(isLoginRefused(disconnectBy(reasonCode = 11, "Shutting down")))
    }

    /** What connecting to a server fails with that only says SSH_MSG_DISCONNECT. */
    private fun disconnectBy(reasonCode: Int, description: String): Throwable =
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    val text = description.toByteArray()
                    val payload = ByteArrayOutputStream().also {
                        with(DataOutputStream(it)) {
                            writeByte(1)
                            writeInt(reasonCode)
                            writeInt(text.size)
                            write(text)
                            writeInt(0)
                        }
                    }.toByteArray()
                    val padding = (8 - (5 + payload.size) % 8).let { if (it < 4) it + 8 else it }
                    server.accept().use { socket ->
                        with(DataOutputStream(socket.getOutputStream())) {
                            write("SSH-2.0-test\r\n".toByteArray())
                            writeInt(1 + payload.size + padding)
                            writeByte(padding)
                            write(payload)
                            write(ByteArray(padding))
                            flush()
                        }
                        // Open until the client has gone: closed earlier, also by the garbage collector, it
                        // resets the connection, and the client may not get to read this.
                        socket.getInputStream().readBytes()
                    }
                }
            }
            val profile = HostProfile(
                id = "a", name = "a", hostname = "127.0.0.1", port = server.localPort, username = "u",
                authMethod = AuthMethod.PASSWORD, password = "pw",
            )
            val connections = SshConnectionManager(JschDialer(HostKeyVerifier(FakeKnownHosts())))
            runCatching { runBlocking { connections.acquire(profile, FakeLookup(), FakeInteraction()) } }
                .also { connections.closeAll() }.exceptionOrNull() ?: error("Connected")
        }
}
