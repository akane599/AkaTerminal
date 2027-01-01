package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.jcraft.jsch.ChannelShell
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

sealed interface SshTransportState {
    data object Connecting : SshTransportState
    data object Connected : SshTransportState

    /** @property isRetryable false if the user or the server refused the login: trying again only repeats that */
    data class Disconnected(val reason: String, val isRetryable: Boolean = true) : SshTransportState
}

internal data class TerminalSize(val columns: Int, val rows: Int)

/** How a shell ended, in [TerminalTransport.Listener.onClosed]'s terms. */
internal data class ShellExit(val code: Int, val reason: String)

/** A remote shell in a pty. Every call may do network I/O, so none belongs on the main thread. */
internal interface ShellChannel {
    /** Ends when the shell does, or on [close]. */
    val input: InputStream

    /** Only valid once connected. */
    val output: OutputStream

    /** True once the remote side has closed output, even while buffered bytes are still draining. */
    val isOutputEnded: Boolean get() = false

    fun connect(size: TerminalSize, timeoutMs: Int)

    fun resize(size: TerminalSize)

    /** Forces a remote redraw at [size] (e.g. SIGWINCH even when cols/rows haven't changed). */
    fun refresh(size: TerminalSize) = resize(size)

    /** Call after [input] has ended. */
    fun awaitExit(): ShellExit

    /** Idempotent, and safe while another thread uses the channel. */
    fun close()
}

/**
 * Runs an interactive shell on [profile]'s host as the backend of a terminal session.
 *
 * [onStateChanged] is called on a background thread. The connection is made by [start], once, and
 * the transport can't be restarted: reconnecting takes a new one.
 */
