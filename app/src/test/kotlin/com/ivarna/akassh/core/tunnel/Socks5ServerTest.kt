package com.ivarna.akassh.core.tunnel

import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor

class Socks5ServerTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val resources = mutableListOf<Closeable>()
    private val requested: MutableList<Pair<String, Int>> = Collections.synchronizedList(mutableListOf())
    private val streams: MutableList<LoopbackStream> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() = resources.asReversed().forEach { it.close() }

    @Test
    fun `an IPv4 request reaches the target`() {
        val echo = echoServer()
        val client = connectTo(server(toLoopback(echo)))

        client.greet()
        client.request(1, byteArrayOf(192.toByte(), 0, 2, 7), 443)

        assertArrayEquals(SUCCESS, client.read(10))
        assertEquals(listOf("192.0.2.7" to 443), requested)
        client.assertEchoes("hello".encodeToByteArray())
    }

    @Test
    fun `a domain name is passed on unresolved`() {
        val echo = echoServer()
        val client = connectTo(server(toLoopback(echo)))

        client.greet()
        client.requestName("only.known.to.the.server.invalid", 8443)

        assertArrayEquals(SUCCESS, client.read(10))
        assertEquals(listOf("only.known.to.the.server.invalid" to 8443), requested)
        client.assertEchoes("hello".encodeToByteArray())
    }

    @Test
    fun `an IPv6 request reaches the target`() {
        val echo = echoServer()
        val client = connectTo(server(toLoopback(echo)))
        val address = InetAddress.getByName("2001:db8::7")

        client.greet()
        client.request(4, address.address, 65535)

        assertArrayEquals(SUCCESS, client.read(10))
        assertEquals(address, InetAddress.getByName(requested.single().first))
        assertEquals(65535, requested.single().second)
        client.assertEchoes("hello".encodeToByteArray())
    }

    @Test
    fun `large transfers arrive complete in both directions`() {
        val echo = echoServer()
        val client = connectTo(server(toLoopback(echo)))
        client.greet()
        client.requestName("echo", 7)
        client.read(10)

        client.assertEchoes(ByteArray(1_000_000) { (it * 31).toByte() })
    }

    @Test
    fun `data sent right behind the request is not lost`() {
        val echo = echoServer()
        val client = connectTo(server(toLoopback(echo)))

        val request = byteArrayOf(5, 1, 0, 3, 4) + "echo".encodeToByteArray() + byteArrayOf(0, 7)
        client.send(byteArrayOf(5, 1, 0) + request + "early".encodeToByteArray())

        assertArrayEquals(byteArrayOf(5, 0), client.read(2))
        assertArrayEquals(SUCCESS, client.read(10))
        assertEquals("early", client.read(5).decodeToString())
    }

    @Test
    fun `the target can still answer after the client finished sending`() {
        val echo = echoServer()
        val client = connectTo(server(toLoopback(echo)))
        client.greet()
        client.requestName("echo", 7)
        client.read(10)

        client.send("bye".encodeToByteArray())
        client.shutdownOutput()

        assertEquals("bye", client.getInputStream().readBytes().decodeToString())
        assertTrue(streams.single().closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a client that wants to authenticate is turned away`() {
        val client = connectTo(server(unused()))

        client.send(byteArrayOf(5, 2, 1, 2))

        assertArrayEquals(byteArrayOf(5, 0xff.toByte()), client.read(2))
        assertEquals(-1, client.getInputStream().read())
    }

    @Test
    fun `no authentication is chosen among other methods`() {
        val client = connectTo(server(unused()))

        client.send(byteArrayOf(5, 3, 2, 1, 0))

        assertArrayEquals(byteArrayOf(5, 0), client.read(2))
    }

    @Test
    fun `a SOCKS4 client is dropped without an answer`() {
        val client = connectTo(server(unused()))

        client.send(byteArrayOf(4))

        assertEquals(-1, client.getInputStream().read())
    }

    @Test
    fun `commands other than CONNECT are refused`() {
        val server = server(unused())
        for (command in 2..3) {
            val client = connectTo(server)
            client.greet()
            client.request(1, ByteArray(4), 80, command)

            assertArrayEquals(failure(7), client.read(10))
            assertEquals(-1, client.getInputStream().read())
        }
    }

    @Test
    fun `an unknown address type is refused`() {
        val client = connectTo(server(unused()))
        client.greet()

        client.send(byteArrayOf(5, 1, 0, 9))

        assertArrayEquals(failure(8), client.read(10))
    }

    @Test
    fun `a refused connection is reported`() {
        val closedPort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val client = connectTo(server { _, _ -> LoopbackStream(Socket(LOOPBACK, closedPort)) })
        client.greet()
        client.requestName("localhost", closedPort)

        assertArrayEquals(failure(5), client.read(10))
        assertEquals(-1, client.getInputStream().read())
    }

    @Test
    fun `failures to connect are told apart, and the server lives on`() {
        val errors = ArrayDeque(
            listOf(NoRouteToHostException(), ConnectException(), IllegalStateException("a bug")),
        )
        val server = server { _, _ -> throw errors.removeFirst() }

        for (code in listOf(4, 5, 1)) {
            val client = connectTo(server)
            client.greet()
            client.requestName("somewhere", 80)
            assertArrayEquals(failure(code), client.read(10))
        }
    }

    @Test
    fun `closing drops the clients and frees the port`() {
        val echo = echoServer()
        val server = server(toLoopback(echo))
        val port = server.boundPort
        assertNotEquals(0, port)
        val client = connectTo(server)
        client.greet()
        client.requestName("echo", 7)
        client.read(10)
        val halfway = connectTo(server).apply { greet() }

        server.close()
        server.close()

        assertTrue(client.isEnded())
        assertTrue(halfway.isEnded())
        assertTrue(streams.single().closed.await(5, TimeUnit.SECONDS))
        ServerSocket(port, 1, LOOPBACK).close()
    }

    @Test
    fun `the port is free as soon as close returns`() {
        repeat(100) {
            val server = server(unused())
            server.close()
            ServerSocket(server.boundPort, 1, LOOPBACK).close()
        }
    }

    @Test
    fun `a connection that comes up after closing is closed`() {
        val isConnecting = CountDownLatch(1)
        val mayConnect = CountDownLatch(1)
        val echo = echoServer()
        val connect = toLoopback(echo)
        val server = server { host, port ->
            isConnecting.countDown()
            mayConnect.await()
            connect.openDirectTcpIp(host, port)
        }
        val client = connectTo(server)
        client.greet()
        client.requestName("echo", 7)
        isConnecting.await()

        server.close()
        mayConnect.countDown()

        assertTrue(client.isEnded())
        while (streams.isEmpty()) Thread.sleep(5)
        assertTrue(streams.single().closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `port zero is refused without opening a connection`() {
        val echo = echoServer()
        val server = server(toLoopback(echo))

        val ipv4Client = connectTo(server)
        ipv4Client.greet()
        ipv4Client.request(1, byteArrayOf(127, 0, 0, 1), 0)
        assertArrayEquals(failure(1), ipv4Client.read(10))
        assertTrue(ipv4Client.isEnded())

        val domainClient = connectTo(server)
        domainClient.greet()
        domainClient.requestName("example.com", 0)
        assertArrayEquals(failure(1), domainClient.read(10))
        assertTrue(domainClient.isEnded())

        assertTrue("opener must not be called for port 0", requested.isEmpty())
    }

    @Test
    fun `slow trickle handshake times out at total deadline`() {
        val server = server(handshakeTimeoutMs = 250, opener = unused())

        // Trickle auth methods inside negotiate() past the total deadline (1 byte every 80 ms > 250 ms total).
        val slowGreet = connectTo(server)
        slowGreet.soTimeout = 2_000
        slowGreet.send(byteArrayOf(5, 6))
        val trickleBytes = byteArrayOf(1, 2, 3, 4, 5, 0)
        val greetStartMs = System.nanoTime() / 1_000_000L
        var writeFailed = false
        for (b in trickleBytes) {
            Thread.sleep(80)
            try {
                slowGreet.send(byteArrayOf(b))
            } catch (_: IOException) {
                writeFailed = true
                break
            }
        }
        val greetEnded = writeFailed || slowGreet.isEnded()
        val greetElapsedMs = System.nanoTime() / 1_000_000L - greetStartMs
        assertTrue("expected slowloris greeting to be dropped by total deadline, elapsed=${greetElapsedMs}ms", greetEnded)

        // Fast greeting, then trickle request bytes past the shared handshake deadline.
        val slowRequest = connectTo(server)
        slowRequest.soTimeout = 2_000
        slowRequest.greet()
        val requestBytes = byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 80)
        var reqWriteFailed = false
        for (b in requestBytes) {
            Thread.sleep(80)
            try {
                slowRequest.send(byteArrayOf(b))
            } catch (_: IOException) {
                reqWriteFailed = true
                break
            }
        }
        assertTrue("expected slowloris request to be dropped by total deadline", reqWriteFailed || slowRequest.isEnded())
    }

    @Test
    fun `rejects clients beyond maxClients cap and accepts again after one leaves`() {
        val echo = echoServer()
        val server = server(maxClients = 3, opener = toLoopback(echo))

        val active = (1..3).map {
            connectTo(server).apply {
                greet()
                requestName("echo", 7)
                assertArrayEquals(SUCCESS, read(10))
            }
        }

        // 4th client must be dropped immediately while all 3 slots are occupied.
        val rejected = connectTo(server)
        rejected.soTimeout = 2_000
        assertTrue("client beyond maxClients cap should be dropped", rejected.isEnded())

        // Release one slot and verify a new client is accepted.
        active.first().close()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var accepted = false
        while (!accepted && System.nanoTime() < deadline) {
            val replacement = connectTo(server)
            replacement.soTimeout = 2_000
            try {
                replacement.greet()
                replacement.requestName("echo", 7)
                assertArrayEquals(SUCCESS, replacement.read(10))
                replacement.assertEchoes("back".encodeToByteArray())
                accepted = true
            } catch (_: IOException) {
                Thread.sleep(20)
            }
        }
        assertTrue("expected a new client to be accepted once a slot freed", accepted)
    }

    @Test
    fun `empty domain name is refused without opening a connection`() {
        val echo = echoServer()
        val server = server(toLoopback(echo))
        val client = connectTo(server)
        client.greet()

        client.requestName("", 80)

        assertArrayEquals(failure(1), client.read(10))
        assertTrue(client.isEnded())
        assertTrue("opener must not be called for empty domain", requested.isEmpty())
    }

    @Test
    fun `wrong SOCKS version on the request frame drops the client`() {
        val echo = echoServer()
        val server = server(toLoopback(echo))
        val client = connectTo(server)
        client.greet()

        client.send(byteArrayOf(4, 1, 0, 1, 127, 0, 0, 1, 0, 80))

        assertTrue(client.isEnded())
        assertTrue("opener must not be called for invalid request version", requested.isEmpty())
    }

    @Test
    fun `stalled handshake closes after timeout`() {
        val server = server(handshakeTimeoutMs = 200, opener = unused())

        val silent = connectTo(server)
        silent.soTimeout = 2_000
        assertTrue("idle client before greeting should time out", silent.isEnded())

        val stalledAfterGreeting = connectTo(server)
        stalledAfterGreeting.soTimeout = 2_000
        stalledAfterGreeting.greet()
        assertTrue("idle client after greeting should time out", stalledAfterGreeting.isEnded())
    }

    @Test
    fun acceptedSocket_setsKeepAliveTrue_andSharesBoundedThreadCap() {
        val echo = echoServer()
        val first = Socks5Server("127.0.0.1", 0, toLoopback(echo)).also { resources += it }
        val second = Socks5Server("127.0.0.1", 0, toLoopback(echo)).also { resources += it }

        // 1. All Socks5Server instances must share a single bounded dispatcher.
        assertSame(
            "expected Socks5Server instances to share one process-wide bounded dispatcher",
            dispatcherOf(first),
            dispatcherOf(second),
        )

        // 2. Accepted client sockets must enable SO_KEEPALIVE so half-open peers are reaped.
        val probe = connectTo(first)
        probe.greet()
        probe.requestName("echo", 7)
        assertArrayEquals(SUCCESS, probe.read(10))
        probe.assertEchoes("ping".encodeToByteArray())
        val acceptedSockets = acceptedSocketsOf(first)
        assertEquals(1, acceptedSockets.size)
        assertTrue("expected accepted SOCKS5 socket to enable SO_KEEPALIVE", acceptedSockets.single().keepAlive)
        probe.close()
        assertTrue(streams.single().closed.await(5, TimeUnit.SECONDS))

        // 3. Two concurrent -D servers share the global cap (<= 64 active clients total) without deadlock.
        val activeAcrossBoth = mutableListOf<Socket>()
        var rejectedCount = 0
        for (target in listOf(first, second)) {
            repeat(40) {
                val client = connectTo(target)
                client.soTimeout = 2_000
                val established = try {
                    client.greet()
                    client.requestName("echo", 7)
                    assertArrayEquals(SUCCESS, client.read(10))
                    true
                } catch (_: IOException) {
                    false
                }
                if (established) {
                    activeAcrossBoth += client
                } else {
                    rejectedCount++
                }
            }
        }
        assertTrue(
            "expected shared cap to reject overflow across two servers, accepted=${activeAcrossBoth.size}",
            activeAcrossBoth.size in 60..64 && rejectedCount >= 16,
        )
        // Every accepted connection must still have both pump threads available (no starvation deadlock).
        activeAcrossBoth.first().assertEchoes("first".encodeToByteArray())
        activeAcrossBoth.last().assertEchoes("last".encodeToByteArray())
        activeAcrossBoth.forEach { it.close() }
        streams.forEach { assertTrue(it.closed.await(5, TimeUnit.SECONDS)) }

        // 4. Single server via public constructor enforces default MAX_CLIENTS = 64.
        second.close()
        // Wait briefly for second's accept coroutine to release its shared server slot.
        val singleClients = mutableListOf<Socket>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (singleClients.size < 64 && System.nanoTime() < deadline) {
            val client = connectTo(first)
            client.soTimeout = 2_000
            val established = try {
                client.greet()
                client.requestName("echo", 7)
                assertArrayEquals(SUCCESS, client.read(10))
                true
            } catch (_: IOException) {
                false
            }
            if (established) {
                singleClients += client
            } else {
                Thread.sleep(10)
            }
        }
        assertEquals("expected single server default cap of 64 clients", 64, singleClients.size)
        val sixtyFifth = connectTo(first)
        sixtyFifth.soTimeout = 2_000
        assertTrue("65th client should be rejected by default MAX_CLIENTS = 64", sixtyFifth.isEnded())
        singleClients.last().assertEchoes("ok".encodeToByteArray())
        singleClients.forEach { it.close() }
        streams.forEach { assertTrue(it.closed.await(5, TimeUnit.SECONDS)) }
        first.close()
        val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (acceptedSocketsOf(first).isNotEmpty() && System.nanoTime() < drainDeadline) {
            Thread.sleep(5)
        }
        assertEquals(emptyList<Socket>(), acceptedSocketsOf(first))
    }

    private fun dispatcherOf(server: Socks5Server): ContinuationInterceptor? {
        val scopeField = Socks5Server::class.java.getDeclaredField("scope").apply { isAccessible = true }
        val scope = scopeField.get(server) as CoroutineScope
        return scope.coroutineContext[ContinuationInterceptor]
    }

    private fun acceptedSocketsOf(server: Socks5Server): List<Socket> {
        val clientsField = Socks5Server::class.java.getDeclaredField("clients").apply { isAccessible = true }
        val clients = clientsField.get(server) as Set<*>
        return synchronized(clients) {
            clients.mapNotNull { client ->
                client ?: return@mapNotNull null
                val socketField = client.javaClass.getDeclaredField("socket").apply { isAccessible = true }
                socketField.get(client) as Socket
            }
        }
    }

    private fun server(
        maxClients: Int = 128,
        handshakeTimeoutMs: Int = 15_000,
        opener: DirectTcpOpener,
    ) = Socks5Server("127.0.0.1", 0, opener, maxClients, handshakeTimeoutMs).also { resources += it }

    private fun server(opener: DirectTcpOpener) = server(maxClients = 128, handshakeTimeoutMs = 15_000, opener = opener)

    private fun unused() = DirectTcpOpener { _, _ -> error("Nothing should be opened") }

    private fun toLoopback(port: Int) = DirectTcpOpener { host, targetPort ->
        requested += host to targetPort
        LoopbackStream(Socket(LOOPBACK, port)).also { streams += it }
    }

    private fun echoServer(): Int {
        val server = ServerSocket(0, 50, LOOPBACK).also { resources += it }
        thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    runCatching { socket.use { it.getInputStream().copyTo(it.getOutputStream()) } }
                }
            }
        }
        return server.localPort
    }

    private fun connectTo(server: Socks5Server): Socket = Socket().also {
        resources += it
        it.connect(InetSocketAddress(LOOPBACK, server.boundPort))
    }

    private fun Socket.send(bytes: ByteArray) = getOutputStream().run {
        write(bytes)
        flush()
    }

    private fun Socket.read(count: Int): ByteArray =
        ByteArray(count).also { DataInputStream(getInputStream()).readFully(it) }

    private fun Socket.isEnded(): Boolean = try {
        getInputStream().read() == -1
    } catch (_: IOException) {
        true
    }

    private fun Socket.greet() {
        send(byteArrayOf(5, 1, 0))
        assertArrayEquals(byteArrayOf(5, 0), read(2))
    }

    private fun Socket.request(type: Int, address: ByteArray, port: Int, command: Int = 1) = send(
        byteArrayOf(5, command.toByte(), 0, type.toByte()) + address +
            byteArrayOf((port shr 8).toByte(), port.toByte()),
    )

    private fun Socket.requestName(name: String, port: Int) =
        request(3, byteArrayOf(name.length.toByte()) + name.encodeToByteArray(), port)

    private fun Socket.assertEchoes(bytes: ByteArray) {
        thread(isDaemon = true) { send(bytes) }
        assertArrayEquals(bytes, read(bytes.size))
    }

    private class LoopbackStream(private val socket: Socket) : DirectTcpStream {
        val closed = CountDownLatch(1)

        override val inputStream: InputStream = socket.getInputStream()
        override val outputStream: OutputStream = object : OutputStream() {
            private val to = socket.getOutputStream()

            override fun write(b: Int) = to.write(b)

            override fun write(b: ByteArray, off: Int, len: Int) = to.write(b, off, len)

            override fun close() = socket.shutdownOutput()
        }

        override fun close() {
            socket.close()
            closed.countDown()
        }
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val SUCCESS = failure(0)

        fun failure(code: Int) = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)
    }
}
