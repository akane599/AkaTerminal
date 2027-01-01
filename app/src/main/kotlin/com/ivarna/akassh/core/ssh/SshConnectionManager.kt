package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KnownHostsStore
import com.ivarna.akassh.core.vault.canonicalHostKeyId
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.ServerSocketFactory
import com.jcraft.jsch.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The hosts to connect to for [target], outermost jump host first and [target] last.
 *
 * @throws IllegalArgumentException if a jump host is missing or the jumps go in a circle
 */
fun resolveJumpChain(target: HostProfile, lookup: HostLookup): List<HostProfile> {
    val chain = ArrayDeque(listOf(target))
    val visited = mutableSetOf(target.id)
    var jumpId = target.jumpHostId
    while (!jumpId.isNullOrBlank()) {
        val from = chain.first().displayTitle
        require(visited.add(jumpId)) { "The jump hosts of ${target.displayTitle} go in a circle at $from" }
        val jump = requireNotNull(lookup.findHost(jumpId)) {
            if (lookup.isUnlocked) "The jump host of $from no longer exists" else "Unlock the vault to use a jump host"
        }
        chain.addFirst(jump)
        jumpId = jump.jumpHostId
    }
    return chain.toList()
}

/** The server turned a channel down, as it does once its MaxSessions are in use. */
class SshChannelRefusedException internal constructor(cause: JSchException) : IOException(cause.message, cause)

/** [Channel.connect], telling a refusal by the server from other failures. */
internal fun Channel.connectOrRefused(timeoutMs: Int) {
    try {
        connect(timeoutMs)
    } catch (e: JSchException) {
        // For a refused channel, the exit status holds the server's reason.
        throw if (exitStatus >= 0) SshChannelRefusedException(e) else e
    }
}

/** Whether to try a channel that [error] says was refused on [lease] once more, on a connection of its own. */
internal fun isRetryableIsolated(error: Throwable, lease: SshSessionLease): Boolean =
    error is SshChannelRefusedException && lease.isShared && lease.isConnected

/** An established SSH connection, as the pool sees it. */
internal interface SshLink {
    val session: Session
    val remoteAddress: String
    val isConnected: Boolean

    /** When something last arrived, in [System.nanoTime]. */
    val lastReadAtNanos: Long

    /** False while the reader is busy passing on what arrived, so that an answer may be waiting unread. */
    val isAwaitingData: Boolean

    /**
     * Returns true if a [probe] is needed for the change to take effect: the reader waits with the old
     * timeout, or none while keepalives were off, and only looks at the interval again once something
     * arrives. So for any shorter interval.
     */
    fun setKeepAliveSeconds(seconds: Int): Boolean

    /**
     * [listener] runs once if the connection ends without [disconnect] or [abort]: the server or the
     * network ended it. On the thread that noticed, mostly JSch's reader, or at once if it has ended already.
     */
    fun setOnLost(listener: () -> Unit)

    /** Sends one keepalive, which the server answers. Network I/O. */
    fun probe()

    /** Network I/O. */
    fun disconnect()

    /** [disconnect] without a goodbye, whose sending could block for minutes on a dead connection. */
    fun abort()
}

/** Connects a single hop, through the session of the previous one (`via`) if there is one. */
internal fun interface SshDialer {
    suspend fun dial(
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions,
        via: SshSessionLease?,
    ): SshLink
}

/**
 * Shares one SSH connection per saved host between everything that uses it.
 *
 * Hosts that aren't saved (quick connect) get a connection of their own, and so does whoever asks for
 * an [isolated][SshConnectOptions.isolated] one. Every hop of a ProxyJump chain is pooled like any
 * other host, and a connection holds a lease on the hop it runs through.
 *
 * Closing leases, [closeAll] and [updateKeepAliveForAll] return at once and may be called on the
 * main thread; the network work happens in the background.
 *
 * @param onDeadSessionDetected called in the background after a connection that didn't answer its
 *   [probe][SshLink.probe] was cut off. Its leases aren't connected any more by then.
 * @param onConnectionLost called in the background once for each connection that the server or the
 *   network ended, not this pool. Its leases aren't connected any more by then.
 */