class SshShellTransport internal constructor(
    private val connector: SshConnector,
    profile: HostProfile,
    private val lookup: HostLookup,
    private val interaction: SshInteraction,
    private val options: SshConnectOptions,
    private val onStateChanged: ((SshTransportState) -> Unit)?,
    ioDispatcher: CoroutineDispatcher,
    private val openShell: (SshSessionLease) -> ShellChannel,
) : TerminalTransport {

    constructor(
        connector: SshConnector,
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
        onStateChanged: ((SshTransportState) -> Unit)? = null,
    ) : this(
        connector, profile, lookup, interaction, options, onStateChanged,
        ioDispatcher = Dispatchers.IO,
        openShell = { JschShellChannel(it) },
    )

    private val displayTitle: String = profile.displayTitle

    /** Retained only until [connect] completes, [close] runs, or [scrubCredentials] strips secrets. */
    @Volatile private var connectProfile: HostProfile? = profile

    /** For the main thread's short errands. The session itself runs on a thread of its own. */
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val isStarted = AtomicBoolean()
    private val isClosed = AtomicBoolean()
    private val isRemoteEnding = AtomicBoolean()
    private val isEndReported = AtomicBoolean()
    private val isFinished = AtomicBoolean()
    private val finishedLatch = CountDownLatch(1)

    /** Opens once input can be written, or never will be. */
    private val inputDecided = CountDownLatch(1)

    @Volatile private var connecting: Job? = null
    @Volatile private var lease: SshSessionLease? = null
    @Volatile private var channel: ShellChannel? = null

    /** The connected shell; null before that and after the end. */
    @Volatile private var shell: ShellChannel? = null

    @Volatile private var wantedSize = TerminalSize(80, 24)
    private val resizeLock = Any()
    private var appliedSize: TerminalSize? = null

    /** The connection broke, also while the end of the shell still has to be reported. */
    internal val isConnectionLost: Boolean get() = lease?.isConnected == false

    /** Strips plaintext secrets if this transport has not finished connecting yet. */
    internal fun scrubCredentials() {
        connectProfile = connectProfile?.withoutSecrets()
    }

    internal val hasPendingPasswordForTest: Boolean
        get() = connectProfile?.password != null

    internal fun awaitFinished(timeoutMs: Long): Boolean =
        finishedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

    override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) {
        if (!isStarted.compareAndSet(false, true)) return
        wantedSize = TerminalSize(columns, rows)
        thread(name = "SshShell[$displayTitle]", isDaemon = true) { run(listener) }
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        try {
            inputDecided.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted while connecting")
        }
        if (isClosed.get()) throw IOException("The connection is closed")
        // Read before the flag, which run() sets before it clears the shell.
        val current = shell
        if (isRemoteEnding.get()) {
            if (!isFinished.get()) return
            throw IOException("The connection is closed")
        }
        if (current == null) throw IOException("The connection is closed")
        try {
            current.output.write(data, offset, length)
            current.output.flush()
        } catch (e: IOException) {
            // While the remote shell is ending, drop trailing input instead of throwing so
            // TerminalSession.forwardInput does not race with listener.onClosed(exitCode).
            if (!isClosed.get() && (isRemoteEnding.get() || current.isOutputEnded) && !isFinished.get()) return
            throw e
        }
    }

    override fun resize(columns: Int, rows: Int) {
        wantedSize = TerminalSize(columns, rows)
        if (shell != null) scope.launch { applySize() }
    }

    override fun refreshSize(columns: Int, rows: Int) {
        wantedSize = TerminalSize(columns, rows)
        if (shell != null) scope.launch { forceRefreshSize() }
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        connectProfile = null
        inputDecided.countDown()
        connecting?.cancel()
        scope.launch { release() }
    }

    /** The whole life of the session. */
    private fun run(listener: TerminalTransport.Listener) {
        var isRetryable = true
        val exit = try {
            notifyState(SshTransportState.Connecting)
            val connected = connect()
            notifyState(SshTransportState.Connected)
            val buffer = ByteArray(READ_BUFFER_BYTES)
            try {
                while (true) {
                    val count = connected.input.read(buffer)
                    if (count < 0) break
                    if (count > 0) listener.onOutput(buffer, 0, count)
                }
            } finally {
                buffer.fill(0)
            }
            isRemoteEnding.set(true)
            connected.awaitExit()
        } catch (e: Exception) {
            isRetryable = !isLoginRefused(e)
            ShellExit(CONNECTION_ERROR, describe(e))
        }
        // Before a waiting write() wakes up: its failure would end the session ahead of the real reason.
        isRemoteEnding.set(true)
        shell = null
        inputDecided.countDown()
        release()

        val end = if (isClosed.get()) ShellExit(0, "Closed") else exit
        if (isEndReported.compareAndSet(false, true)) {
            try {
                notifyState(SshTransportState.Disconnected(end.reason, isRetryable))
                listener.onClosed(end.code, end.reason)
            } finally {
                isFinished.set(true)
                finishedLatch.countDown()
            }
        }
    }

    private fun connect(): ShellChannel {
        val target = connectProfile ?: throw IOException("The connection is closed")
        try {
            var connectOptions = options
            while (true) {
                runBlocking {
                    connecting = coroutineContext.job
                    throwIfClosed()
                    // Stored from inside: a cancellation at the last moment would drop a returned lease.
                    lease = connector.acquire(target, lookup, interaction, connectOptions)
                }
                val current = checkNotNull(lease)
                try {
                    return startShell(current, target)
                } catch (e: SshChannelRefusedException) {
                    if (!isRetryableIsolated(e, current)) throw e
                    release()
                    channel = null
                    lease = null
                    connectOptions = connectOptions.copy(isolated = true)
                }
            }
        } finally {
            connectProfile = null
        }
    }

    private fun startShell(lease: SshSessionLease, target: HostProfile): ShellChannel {
        val opened = openShell(lease)
        channel = opened
        // [close] either saw the channel, or is seen here.
        throwIfClosed()
        val size = wantedSize
        opened.connect(size, options.connectTimeoutMs)
        if (target.startupCommand.isNotBlank()) {
            val startupBytes = "${target.startupCommand}\n".encodeToByteArray()
            try {
                opened.output.write(startupBytes)
                opened.output.flush()
            } finally {
                startupBytes.fill(0)
            }
        }
        synchronized(resizeLock) { appliedSize = size }
        shell = opened
        inputDecided.countDown()
        // The size may have changed while connecting.
        applySize()
        return opened
    }

    /** Sends the latest size unless the remote end has it. Network I/O. */
    private fun applySize() {
        val current = shell ?: return
        synchronized(resizeLock) {
            val size = wantedSize
            if (size == appliedSize) return
            current.resize(size)
            appliedSize = size
        }
    }

    /** Sends a remote SIGWINCH refresh even when [wantedSize] matches [appliedSize]. Network I/O. */
    private fun forceRefreshSize() {
        val current = shell ?: return
        synchronized(resizeLock) {
            val size = wantedSize
            current.refresh(size)
            appliedSize = size
        }
    }

    private fun release() {
        channel?.close()
        lease?.close()
    }

    private fun throwIfClosed() {
        if (isClosed.get()) throw IOException("The connection is closed")
    }

    private fun notifyState(state: SshTransportState) {
        onStateChanged?.invoke(state)
    }

    private companion object {
        const val READ_BUFFER_BYTES = 8192
        const val CONNECTION_ERROR = -1

        /** JSch wraps network errors as "Session.connect: java.net.…: message". */
        fun describe(error: Exception): String = readableMessage((error.cause as? IOException) ?: error)
    }
}

private class JschShellChannel(private val lease: SshSessionLease) : ShellChannel {

    private val channel = lease.openChannel("shell") as? ChannelShell
        ?: throw IOException("Couldn't open a shell")
    private val pipe = BytePipe(PIPE_BYTES)

    override val input: InputStream get() = pipe.source
    override val output: OutputStream by lazy { channel.outputStream }
    override val isOutputEnded: Boolean get() = pipe.isClosed || channel.isEOF || channel.isClosed

