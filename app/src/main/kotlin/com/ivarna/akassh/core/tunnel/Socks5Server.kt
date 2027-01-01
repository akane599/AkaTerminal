package com.ivarna.akassh.core.tunnel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A TCP connection made from the far end of the tunnel. */
interface DirectTcpStream : Closeable {
    /** Ends when the target closes its side, or on [close]. */
    val inputStream: InputStream

    /** Closing it only ends this direction; the target can still answer. */
    val outputStream: OutputStream
}

fun interface DirectTcpOpener {
    /**
     * Blocks until connected. [host] is a name or an address, and names are for the far end to resolve.
     *
     * @throws IOException if the target can't be reached
     */
    fun openDirectTcpIp(host: String, port: Int): DirectTcpStream
}

/**
 * A SOCKS5 proxy (RFC 1928; CONNECT only, no authentication) whose connections are made by [opener].
 *
 * It listens as soon as it is created. [close] does network I/O and doesn't belong on the main thread.
 *
 * @param localPort 0 picks a free port, see [boundPort]
 * @throws IOException if the address can't be bound
 */
class Socks5Server internal constructor(
    bindAddress: String,
    localPort: Int,
    private val opener: DirectTcpOpener,
    private val maxClients: Int,
    private val handshakeTimeoutMs: Int,
) : Closeable {

    constructor(
        bindAddress: String,
        localPort: Int,
        opener: DirectTcpOpener,
    ) : this(bindAddress, localPort, opener, MAX_CLIENTS, HANDSHAKE_TIMEOUT_MS)

    init {
        require(maxClients > 0) { "maxClients must be positive" }
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be positive" }
    }

    private val serverSocket = ServerSocket(localPort, BACKLOG, InetAddress.getByName(bindAddress))

    val boundPort: Int = serverSocket.localPort

    // Every client blocks two threads for as long as it is connected. All Socks5Server instances
    // share one bounded IO view so concurrent -D tunnels cannot multiply thread usage or starve
    // the rest of the app.
    private val scope = CoroutineScope(SupervisorJob() + sharedDispatcher)

    /** Guards itself and [isClosed]. */
    private val clients = HashSet<Client>()
    private var isClosed = false
    private val acceptEnded = CountDownLatch(1)

    init {
        val releaseServer = acquireSharedServer()
        scope.launch {
            try {
                acceptClients()
            } finally {
                releaseServer()
            }
        }.invokeOnCompletion {
            releaseServer()
            acceptEnded.countDown()
        }
    }

    /** Stops listening and drops every connection. Waits up to a second until the port is free again. */
    override fun close() {
        val open = synchronized(clients) {
            isClosed = true
            clients.toList().also { clients.clear() }
        }
        runCatching { serverSocket.close() }
        open.forEach { it.close() }
        scope.cancel()
        // The kernel keeps the port until the thread in accept() has left it.
        try {
            acceptEnded.await(ACCEPT_END_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private suspend fun acceptClients() {
        while (true) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                if (serverSocket.isClosed) return
                // Out of file descriptors, for one, which passes.
                delay(ACCEPT_RETRY_MS)
                continue
            }
            val client = Client(socket)
            val releaseShared = synchronized(clients) {
                if (!isClosed && clients.size < maxClients) {
                    tryAcquireSharedClient()?.also { clients.add(client) }
                } else {
                    null
                }
            }
            if (releaseShared == null) {
                client.close()
                continue
            }
            scope.launch {
                try {
                    serve(client)
                } catch (_: Exception) {
                    // The client left, or broke the protocol. Only its own connection ends.
                } finally {
                    client.close()
                    synchronized(clients) { clients.remove(client) }
                    releaseShared()
                }
            }.invokeOnCompletion { releaseShared() }
        }
    }

    private suspend fun serve(client: Client) {
        val socket = client.socket
        socket.tcpNoDelay = true
        socket.keepAlive = true
        // Not buffered: a client may send its first data right behind the request.
        val rawInput = socket.getInputStream()
        val deadlineNanos = System.nanoTime() + handshakeTimeoutMs.toLong() * 1_000_000L
        val handshakeInput = DataInputStream(DeadlineInputStream(socket, rawInput, deadlineNanos))
        val output = socket.getOutputStream()

        if (!negotiate(handshakeInput, output)) return
        val target = readRequest(handshakeInput, output) ?: return
        val stream = try {
            opener.openDirectTcpIp(target.host, target.port)
        } catch (e: Exception) {
            output.reply(replyFor(e))
            return
        }
        // [close] may have run while connecting.
        if (!client.attach(stream)) return
        output.reply(REPLY_SUCCEEDED)
        socket.soTimeout = 0

        coroutineScope {
            launch { pump(client, rawInput, stream.outputStream) { stream.outputStream.close() } }
            pump(client, stream.inputStream, output) { socket.shutdownOutput() }
        }
    }

    private fun negotiate(input: DataInputStream, output: OutputStream): Boolean {
        if (input.readUnsignedByte() != VERSION) return false
        val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
        val isAccepted = NO_AUTHENTICATION in methods
        output.write(byteArrayOf(VERSION.toByte(), if (isAccepted) NO_AUTHENTICATION else NO_ACCEPTABLE_METHOD))
        output.flush()
        return isAccepted
    }

    /** Null if the request was refused, which the client has been told then. */
    private fun readRequest(input: DataInputStream, output: OutputStream): Target? {
        if (input.readUnsignedByte() != VERSION) return null
        val command = input.readUnsignedByte()
        input.readUnsignedByte() // Reserved.
        val host = when (input.readUnsignedByte()) {
            ADDRESS_IPV4 -> input.readAddress(4)
            ADDRESS_DOMAIN -> ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString()
            ADDRESS_IPV6 -> input.readAddress(16)
            else -> {
                output.reply(REPLY_ADDRESS_TYPE_NOT_SUPPORTED)
                return null
            }
        }
        val port = input.readUnsignedShort()
        if (command != COMMAND_CONNECT) {
            output.reply(REPLY_COMMAND_NOT_SUPPORTED)
            return null
        }
        if (host.isEmpty() || port !in 1..65535) {
            output.reply(REPLY_GENERAL_FAILURE)
            return null
        }
        return Target(host, port)
    }

    /** Copies until [from] ends, then passes the end on with [finish]. A failure ends both directions. */
    private fun pump(client: Client, from: InputStream, to: OutputStream, finish: () -> Unit) {
        try {
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = from.read(buffer)
                if (count < 0) break
                to.write(buffer, 0, count)
                to.flush()
            }
            finish()
        } catch (_: Exception) {
            client.close()
        }
    }

    private class Target(val host: String, val port: Int)

    /** Bounds total wall-clock time across all handshake reads, not just idle gaps between reads. */
    private class DeadlineInputStream(
        private val socket: Socket,
        private val delegate: InputStream,
        private val deadlineNanos: Long,
    ) : InputStream() {
        override fun read(): Int {
            applyRemainingTimeout()
            return delegate.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            applyRemainingTimeout()
            return delegate.read(b, off, len)
        }

        private fun applyRemainingTimeout() {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) throw SocketTimeoutException("SOCKS5 handshake timed out")
            // Round up so 1ns..1ms becomes 1ms — 0 would disable SO_TIMEOUT altogether.
            val remainingMs = ((remainingNanos - 1L) / 1_000_000L + 1L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            socket.soTimeout = remainingMs
        }
    }

    private class Client(val socket: Socket) : Closeable {
        private var stream: DirectTcpStream? = null
        private var isClosed = false

        /** Ties [opened] to this client. False, with [opened] closed, if the client is closed already. */
        fun attach(opened: DirectTcpStream): Boolean {
            synchronized(this) {
                if (!isClosed) {
                    stream = opened
                    return true
                }
            }
            opened.close()
            return false
        }

        override fun close() {
            val opened = synchronized(this) {
                isClosed = true
                stream.also { stream = null }
            }
            runCatching { socket.close() }
            runCatching { opened?.close() }
        }
    }

    private companion object {
        const val BACKLOG = 50
        const val MAX_CLIENTS = 64
        const val MAX_SHARED_THREADS = 2 * MAX_CLIENTS + 1
        const val BUFFER_BYTES = 8 * 1024
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val ACCEPT_RETRY_MS = 200L
        const val ACCEPT_END_TIMEOUT_MS = 1_000L

        private val sharedDispatcher = Dispatchers.IO.limitedParallelism(MAX_SHARED_THREADS)
        private val sharedPoolLock = Any()
        private var sharedServers = 0
        private var sharedClients = 0

        private fun acquireSharedServer(): () -> Unit {
            synchronized(sharedPoolLock) { sharedServers++ }
            val released = AtomicBoolean(false)
            return {
                if (released.compareAndSet(false, true)) {
                    synchronized(sharedPoolLock) { sharedServers-- }
                }
            }
        }

        private fun tryAcquireSharedClient(): (() -> Unit)? {
            synchronized(sharedPoolLock) {
                if (sharedServers + 2 * (sharedClients + 1) > MAX_SHARED_THREADS) return null
                sharedClients++
            }
            val released = AtomicBoolean(false)
            return {
                if (released.compareAndSet(false, true)) {
                    synchronized(sharedPoolLock) { sharedClients-- }
                }
            }
        }

        const val VERSION = 5
        const val NO_AUTHENTICATION: Byte = 0
        const val NO_ACCEPTABLE_METHOD: Byte = -1 // 0xFF
        const val COMMAND_CONNECT = 1
        const val ADDRESS_IPV4 = 1
        const val ADDRESS_DOMAIN = 3
        const val ADDRESS_IPV6 = 4

        const val REPLY_SUCCEEDED = 0
        const val REPLY_GENERAL_FAILURE = 1
        const val REPLY_HOST_UNREACHABLE = 4
        const val REPLY_CONNECTION_REFUSED = 5
        const val REPLY_COMMAND_NOT_SUPPORTED = 7
        const val REPLY_ADDRESS_TYPE_NOT_SUPPORTED = 8

        fun replyFor(error: Exception): Int = when (error) {
            is NoRouteToHostException, is UnknownHostException, is SocketTimeoutException -> REPLY_HOST_UNREACHABLE
            is IOException -> REPLY_CONNECTION_REFUSED
            else -> REPLY_GENERAL_FAILURE
        }

        /** With 0.0.0.0:0 as the bound address: the one at the far end isn't known. */
        fun OutputStream.reply(code: Int) {
            write(byteArrayOf(VERSION.toByte(), code.toByte(), 0, ADDRESS_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
            flush()
        }

        fun DataInputStream.readAddress(length: Int): String =
            InetAddress.getByAddress(ByteArray(length).also(::readFully)).hostAddress.orEmpty()
    }
}