class SshConnectionManager internal constructor(
    private val dialer: SshDialer,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onDeadSessionDetected: () -> Unit = {},
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
    private val closeTimeoutMs: Long = CLOSE_TIMEOUT_MS,
    private val onConnectionLost: () -> Unit = {},
) : SshConnector {

    constructor(
        knownHosts: KnownHostsStore,
        onDeadSessionDetected: () -> Unit = {},
        onConnectionLost: () -> Unit = {},
    ) : this(
        JschDialer(HostKeyVerifier(knownHosts)),
        onDeadSessionDetected = onDeadSessionDetected,
        onConnectionLost = onConnectionLost,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** Per host: held while connecting, so that a second user waits for the first one's connection. */
    private val connectLocksLock = Any()
    private val connectLocks = HashMap<String, RefCountedMutex>()

    // A plain monitor, as closing a lease can't suspend. Only ever held for a few field accesses.
    private val stateLock = Any()

    /** The connections new users may share, by host id. */
    private val pool = HashMap<String, PooledConnection>()

    /** Every open connection, also unshared and superseded ones; jump hosts before their targets. */
    private val live = LinkedHashSet<PooledConnection>()

    private var closeCount = 0
    private var keepAlivePolicy: SshConnectOptions? = null
    private var keepAlivePolicyCount = 0

    /** @throws IllegalArgumentException for an unusable jump host chain, see [resolveJumpChain] */
    override suspend fun acquire(
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions,
    ): SshSessionLease {
        val chain = resolveJumpChain(profile, lookup)
        val hops = chain.mapIndexed { index, host ->
            Hop(
                profile = host.withoutSecrets(),
                poolKey = host.id.takeIf { !options.isolated && it.isNotBlank() && lookup.findHost(it) != null },
                route = chain.take(index + 1).map { "${it.username}@${canonicalHostKeyId(it.hostname, it.port)}" },
            )
        }
        val closesBefore = synchronized(stateLock) { closeCount }

        // The connected hop closest to the target saves everything before it. From there, one hop at
        // a time and holding only that hop's lock.
        var lease: SshSessionLease? = null
        var connected = hops.size
        while (connected > 0) {
            lease = reuse(hops[connected - 1], closesBefore)
            if (lease != null) break
            connected--
        }
        for (index in connected until hops.size) {
            lease = connect(hops[index], chain[index], lease, closesBefore, lookup, interaction, options)
        }
        return checkNotNull(lease)
    }

    override suspend fun execCommand(
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        command: String,
        timeoutMs: Long,
        options: SshConnectOptions,
    ): SshExecResult {
        val lease = acquire(profile, lookup, interaction, options)
        try {
            return withContext(ioDispatcher) { exec(lease, command, timeoutMs) }
        } catch (e: SshChannelRefusedException) {
            if (!isRetryableIsolated(e, lease)) throw e
        } finally {
            lease.close()
        }
        return execCommand(profile, lookup, interaction, command, timeoutMs, options.copy(isolated = true))
    }

    /** Applies a new keepalive policy to every connection, also to those still being set up. */
    fun updateKeepAliveForAll(isInBackground: Boolean, foregroundSeconds: Int, backgroundSeconds: Int) {
        val policy = SshConnectOptions(
            foregroundKeepAliveSeconds = foregroundSeconds,
            backgroundKeepAliveSeconds = backgroundSeconds,
            isInBackground = isInBackground,
        )
        val (policyCount, connections) = synchronized(stateLock) {
            keepAlivePolicy = policy
            keepAlivePolicyCount++
            keepAlivePolicyCount to live.toList()
        }
        connections.forEach {
            applyKeepAlivePolicy(it, policyCount, policy.effectiveKeepAliveSeconds(it.profile.keepAliveSeconds))
        }
    }

    /** Disconnects everything; attempts that are still connecting fail once they get through. */
    fun closeAll() {
        val connections = synchronized(stateLock) {
            closeCount++
            pool.clear()
            live.toList().also { all ->
                all.forEach { it.isClosed = true }
                live.clear()
            }
        }
        if (connections.isEmpty()) return

        // Fan out independent teardowns concurrently so one stalled socket cannot block the rest,
        // while still letting targets disconnect before their jump host within a bounded timeout.
        val done = connections.associateWith { CompletableDeferred<Unit>() }
        val children = HashMap<PooledConnection, MutableList<CompletableDeferred<Unit>>>()
        for (connection in connections) {
            val parentConnection = (connection.parent as? Lease)?.connection ?: continue
            done[connection]?.let { children.getOrPut(parentConnection) { mutableListOf() } += it }
        }
        for (connection in connections.asReversed()) {
            val myDone = done.getValue(connection)
            val myChildren = children[connection].orEmpty()
            scope.launch {
                try {
                    if (myChildren.isNotEmpty()) {
                        withTimeoutOrNull(closeTimeoutMs) { myChildren.forEach { it.await() } }
                    }
                    tearDownBounded(connection)
                } finally {
                    myDone.complete(Unit)
                }
            }
        }
    }

    private suspend fun tearDownBounded(connection: PooledConnection) {
        val tearDownJob = scope.launch { connection.tearDown() }
        if (tearDownJob.isCompleted) return
        val finished = withTimeoutOrNull(closeTimeoutMs) {
            tearDownJob.join()
            true
        }
        if (finished == null) {
            runCatching { connection.link.abort() }
            runCatching { connection.parent?.close() }
        }
    }

    private suspend fun disconnectBounded(link: SshLink) {
        val disconnectJob = scope.launch { runCatching { link.disconnect() } }
        if (disconnectJob.isCompleted) return
        val finished = withTimeoutOrNull(closeTimeoutMs) {
            disconnectJob.join()
            true
        }
        if (finished == null) {
            runCatching { link.abort() }
        }
    }

    private suspend fun connect(
        hop: Hop,
        dialProfile: HostProfile,
        via: SshSessionLease?,
        closesBefore: Int,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions,
    ): SshSessionLease {
        var parent = via
        try {
            return withConnectLock(hop.poolKey) {
                reuse(hop, closesBefore) ?: run {
                    val link = dialer.dial(dialProfile, lookup, interaction, options, via)
                    // Nothing below suspends, so a cancellation can't lose the connection.
                    val connection = PooledConnection(hop, link, via)
                    val lease = register(connection, closesBefore)
                    if (lease == null) {
                        scope.launch { disconnectBounded(link) }
                        throw IOException("The connection was closed")
                    }
                    parent = null
                    lease
                }
            }
        } finally {
            // Failed, or someone else connected this hop in the meantime.
            parent?.close()
        }
    }

    private suspend fun <T> withConnectLock(poolKey: String?, block: suspend () -> T): T {
        if (poolKey == null) return block()
        val entry = synchronized(connectLocksLock) {
            connectLocks.getOrPut(poolKey) { RefCountedMutex() }.also { it.waiters++ }
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(connectLocksLock) {
                if (--entry.waiters == 0 && connectLocks[poolKey] === entry) {
                    connectLocks.remove(poolKey)
                }
            }
        }
    }

    /** A new lease on the pooled connection to [hop], dropping it from the pool if it is unusable. */
    private fun reuse(hop: Hop, closesBefore: Int): SshSessionLease? = synchronized(stateLock) {
        if (closeCount != closesBefore) throw IOException("The connection was closed")
        val connection = hop.poolKey?.let { pool[it] } ?: return null
        // The route differs once the host, or a jump host before it, was edited. Leases that are
        // out keep the old connection until they close.
        if (!connection.link.isConnected || connection.hop.route != hop.route) {
            pool.remove(hop.poolKey)
            return null
        }
        connection.leases++
        Lease(connection, hop.profile)
    }

    /** Null if [closeAll] ran since the connection attempt started. */
    private fun register(connection: PooledConnection, closesBefore: Int): SshSessionLease? {
        // The options it was dialed with may be older than the policy, also if that didn't change since.
        val currentPolicy = synchronized(stateLock) {
            if (closeCount != closesBefore) return null
            connection.leases++
            live += connection
            connection.hop.poolKey?.let { pool[it] = connection }
            keepAlivePolicy?.let { keepAlivePolicyCount to it }
        }
        // Not on JSch's reader, which the listener must not hold up.
        connection.link.setOnLost { scope.launch { onConnectionLost() } }
        if (currentPolicy != null) {
            val (policyCount, policy) = currentPolicy
            applyKeepAlivePolicy(
                connection,
                policyCount,
                policy.effectiveKeepAliveSeconds(connection.profile.keepAliveSeconds),
            )
        }
        return Lease(connection, connection.profile)
    }

    private fun release(connection: PooledConnection) {
        synchronized(stateLock) {
            if (--connection.leases > 0 || connection.isClosed) return
            connection.isClosed = true
            live -= connection
            val poolKey = connection.hop.poolKey
            if (poolKey != null && pool[poolKey] === connection) pool.remove(poolKey)
        }
        scope.launch { tearDownBounded(connection) }
    }

    private fun applyKeepAlivePolicy(connection: PooledConnection, policyCount: Int, seconds: Int) {
        synchronized(connection.keepAliveLock) {
            if (policyCount < connection.appliedPolicyCount) return
            connection.appliedPolicyCount = policyCount
            setKeepAlive(connection, seconds)
        }
    }

    private fun setKeepAlive(connection: PooledConnection, seconds: Int) {
        if (connection.link.setKeepAliveSeconds(seconds.coerceAtLeast(0))) {
            connection.replaceProbe(scope.launch { probe(connection) })
        } else if (seconds <= 0) {
            // Back in the background, where an answer may take its time.
            connection.replaceProbe(null)
        }
    }

    /**
     * Cuts the connection off if it doesn't answer. Nothing else would for a quarter of an hour: its
     * reader still waits without a timeout, and TCP goes on resending.
     */
    private suspend fun probe(connection: PooledConnection) {
        val link = connection.link
        val sentAt = System.nanoTime()
        // On its own, as it blocks while the connection takes no more data. Fails when the connection
        // died in the meantime, which its reader reports.
        scope.launch {
            runCatching {
                connection.withGlobalRequestTurn {
                    connection.mayHaveUnansweredKeepAlive = true
                    link.probe()
                }
            }
        }
        delay(probeTimeoutMs)
        if (!link.isConnected || !link.isAwaitingData || link.lastReadAtNanos - sentAt >= 0) return
        synchronized(stateLock) {
            val poolKey = connection.hop.poolKey
            if (poolKey != null && pool[poolKey] === connection) pool.remove(poolKey)
        }
        runCatching { link.abort() }
        onDeadSessionDetected()
    }

    private suspend fun exec(lease: SshSessionLease, command: String, timeoutMs: Long): SshExecResult {
        val stdout = BoundedOutput(MAX_EXEC_OUTPUT_BYTES)
        val stderr = BoundedOutput(MAX_EXEC_OUTPUT_BYTES)
        val channel = lease.openChannel("exec") as? ChannelExec
            ?: throw IOException("Couldn't open a command channel")
        try {
            channel.setCommand(command)
            channel.setInputStream(null)
            channel.setOutputStream(stdout)
            channel.setErrStream(stderr)
            withTimeoutOrNull(timeoutMs) {
                runInterruptible { channel.connectOrRefused(timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()) }
                // Closed comes after all output and the exit status.
                while (!channel.isClosed) delay(EXEC_POLL_MS)
                true
            } ?: throw SocketTimeoutException("The command didn't finish within $timeoutMs ms")
            if (channel.exitStatus < 0 && !lease.isConnected) {
                throw IOException("The connection was lost while the command ran")
            }
            return SshExecResult(channel.exitStatus, stdout.text(), stderr.text(), lease.resolvedRemoteAddress)
        } finally {
            channel.disconnect()
        }
    }

    /**
     * Returns once the server has answered what was sent before, as it answers in order: JSch tells the
     * answer to a channel open, unlike a keepalive's.
     */
    private fun awaitEarlierAnswers(session: Session) {
        val channel = session.openChannel("session")
        try {
            channel.connect(PROBE_TIMEOUT_MS.toInt())
        } catch (e: JSchException) {
            // A refusal is an answer too, as when the server's MaxSessions is used up.
            if (channel.exitStatus < 0) throw IOException("No answer from the SSH server", e)
        } finally {
            channel.disconnect()
        }
    }

    private class RefCountedMutex {
        val mutex = Mutex()
        var waiters = 0
    }

    /** @property poolKey null for a connection that isn't shared */
    private class Hop(val profile: HostProfile, val poolKey: String?, val route: List<String>)

    /** The mutable fields are guarded by [stateLock] (except [appliedPolicyCount], guarded by [keepAliveLock]). */
    private class PooledConnection(val hop: Hop, val link: SshLink, val parent: SshSessionLease?) {
        var leases = 0
        var isClosed = false
        val keepAliveLock = Any()
        var appliedPolicyCount = 0

        /**
         * Held by one global request at a time: JSch hands a reply to the request that waits for one,
         * whichever request it answers, and OpenSSH answers a keepalive with a refusal.
         */
        private val globalRequestTurn = Semaphore(1, true)

        /** A keepalive was sent whose answer may still come. Guarded by [globalRequestTurn]. */
        var mayHaveUnansweredKeepAlive = false

        /** Waits for the turn while the connection is up, then runs [block]. */
        fun <T> withGlobalRequestTurn(block: () -> T): T {
            while (!globalRequestTurn.tryAcquire(GLOBAL_REQUEST_WAIT_MS, TimeUnit.MILLISECONDS)) {
                if (!link.isConnected) throw IOException("The SSH connection is closed")
            }
            try {
                return block()
            } finally {
                globalRequestTurn.release()
            }
        }

        private val probe = AtomicReference<Job?>()

        val profile: HostProfile get() = hop.profile

        fun replaceProbe(next: Job?) {
            probe.getAndSet(next)?.cancel()
        }

        fun tearDown() {
            replaceProbe(null)
            try {
                runCatching { link.disconnect() }
            } finally {
                parent?.close()
            }
        }
    }

    private inner class Lease(
        val connection: PooledConnection,
        override val hostProfile: HostProfile,
    ) : SshSessionLease {
        private val isReleased = AtomicBoolean()

        override val resolvedRemoteAddress: String get() = connection.link.remoteAddress
        override val isConnected: Boolean get() = !isReleased.get() && connection.link.isConnected
        override val isShared: Boolean get() = connection.hop.poolKey != null

        override fun setKeepAliveSeconds(seconds: Int) {
            if (!isReleased.get()) synchronized(connection.keepAliveLock) { setKeepAlive(connection, seconds) }
        }

        override fun openChannel(type: String): Channel {
            val session = requireLiveSession()
            val channel = try {
                session.openChannel(type)
            } catch (e: JSchException) {
                throw IOException(e.message ?: "Couldn't open $type channel", e)
            } ?: throw IOException("Couldn't open $type channel")
            if (isReleased.get()) {
                runCatching { channel.disconnect() }
                throw IOException(CLOSED_LEASE_ERROR)
            }
            return channel
        }

        override fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream {
            val channel = openChannel("direct-tcpip") as? ChannelDirectTCPIP
                ?: throw IOException("The SSH connection is closed")
            val stream = JschDirectTcpStream(channel, host, port, connectTimeoutMs)
            if (isReleased.get()) {
                runCatching { stream.close() }
                throw IOException(CLOSED_LEASE_ERROR)
            }
            return stream
        }

        override fun setPortForwardingL(
            bindAddress: String,
            lport: Int,
            host: String,
            rport: Int,
            serverSocketFactory: ServerSocketFactory?,
            connectTimeoutMs: Int,
        ): Int {
            val session = requireLiveSession()
            val boundPort = try {
                if (serverSocketFactory != null || connectTimeoutMs > 0) {
                    session.setPortForwardingL(bindAddress, lport, host, rport, serverSocketFactory, connectTimeoutMs)
                } else {
                    session.setPortForwardingL(bindAddress, lport, host, rport)
                }
            } catch (e: JSchException) {
                throw IOException(e.message ?: "Couldn't set local port forward", e)
            }
            if (isReleased.get()) {
                runCatching { session.delPortForwardingL(bindAddress, boundPort) }
                throw IOException(CLOSED_LEASE_ERROR)
            }
            return boundPort
        }

        override fun delPortForwardingL(bindAddress: String, lport: Int) {
            val session = requireLiveSession()
            try {
                session.delPortForwardingL(bindAddress, lport)
            } catch (e: JSchException) {
                throw IOException(e.message ?: "Couldn't remove local port forward", e)
            }
        }

        override fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int) {
            val session = requireLiveSession()
            try {
                connection.withGlobalRequestTurn {
                    if (connection.mayHaveUnansweredKeepAlive) awaitEarlierAnswers(session)
                    // Answered before this one, or it would have got that answer.
                    connection.mayHaveUnansweredKeepAlive = false
                    session.setPortForwardingR(bindAddress, rport, host, lport)
                }
            } catch (e: JSchException) {
                throw IOException(e.message ?: "Couldn't set remote port forward", e)
            } finally {
                // JSch interrupts the waiting thread when the reply arrives, and this one goes back to a pool.
                Thread.interrupted()
            }
            if (isReleased.get()) {
                runCatching { session.delPortForwardingR(bindAddress, rport) }
                throw IOException(CLOSED_LEASE_ERROR)
            }
        }

        override fun delPortForwardingR(bindAddress: String?, rport: Int) {
            val session = requireLiveSession()
            try {
                session.delPortForwardingR(bindAddress, rport)
            } catch (e: JSchException) {
                throw IOException(e.message ?: "Couldn't remove remote port forward", e)
            }
        }

        override fun close() {
            if (isReleased.compareAndSet(false, true)) release(connection)
        }

        private fun requireLiveSession(): Session = synchronized(stateLock) {
            if (isReleased.get()) throw IOException(CLOSED_LEASE_ERROR)
            connection.link.session
        }
    }

    private companion object {
        const val MAX_EXEC_OUTPUT_BYTES = 1024 * 1024
        const val EXEC_POLL_MS = 20L
        const val PROBE_TIMEOUT_MS = 10_000L
        const val GLOBAL_REQUEST_WAIT_MS = 200L
        const val CLOSE_TIMEOUT_MS = 2_000L
        const val CLOSED_LEASE_ERROR = "SSH lease is closed"
    }
}

