package com.ivarna.akassh.core.tunnel

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import java.io.IOException

enum class TunnelStatus { STARTING, ACTIVE, ERROR }

/**
 * @property boundPort the listening port once [status] is [TunnelStatus.ACTIVE]: on this device, or on
 *   the server for a remote forward
 */
data class ActiveTunnel(
    val rule: PortForwardRule,
    val hostTitle: String,
    val status: TunnelStatus,
    val boundPort: Int = rule.localPort,
    val errorMessage: String? = null,
    val startedAtMs: Long = 0L,
)

/**
 * Runs port forwards, each over an SSH connection of its own: a client that stops reading can't freeze
 * a terminal, and stopping a tunnel also ends the connections that were made through it.
 *
 * [onActiveCountChanged] gets the number of [TunnelStatus.ACTIVE] tunnels whenever it changes, on any
 * thread but in order.
 */
class TunnelManager internal constructor(
    private val connector: SshConnector,
    private val onActiveCountChanged: (Int) -> Unit,
    private val forwarder: TunnelForwarder,
    private val ioDispatcher: CoroutineDispatcher,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    private val onTunnelStarted: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(
        connector: SshConnector,
        onActiveCountChanged: (Int) -> Unit = {},
        cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        onTunnelStarted: () -> Unit = {},
    ) : this(
        connector,
        onActiveCountChanged,
        JschForwarder,
        Dispatchers.IO,
        cleanupScope,
        onTunnelStarted,
        System::currentTimeMillis,
    )

    private val lock = Any()

    /** By rule id, failed ones included. Guarded by [lock], like [closing] and [Tunnel.state]. */
    private val tunnels = LinkedHashMap<String, Tunnel>()

    /** Stopped, but still holding on to their port. */
    private val closing = HashMap<String, Tunnel>()

    private val _activeTunnels = MutableStateFlow<List<ActiveTunnel>>(emptyList())

    /** Failed tunnels stay in here until they are stopped or started again. */
    val activeTunnels: StateFlow<List<ActiveTunnel>> = _activeTunnels.asStateFlow()

    val activeCount: Int get() = activeTunnels.value.count { it.status == TunnelStatus.ACTIVE }

    private val notifyLock = Any()
    private var notifiedCount = 0

    /**
     * Starts [rule], unless it is running or starting already. One that failed, or whose connection
     * was lost, is started again.
     */
    suspend fun startTunnel(
        rule: PortForwardRule,
        host: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
    ): Result<ActiveTunnel> {
        val tunnel = Tunnel(ActiveTunnel(rule, host.displayTitle, TunnelStatus.STARTING))
        while (true) {
            val previous = synchronized(lock) {
                val current = tunnels[rule.id]
                if (current != null && current.isAlive) return Result.success(current.state)
                val blocking = current ?: closing[rule.id]
                if (blocking == null) {
                    tunnels[rule.id] = tunnel
                    publish()
                }
                blocking
            } ?: break
            shutDown(previous)
        }

        return try {
            val port = supervisorScope {
                val attempt = async(start = CoroutineStart.LAZY) { open(tunnel, host, lookup, interaction, options) }
                // [shutDown] either sees the attempt, or is seen here.
                val isWanted = synchronized(lock) {
                    tunnel.attempt = attempt
                    tunnels[rule.id] === tunnel
                }
                if (!isWanted) attempt.cancel()
                attempt.await()
            }
            val started = update(tunnel) {
                it.copy(status = TunnelStatus.ACTIVE, boundPort = port, startedAtMs = clock())
            }
            if (started == null) {
                stopped()
            } else {
                onTunnelStarted()
                Result.success(started)
            }
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                shutDown(tunnel)
                throw e
            }
            withContext(NonCancellable + ioDispatcher) { tunnel.release() }
            val message = if (e is CancellationException) "The connection was cancelled" else describe(e)
            val failed = update(tunnel) { it.copy(status = TunnelStatus.ERROR, errorMessage = message) }
            when {
                failed == null -> stopped()
                // Callers would take it for their own cancellation.
                e is CancellationException -> Result.failure(IOException(message, e))
                else -> Result.failure(e)
            }
        }
    }

    /** Returns once the port is free again. Also ends a start in progress, and clears a failed tunnel. */
    suspend fun stopTunnel(ruleId: String) {
        val tunnel = synchronized(lock) { tunnels[ruleId] ?: closing[ruleId] } ?: return
        shutDown(tunnel)
    }

    /** Starts the rules of [host] that are meant to run with its sessions. Failures show in [activeTunnels]. */
    suspend fun startAutoTunnelsForHost(
        host: HostProfile,
        rules: List<PortForwardRule>,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
    ) {
        rules.filter { it.hostId == host.id && it.autoStartWithSession }
            .forEach { startTunnel(it, host, lookup, interaction, options) }
    }

    suspend fun stopTunnelsForHost(hostId: String) = stopWhere { it.rule.hostId == hostId }

    suspend fun stopAll() = stopWhere { true }

    /**
     * Marks tunnels whose connection was lost as failed, which nothing else does while they are idle.
     * Returns at once and may be called on any thread.
     */
    fun refreshLiveness() {
        val lost = synchronized(lock) {
            val dead = tunnels.values.filter { it.state.status == TunnelStatus.ACTIVE && !it.isAlive }
            dead.forEach { it.state = it.state.copy(status = TunnelStatus.ERROR, errorMessage = "Connection lost") }
            if (dead.isNotEmpty()) publish()
            dead
        }
        if (lost.isEmpty()) return
        notifyActiveCount()
        // Frees the listening ports.
        lost.forEach { tunnel ->
            cleanupScope.launch(ioDispatcher) { tunnel.release() }
        }
    }

    private suspend fun stopWhere(predicate: (ActiveTunnel) -> Boolean) = withContext(NonCancellable) {
        val matching = synchronized(lock) { (tunnels.values + closing.values).filter { predicate(it.state) } }
        coroutineScope {
            matching.forEach { tunnel -> launch { shutDown(tunnel) } }
        }
    }

    /** Returns the listening port. What it opens goes straight into [tunnel], so that nothing gets lost. */
    private suspend fun open(
        tunnel: Tunnel,
        host: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions,
    ): Int {
        val lease = connector.acquire(host, lookup, interaction, options.copy(isolated = true))
        tunnel.lease = lease
        return runInterruptible(ioDispatcher) {
            val forward = forwarder.open(lease, tunnel.state.rule, options)
            tunnel.forward = forward
            forward.boundPort
        }
    }

    /** Takes [tunnel] off the list and frees what it holds, or waits for whoever does so already. */
    private suspend fun shutDown(tunnel: Tunnel): Unit = withContext(NonCancellable) {
        val ruleId = tunnel.state.rule.id
        val isMine = synchronized(lock) {
            (tunnels[ruleId] === tunnel).also {
                if (it) {
                    tunnels.remove(ruleId)
                    closing[ruleId] = tunnel
                    publish()
                }
            }
        }
        if (isMine) {
            notifyActiveCount()
            tunnel.attempt?.cancelAndJoin()
            withContext(ioDispatcher) { tunnel.release() }
            synchronized(lock) { closing.remove(ruleId) }
            tunnel.closed.complete(Unit)
            notifyActiveCount()
        } else {
            tunnel.closed.await()
        }
    }

    /** The new state, or null if [tunnel] was stopped in the meantime. */
    private fun update(tunnel: Tunnel, change: (ActiveTunnel) -> ActiveTunnel): ActiveTunnel? {
        val changed = synchronized(lock) {
            if (tunnels[tunnel.state.rule.id] !== tunnel) return null
            tunnel.state = change(tunnel.state)
            publish()
            tunnel.state
        }
        notifyActiveCount()
        return changed
    }

    /** Call with [lock] held. */
    private fun publish() {
        _activeTunnels.value = tunnels.values.map { it.state }
    }

    private fun notifyActiveCount() = synchronized(notifyLock) {
        val count = activeCount
        if (count != notifiedCount) {
            notifiedCount = count
            onActiveCountChanged(count)
        }
    }

    private class Tunnel(@Volatile var state: ActiveTunnel) {
        @Volatile var attempt: Job? = null
        @Volatile var lease: SshSessionLease? = null
        @Volatile var forward: OpenForward? = null

        val closed = CompletableDeferred<Unit>()

        val isAlive: Boolean
            get() = when (state.status) {
                TunnelStatus.STARTING -> true
                TunnelStatus.ACTIVE -> lease?.isConnected == true
                TunnelStatus.ERROR -> false
            }

        /** Network I/O. Only once [attempt] has ended. */
        @Synchronized
        fun release() {
            // Fails if the connection is gone, and the forward with it.
            runCatching { forward?.close() }
            forward = null
            lease?.close()
            lease = null
        }
    }

    private companion object {
        fun stopped(): Result<ActiveTunnel> = Result.failure(IOException("The tunnel was stopped"))

        fun describe(error: Exception): String =
            error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }
}