    override fun connect(size: TerminalSize, timeoutMs: Int) {
        channel.setPty(true)
        channel.setPtyType(TERMINAL_TYPE, size.columns, size.rows, 0, 0)
        // Servers ignore variables they don't accept.
        channel.setEnv("LANG", "en_US.UTF-8")
        channel.setInputStream(null)
        channel.setOutputStream(pipe.sink)
        channel.connectOrRefused(timeoutMs)
    }

    /** The pixel width the server has, whoever sent it. */
    private var sentXPixel = 0

    override fun resize(size: TerminalSize) = send(size, xPixel = 0)

    // Toggling ws_xpixel (0 <-> 1) leaves ws_col/ws_row unchanged (zero reflow) while ensuring
    // Linux tty_do_resize sees a different winsize struct and sends a fresh SIGWINCH to tmux/TUIs.
    override fun refresh(size: TerminalSize) = send(size, xPixel = 1 - sentXPixel)

    private fun send(size: TerminalSize, xPixel: Int) {
        channel.setPtySize(size.columns, size.rows, xPixel, 0)
        sentXPixel = xPixel
    }

    override fun awaitExit(): ShellExit {
        // The exit status and the close follow the end of the output.
        waitUntil { channel.isClosed }
        val rawSignal = channel.exitSignal
        val signal = sanitizeExitSignal(rawSignal)
        return when {
            channel.exitStatus >= 0 -> ShellExit(channel.exitStatus, "Exited with status ${channel.exitStatus}")
            signal != null -> ShellExit(KILLED_BY_SIGNAL, "Killed by signal $signal")
            rawSignal != null -> ShellExit(KILLED_BY_SIGNAL, "Killed by signal")
            // JSch closes a dead session's channels just before it reports the session as gone.
            waitUntil { !lease.isConnected } -> ShellExit(-1, "The connection was lost")
            else -> ShellExit(0, "Closed by the server")
        }
    }

    override fun close() {
        // First, as JSch's reader may be blocked on a full pipe, and with it the whole session.
        pipe.close()
        channel.disconnect()
    }

    private inline fun waitUntil(condition: () -> Boolean): Boolean {
        repeat(EXIT_CHECKS) {
            if (condition()) return true
            Thread.sleep(EXIT_CHECK_MS)
        }
        return condition()
    }

    private companion object {
        const val TERMINAL_TYPE = "xterm-256color"
        const val PIPE_BYTES = 64 * 1024
        const val KILLED_BY_SIGNAL = 128
        const val EXIT_CHECKS = 50
        const val EXIT_CHECK_MS = 20L
    }
}

private const val MAX_EXIT_SIGNAL_CHARS = 32

/** Restricts server-supplied SSH exit-signal names to a bounded RFC 4254 ASCII token. */
internal fun sanitizeExitSignal(raw: String?): String? {
    if (raw.isNullOrEmpty()) return null
    val scanLimit = minOf(raw.length, MAX_EXIT_SIGNAL_CHARS * 4)
    val out = StringBuilder(minOf(raw.length, MAX_EXIT_SIGNAL_CHARS))
    for (index in 0 until scanLimit) {
        if (out.length >= MAX_EXIT_SIGNAL_CHARS) break
        val ch = raw[index]
        if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "_-@.") {
            out.append(ch)
        }
    }
    return out.toString().takeIf { it.isNotEmpty() }
}

/**
 * A bounded pipe between two threads. JSch's own (`Channel.getInputStream`) is a PipedInputStream,
 * which wakes up every second while it waits; an idle terminal should cost nothing.
 */
internal class BytePipe(capacity: Int) {
    private val lock = Object()
    private val buffer = ByteArray(capacity)
    private var start = 0
    private var size = 0
    private var closed = false

    val isClosed: Boolean get() = synchronized(lock) { closed }

    val sink: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) = put(b, off, len)

        override fun close() = this@BytePipe.close()
    }

    val source: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = take(b, off, len)

        override fun close() = this@BytePipe.close()
    }

    /** Ends the input: what is buffered can still be read, and further writes fail. */
    fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
    }

    private fun put(bytes: ByteArray, offset: Int, length: Int) {
        var from = offset
        val end = offset + length
        synchronized(lock) {
            while (from < end) {
                while (size == buffer.size && !closed) lock.wait()
                if (closed) throw IOException("The pipe is closed")
                val at = (start + size) % buffer.size
                val count = minOf(end - from, buffer.size - size, buffer.size - at)
                bytes.copyInto(buffer, at, from, from + count)
                size += count
                from += count
                lock.notifyAll()
            }
        }
    }

    private fun take(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        synchronized(lock) {
            while (size == 0 && !closed) lock.wait()
            if (size == 0) return -1
            val count = minOf(length, size, buffer.size - start)
            buffer.copyInto(into, offset, start, start + count)
            start = (start + count) % buffer.size
            size -= count
            lock.notifyAll()
            return count
        }
    }
}