private class JschDirectTcpStream(
    private val channel: ChannelDirectTCPIP,
    host: String,
    port: Int,
    connectTimeoutMs: Int,
) : SshDirectStream {

    private val pipe = BytePipe(PIPE_BYTES)

    override val inputStream: InputStream get() = pipe.source
    override val outputStream: OutputStream

    init {
        channel.setHost(host)
        channel.setPort(port)
        channel.setOutputStream(pipe.sink)
        val failure = try {
            channel.connect(connectTimeoutMs)
            null
        } catch (e: JSchException) {
            e
        }
        // connect() keeps some of its errors to itself. Closed without an error is fine, though: a
        // short answer can be complete by now, and is waiting in the pipe.
        if (failure != null || !(channel.isConnected || channel.isClosed)) {
            val wasRefused = channel.exitStatus >= 0
            close()
            // For a refused channel, the exit status holds the server's reason.
            throw if (wasRefused) {
                ConnectException("The SSH server couldn't connect to $host:$port").apply { initCause(failure) }
            } else {
                SocketTimeoutException("No answer from the SSH server for $host:$port").apply { initCause(failure) }
            }
        }
        // Only now: its packets have the size that was agreed on while connecting.
        outputStream = channel.outputStream
    }

    override fun close() {
        // First, as JSch's reader may be blocked on a full pipe, and with it the whole session.
        pipe.close()
        channel.disconnect()
    }

    private companion object {
        const val PIPE_BYTES = 32 * 1024
    }
}

/** Keeps the first [limit] bytes and drops the rest, so a chatty command can't fill the memory. */
internal class BoundedOutput(private val limit: Int) : OutputStream() {
    private val bytes = ByteArrayOutputStream()

    @Synchronized
    override fun write(b: Int) {
        if (bytes.size() < limit) bytes.write(b)
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        bytes.write(b, off, minOf(len, limit - bytes.size()))
    }

    @Synchronized
    fun text(): String = bytes.toByteArray().decodeToString()
}
