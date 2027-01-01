package com.ivarna.akassh.core.mosh

import android.os.SystemClock
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil

/** How much a Mosh session may transmit. */
enum class MoshPowerState {
    /** The user is looking: answers at once, and a heartbeat every 3 seconds. */
    FOREGROUND,

    /**
     * No timers and no packets, so the radio stays asleep. Nothing is acknowledged either: after 40
     * seconds without a word from us, mosh-server falls silent too. Until then usually only its first diff
     * is shown: the later ones start from the last acknowledged state again, which is no longer the shown one.
     */
    BACKGROUND_ECO,

    /**
     * Like [BACKGROUND_ECO], but with one packet a minute, which also keeps NAT mappings open. mosh-server
     * takes it as a sign of life and sends again for 40 seconds, which costs far more traffic than
     * [BACKGROUND_ECO]. As there, usually only the first diff after each packet is shown.
     */
    BACKGROUND_NAT_60S,

    /** Everything runs as in the foreground. */
    BACKGROUND_ALWAYS,
}

enum class MoshConnectionState {
    /** Nothing was heard from the server yet. */
    CONNECTING,
    CONNECTED,

    /** Back from the background or on a new network, and waiting for the server's first answer. */
    SYNCING,

    /** Final. */
    DISCONNECTED,
}

/**
 * @property lastHeardElapsedMs how long the server has been silent while it was expected to answer:
 *   time spent in a quiet background state doesn't count. Updated once a second from
 *   [SILENCE_NOTICE_MS] on, and 0 before that.
 * @property errorReason why the session ended, or the last failure to send while it goes on.
 */
data class MoshStatus(
    val state: MoshConnectionState = MoshConnectionState.CONNECTING,
    val lastHeardElapsedMs: Long = 0,
    val rttMs: Int? = null,
    val errorReason: String? = null,
) {
    /** Whether the user should be told: the server is silent, or the session is over. */
    val needsAttention: Boolean
        get() = state == MoshConnectionState.DISCONNECTED || lastHeardElapsedMs >= SILENCE_NOTICE_MS

    companion object {
        const val SILENCE_NOTICE_MS = 5_000L
    }
}

internal data class MoshTimings(
    val heartbeatMs: Long = 3_000,
    val natKeepAliveMs: Long = 60_000,
    val connectTimeoutMs: Long = 15_000,
    /** How long the server may keep sending diffs from a state we no longer have. */
    val staleBaseMs: Long = 2_000,
)

/**
 * A Mosh client: runs Mosh's State Synchronization Protocol over UDP as the backend of a terminal session.
 *
 * Both sides number the states of what they send and transmit diffs between them. Our state is the list
 * of all keystrokes and resizes. A packet always carries everything after the last state the server
 * acknowledged, so a lost one needs no special care.
 *
 * The server's state is its screen, and its diffs are escape sequences, which go straight to the
 * terminal. The terminal can't go back to an older screen as the original client can, so a diff is only
 * used if it starts from the screen that is shown, or repaints everything (see [isApplicable]).
 *
 * The transport can't be restarted: reconnecting takes a new one.
 */
class MoshSspTransport private constructor(
    resolveServer: suspend () -> MoshBootstrapResult,
    startupCommand: String,
    initialPowerState: MoshPowerState,
    private val timings: MoshTimings,
    private val clockMs: () -> Long,
    private var scrubPending: (() -> Unit)?,
    encodeStartupCommand: (String) -> ByteArray = String::encodeToByteArray,
) : TerminalTransport {

    internal constructor(
        resolveServer: suspend () -> MoshBootstrapResult,
        startupCommand: String,
        initialPowerState: MoshPowerState,
        timings: MoshTimings,
        clockMs: () -> Long = DEFAULT_CLOCK,
        encodeStartupCommand: (String) -> ByteArray = String::encodeToByteArray,
    ) : this(
        resolveServer = resolveServer,
        startupCommand = startupCommand,
        initialPowerState = initialPowerState,
        timings = timings,
        clockMs = clockMs,
        scrubPending = null,
        encodeStartupCommand = encodeStartupCommand,
    )

    private constructor(
        action: SshBootstrapAction,
        startupCommand: String,
        initialPowerState: MoshPowerState,
        clockMs: () -> Long,
    ) : this(
        resolveServer = action::resolve,
        startupCommand = startupCommand,
        initialPowerState = initialPowerState,
        timings = MoshTimings(),
        clockMs = clockMs,
        scrubPending = action::scrub,
    )

    /** Starts mosh-server on [profile]'s host over SSH, then connects to it. */
    constructor(
        connector: SshConnector,
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
        initialPowerState: MoshPowerState = MoshPowerState.FOREGROUND,
        clockMs: () -> Long = DEFAULT_CLOCK,
    ) : this(
        action = SshBootstrapAction(connector, profile, lookup, interaction, options),
        startupCommand = profile.startupCommand,
        initialPowerState = initialPowerState,
        clockMs = clockMs,
    )

    /** Connects to a mosh-server that already runs. */
    constructor(
        serverIp: String,
        udpPort: Int,
        keyBase64: String,
        initialPowerState: MoshPowerState = MoshPowerState.FOREGROUND,
        clockMs: () -> Long = DEFAULT_CLOCK,
    ) : this(
        resolveServer = { MoshBootstrapResult(serverIp, udpPort, keyBase64) },
        startupCommand = "",
        initialPowerState = initialPowerState,
        timings = MoshTimings(),
        clockMs = clockMs,
    )

    private class SshBootstrapAction(
        private val connector: SshConnector,
        @Volatile private var profile: HostProfile,
        private val lookup: HostLookup,
        private val interaction: SshInteraction,
        private val options: SshConnectOptions,
    ) {
        suspend fun resolve(): MoshBootstrapResult {
            val target = profile
            profile = target.withoutSecrets()
            return MoshBootstrapper.bootstrap(connector, target, lookup, interaction, options)
        }

        fun scrub() {
            profile = profile.withoutSecrets()
        }
    }

    /** A state of ours: the first [end] actions, counted from the start of the session. */
    private class SentState(val num: Long, val end: Long)

    private class End(val code: Int, val reason: String)

    private class Server(val address: InetSocketAddress, val crypto: MoshCrypto)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val status = MutableStateFlow(MoshStatus())
    val statusFlow: StateFlow<MoshStatus> = status.asStateFlow()

    /** Guards everything down to the next blank-line comment. Never held during I/O or callbacks. */
    private val lock = Object()
    private var serverResolver: (suspend () -> MoshBootstrapResult)? = resolveServer
    private var resolved: CompletableDeferred<MoshBootstrapResult>? = null
    private var isStarted = false
    private var isClosing = false
    private var isTornDown = false
    private var bootstrap: Job? = null
    private var power = initialPowerState
    private var size = UserAction.Resize(80, 24)

    /** What the server hasn't acknowledged: the actions from `sentStates.first().end` on. */
    private val actions = ArrayDeque<UserAction>()

    /** The size of all keystrokes in [actions]. */
    private var pendingKeyBytes = 0

    /** The state the server acknowledged, then the ones sent since. Never empty. */
    private val sentStates = ArrayDeque(listOf(SentState(0, 0)))
    private var lastSentAt = 0L
    private var isSyncRequested = false
    private var backgroundRetries = 0

    private var remoteNum = 0L
    private var ackAt: Long? = null
    private var unacknowledgedDiffs = 0
    private var staleBaseSince: Long? = null
    private var isRepaintRequested = false

    /** Where the queued narrowing ends, in the terms of [SentState.end]. */
    private var repaintEnd = 0L
    private var isGoodbyeAcknowledged = false
    private var end: End? = null
        set(value) {
            field = value
            // A writer in [awaitRoomForKeys] waits for this too.
            lock.notifyAll()
        }

    /** The listener has been told the [end], so that an exception from [write] can't get ahead of it. */
    private var isEndDelivered = false

    private var hasHeard = false
    private var lastHeardAt = 0L

    /** Since when the server is expected to answer: at least [lastHeardAt], or the return to the foreground. */
    private var expectingSince = 0L
    private var statusPublishedAt = 0L
    private var rttPublishedAt: Long? = null
    private var expectedSeq = 0L
    private var peerTimestamp = MoshPacket.NO_TIMESTAMP
    private var peerTimestampAt = 0L
    private var smoothedRtt: Double? = null
    private var rttVariation = 0.0
    private var isRebindNeeded = false
    private var receivedDatagrams = 0L
    private var transmittedPackets = 0L
    private val quiescenceBarriers = mutableListOf<CountDownLatch>()

    // Only used by the sender coroutine; [socket] is read by the receivers.
    private var fragmenter: Fragmenter? = Fragmenter()
    private val random = SecureRandom()
    private var nextSeq = 0L
    private var boundAt = 0L
    @Volatile private var socket: DatagramSocket? = null

    /** Held while a datagram is processed, output included. Never taken while holding [lock]. */
    private val receiveLock = Any()
    private val assembly = FragmentAssembly()
    private var isEndReported = false

    init {
        if (startupCommand.isNotBlank()) {
            val startupBytes = encodeStartupCommand("$startupCommand\n")
            try {
                enqueueKeys(startupBytes, 0, startupBytes.size)
            } finally {
                startupBytes.fill(0)
            }
        }
    }

    override fun start(columns: Int, rows: Int, listener: TerminalTransport.Listener) {
        synchronized(lock) {
            if (isStarted) return
            isStarted = true
            size = UserAction.Resize(columns, rows)
            // Ahead of early input, so that nothing runs at the wrong size.
            actions.addFirst(size)
        }
        scope.launch { run(listener) }
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        synchronized(lock) {
            awaitRoomForKeys()
            if (isClosing || isEndDelivered) throw IOException("The connection is closed")
            // Dropped: an exception would end the terminal session before the real reason gets there.
            if (end != null) return
            enqueueKeys(data, offset, length)
        }
        wake.trySend(Unit)
    }

    override fun resize(columns: Int, rows: Int) {
        synchronized(lock) {
            val wanted = UserAction.Resize(columns, rows)
            if (!isStarted || wanted == size) return
            size = wanted
            actions.addLast(wanted)
        }
        wake.trySend(Unit)
    }

    override fun refreshSize(columns: Int, rows: Int) {
        synchronized(lock) {
            if (!isStarted || isClosing || end != null) return
            val target = UserAction.Resize(columns, rows)
            size = target
            if (!isRepaintRequested) {
                isRepaintRequested = true
                // Narrowing by 1 column guarantees mosh-server clears/repaints the screen and sends
                // SIGWINCH to tmux/TUIs; onRepainted() immediately restores the real width.
                actions.addLast(target.copy(width = if (target.width > 1) target.width - 1 else 2))
                repaintEnd = ackedEnd() + actions.size
            }
            isSyncRequested = true
        }
        wake.trySend(Unit)
    }

    override fun close() {
        val pending = synchronized(lock) {
            if (isClosing) return
            isClosing = true
            lock.notifyAll()
            bootstrap?.cancel()
            bootstrap = null
            serverResolver = null
            scrubPending?.invoke()
            scrubPending = null
            if (!isStarted) {
                clearPendingActions()
                releaseQuiescenceBarriersLocked()
            }
            resolved.also { resolved = null }
        }
        pending?.cancel()
        wake.trySend(Unit)
    }

    /** Strips plaintext bootstrap secrets and unstarted queued commands (e.g. on vault lock). */
    internal fun scrubCredentials() {
        synchronized(lock) {
            scrubPending?.invoke()
            if (!isStarted) clearPendingActions()
        }
    }

    /** Returning to [MoshPowerState.FOREGROUND] synchronizes at once. Any thread. */
    fun setPowerState(state: MoshPowerState) {
        synchronized(lock) {
            val previous = power
            if (state == previous) return
            power = state
            backgroundRetries = 0
            if (state.isQuiet) {
                isSyncRequested = false
                // A last word while the radio is still on: without it the server would repeat itself for 10 s.
                if (!previous.isQuiet && ackAt != null) {
                    ackAt = now()
                } else {
                    peerTimestamp = MoshPacket.NO_TIMESTAMP
                }
            } else if (previous.isQuiet || state == MoshPowerState.FOREGROUND) {
                requestSync()
            }
        }
        wake.trySend(Unit)
    }

    /**
     * Call when the default network changes. The session moves to a fresh local port, which is all it
     * takes for the server to follow: at once, or with the next packet if the power state is a quiet one.
     */
    fun onNetworkChanged() {
        synchronized(lock) {
            isRebindNeeded = true
            if (!power.isQuiet) requestSync()
        }
        wake.trySend(Unit)
    }

    /** Asks the server for its latest screen now. Does nothing in a quiet power state. */
    fun syncNow() {
        synchronized(lock) {
            if (power.isQuiet) return
            requestSync()
        }
        wake.trySend(Unit)
    }

    /** Wakes the sender loop after a test advances its injected [clockMs]. */
    internal fun wakeForClock() {
        wake.trySend(Unit)
    }

    /** Number of UDP datagrams that finished [onDatagram] processing; for deterministic tests. */
    internal val receivedDatagramCountForTest: Long
        get() = synchronized(lock) { receivedDatagrams }

    /** Number of SSP instructions sent by [transmit]; for deterministic tests. */
    internal val transmittedPacketCountForTest: Long
        get() = synchronized(lock) { transmittedPackets }

    internal val powerStateForTest: MoshPowerState get() = synchronized(lock) { power }

    /** Whether [run] has completed teardown; for deterministic tests. */
    internal val isTornDownForTest: Boolean
        get() = synchronized(lock) { isTornDown }

    /**
     * Wakes the [exchange] loop and waits until it evaluates the latest state and reaches an idle
     * wait with nothing due to transmit, or until the session ends.
     */
    internal fun awaitLoopQuiescent(timeoutMs: Long = 5_000L): Boolean {
        val barrier = synchronized(lock) {
            if (isTornDown || isClosing || end != null) return true
            CountDownLatch(1).also { quiescenceBarriers += it }
        }
        wake.trySend(Unit)
        return barrier.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun now(): Long = clockMs()

    private val MoshPowerState.isQuiet: Boolean
        get() = this == MoshPowerState.BACKGROUND_ECO || this == MoshPowerState.BACKGROUND_NAT_60S

    // region Holding [lock]

    private fun requestSync() {
        if (!isStarted) return
        val now = now()
        isSyncRequested = true
        // A mapping that was silent for this long may be gone from the NATs on the way.
        if (now - lastHeardAt > PORT_HOP_MS) isRebindNeeded = true
        val heldMs = now - peerTimestampAt
        if (heldMs < 0 || heldMs >= MAX_TIMESTAMP_AGE_MS) {
            peerTimestamp = MoshPacket.NO_TIMESTAMP
        }
        expectingSince = now
        staleBaseSince = null
        // The server acknowledges only actions quickly, and setting the size again changes nothing.
        if (actions.isEmpty()) actions.addLast(size)
        if (hasHeard && end == null) publishStatus(now, MoshConnectionState.SYNCING)
    }

    /**
     * Blocks while too much input is unacknowledged. That holds up the session's writer thread, and with
     * it the limit of the session's own input queue takes effect.
     */
    private fun awaitRoomForKeys() {
        try {
            while (pendingKeyBytes >= MAX_PENDING_KEY_BYTES && !isClosing && end == null) lock.wait()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted while the connection is stalled")
        }
    }

    private fun enqueueKeys(keys: ByteArray, offset: Int = 0, length: Int = keys.size) {
        if (offset < 0 || length < 0 || offset > keys.size - length) {
            throw IndexOutOfBoundsException("offset=$offset, length=$length, size=${keys.size}")
        }
        var from = offset
        val limit = offset + length
        while (from < limit) {
            val to = minOf(from + MAX_KEYSTROKE_BYTES, limit)
            val chunkLen = to - from
            val previous = actions.lastOrNull()
            val isUnsent = ackedEnd() + actions.size > sentStates.last().end
            if (isUnsent && previous is UserAction.Keystroke && previous.keys.size + chunkLen <= MAX_KEYSTROKE_BYTES) {
                val merged = ByteArray(previous.keys.size + chunkLen)
                previous.keys.copyInto(merged, 0)
                keys.copyInto(merged, previous.keys.size, from, to)
                previous.keys.fill(0)
                actions[actions.lastIndex] = UserAction.Keystroke(merged)
            } else {
                actions.addLast(UserAction.Keystroke(keys.copyOfRange(from, to)))
            }
            pendingKeyBytes += chunkLen
            from = to
        }
    }

    private fun ackedEnd(): Long = sentStates.first().end

    /**
     * How far the next state may go. A diff has to arrive whole, so a large paste goes out in
     * portions, each after the previous one is acknowledged.
     */
    private fun windowEnd(): Long {
        var bytes = 0
        var count = 0
        for (action in actions) {
            bytes += (action as? UserAction.Keystroke)?.keys?.size ?: RESIZE_BYTES
            if (bytes > MAX_DIFF_BYTES && count > 0) break
            count++
        }
        return maxOf(ackedEnd() + count, sentStates.last().end)
    }

    /** When to send next; null if nothing is due until something happens. */
    private fun nextSendAt(now: Long): Long? {
        if (isSyncRequested) return now
        val sentEnd = sentStates.last().end
        val candidates = mutableListOf<Long>()
        ackAt?.let { candidates += it }
        if (windowEnd() > sentEnd) {
            candidates += lastSentAt + sendInterval()
        } else if (sentEnd > ackedEnd()) {
            val retryAt = lastSentAt + retryTimeout() + ACK_DELAY_MS
            val mayRetry = if (power.isQuiet) {
                backgroundRetries < MAX_BACKGROUND_RETRIES
            } else {
                retryAt - expectingSince < ACTIVE_RETRY_MS
            }
            if (mayRetry) candidates += retryAt
        }
        when (power) {
            MoshPowerState.FOREGROUND, MoshPowerState.BACKGROUND_ALWAYS -> candidates += lastSentAt + timings.heartbeatMs
            MoshPowerState.BACKGROUND_NAT_60S -> candidates += lastSentAt + timings.natKeepAliveMs
            MoshPowerState.BACKGROUND_ECO -> Unit
        }
        return candidates.minOrNull()
    }

    /** When the status needs an update, or the connection attempt is to be given up. */
    private fun nextHousekeepingAt(): Long? {
        if (power.isQuiet) return null
        if (!hasHeard) return expectingSince + timings.connectTimeoutMs
        if (power != MoshPowerState.FOREGROUND) return null
        return maxOf(expectingSince + MoshStatus.SILENCE_NOTICE_MS, statusPublishedAt + STATUS_INTERVAL_MS)
    }

    private fun sendInterval(): Long =
        ceil((smoothedRtt ?: INITIAL_RTT_MS) / 2).toLong().coerceIn(MIN_SEND_INTERVAL_MS, MAX_SEND_INTERVAL_MS)

    private fun retryTimeout(): Long {
        val rtt = smoothedRtt ?: return MAX_RETRY_TIMEOUT_MS
        return ceil(rtt + 4 * rttVariation).toLong().coerceIn(MIN_RETRY_TIMEOUT_MS, MAX_RETRY_TIMEOUT_MS)
    }

    /** Moves on to a new state, even if it only repeats actions: the server answers new states only. */
    private fun nextInstruction(now: Long): TransportInstruction {
        val end = windowEnd()
        val previous = sentStates.last()
        if (end > previous.end) backgroundRetries = 0 else backgroundRetries++
        val state = SentState(previous.num + 1, end)
        sentStates.addLast(state)
        // Not the oldest, which diffs start from, nor a recent one, whose acknowledgement may be on its way.
        if (sentStates.size > MAX_SENT_STATES) sentStates.removeAt(sentStates.size / 2)
        isSyncRequested = false
        return instruction(now, state.num, end)
    }

    private fun instruction(now: Long, newNum: Long, end: Long): TransportInstruction {
        lastSentAt = now
        ackAt = null
        unacknowledgedDiffs = 0
        val acked = sentStates.first()
        val pending = actions.take((end - acked.end).toInt())
        return TransportInstruction(
            oldNum = acked.num,
            newNum = newNum,
            ackNum = remoteNum,
            throwawayNum = acked.num,
            diff = if (pending.isEmpty()) null else MoshProtobuf.encodeUserMessage(pending),
            // Hides the length of what was typed, which encryption doesn't.
            chaff = ByteArray(random.nextInt(MAX_CHAFF_BYTES + 1)).also(random::nextBytes),
        )
    }

    private fun onHeard(packet: MoshPacket, now: Long) {
        // An old or replayed packet says nothing about the connection as it is now.
        if (packet.seq < expectedSeq) return
        expectedSeq = packet.seq + 1
        if (packet.timestamp != MoshPacket.NO_TIMESTAMP) {
            peerTimestamp = packet.timestamp
            peerTimestampAt = now
        }
        if (packet.timestampReply != MoshPacket.NO_TIMESTAMP) {
            val rtt = ((timestamp16(now) - packet.timestampReply) and 0xFFFF).toDouble()
            if (rtt < MAX_PLAUSIBLE_RTT_MS) addRtt(rtt)
        }
        hasHeard = true
        lastHeardAt = now
        expectingSince = now
        if (end == null) publishStatus(now, MoshConnectionState.CONNECTED)
    }

    private fun addRtt(rtt: Double) {
        val smoothed = smoothedRtt
        if (smoothed == null) {
            smoothedRtt = rtt
            rttVariation = rtt / 2
        } else {
            rttVariation = 0.75 * rttVariation + 0.25 * abs(smoothed - rtt)
            smoothedRtt = 0.875 * smoothed + 0.125 * rtt
        }
    }

    private fun onAcknowledged(num: Long) {
        if (isTornDown) return
        if (num == FINAL_STATE) {
            if (isClosing) isGoodbyeAcknowledged = true
            return
        }
        val index = sentStates.indexOfFirst { it.num == num }
        if (index <= 0) return
        var drop = (sentStates[index].end - ackedEnd()).toInt()
        while (drop > 0 && actions.isNotEmpty()) {
            val removed = actions.removeFirst()
            if (removed is UserAction.Keystroke) {
                removed.keys.fill(0)
                pendingKeyBytes -= removed.keys.size
            }
            drop--
        }
        lock.notifyAll()
        repeat(index) { sentStates.removeFirst() }
        backgroundRetries = 0
        // The server may have merged the narrowing with other resizes: then no diff shows it.
        if (isRepaintRequested && ackedEnd() >= repaintEnd) onRepainted()
    }

    private fun clearPendingActions() {
        for (action in actions) {
            if (action is UserAction.Keystroke) action.keys.fill(0)
        }
        actions.clear()
        pendingKeyBytes = 0
        lock.notifyAll()
        val base = sentStates.first()
        sentStates.clear()
        sentStates.addLast(base)
    }

    private fun scheduleAck(now: Long) {
        if (power.isQuiet) return
        // The server remembers 32 states, so don't let it get that far ahead.
        val at = if (unacknowledgedDiffs >= MAX_UNACKNOWLEDGED_DIFFS) now else now + ACK_DELAY_MS
        ackAt = minOf(ackAt ?: at, at)
    }

    /**
     * Tells the server our current [remoteNum] right away (rate-limited by [sendInterval]) when an
     * out-of-sequence diff reveals packet loss, instead of waiting up to [MoshTimings.heartbeatMs]
     * while a fast AI CLI / tmux stream overflows the server's 32-state history.
     */
    private fun scheduleGapAck(now: Long) {
        if (power.isQuiet) return
        val at = maxOf(now, lastSentAt + sendInterval())
        ackAt = minOf(ackAt ?: at, at)
    }

    /**
     * [remoteNum] is newer than the state the server's diff starts from. Normally our next
     * acknowledgement fixes that. But if the server has already forgotten the state that is shown, it
     * can't: then only a repaint helps, which a change of size brings about. [onRepainted] undoes it.
     */
    private fun onStaleBase(now: Long) {
        scheduleGapAck(now)
        if (power.isQuiet || isRepaintRequested) return
        val since = staleBaseSince ?: now.also { staleBaseSince = it }
        if (now - since < maxOf(timings.staleBaseMs, 2 * retryTimeout())) return
        isRepaintRequested = true
        // Narrower rather than wider: that fits the terminal.
        actions.addLast(size.copy(width = if (size.width > 1) size.width - 1 else 2))
        repaintEnd = ackedEnd() + actions.size
    }

    private fun onRepainted() {
        if (!isRepaintRequested) return
        isRepaintRequested = false
        actions.addLast(size)
    }

    private fun publishStatus(now: Long, state: MoshConnectionState, error: String? = null) {
        statusPublishedAt = now
        val silence = now - expectingSince
        val lastHeardElapsedMs = if (silence >= MoshStatus.SILENCE_NOTICE_MS) silence else 0L
        val current = status.value
        val candidateRtt = smoothedRtt?.toInt()
        val nonRttChanged = state != current.state ||
            lastHeardElapsedMs != current.lastHeardElapsedMs ||
            error != current.errorReason
        val lastRttAt = rttPublishedAt
        val shouldPublishRtt = candidateRtt != null && (
            current.rttMs == null ||
                (
                    abs(candidateRtt - current.rttMs) >= RTT_PUBLISH_DELTA_MS &&
                        (lastRttAt == null || now - lastRttAt >= RTT_PUBLISH_INTERVAL_MS)
                )
            )
        val rttToPublish = when {
            shouldPublishRtt -> {
                rttPublishedAt = now
                candidateRtt
            }
            nonRttChanged && candidateRtt != null -> {
                if (candidateRtt != current.rttMs) rttPublishedAt = now
                candidateRtt
            }
            else -> current.rttMs
        }
        val next = MoshStatus(
            state = state,
            lastHeardElapsedMs = lastHeardElapsedMs,
            rttMs = rttToPublish,
            errorReason = error,
        )
        if (next != current) status.value = next
    }

    private fun releaseQuiescenceBarriersLocked() {
        if (quiescenceBarriers.isEmpty()) return
        val pending = quiescenceBarriers.toList()
        quiescenceBarriers.clear()
        for (barrier in pending) barrier.countDown()
    }

    // endregion

    /** The whole life of the session. */
    private suspend fun run(listener: TerminalTransport.Listener) {
        var server: Server? = null
        val result = try {
            server = connect(listener)
            exchange(server, listener)
        } catch (e: Exception) {
            val raw = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val safe = sanitizeMoshMessage(raw).ifEmpty { e.javaClass.simpleName }
            End(CONNECTION_ERROR, safe)
        }
        val (isClosedByUser, ended) = synchronized(lock) {
            val ended = if (isClosing) End(0, "Closed") else result
            end = ended
            isClosing to ended
        }
        // On its own, as it waits for output in progress, which the goodbye shouldn't.
        scope.launch { reportEnd(ended, listener) }
        try {
            if (isClosedByUser && server != null) sayGoodbye(server, listener)
        } finally {
            socket?.close()
            fragmenter = null
            synchronized(lock) {
                isTornDown = true
                serverResolver = null
                scrubPending?.invoke()
                scrubPending = null
                resolved = null
                bootstrap = null
                clearPendingActions()
                releaseQuiescenceBarriersLocked()
            }
        }
    }

    private suspend fun connect(listener: TerminalTransport.Listener): Server {
        val pending = synchronized(lock) {
            if (isClosing) throw IOException("The connection is closed")
            val resolver = serverResolver ?: throw IOException("The connection is closed")
            serverResolver = null
            scrubPending = null
            val deferred = CompletableDeferred<MoshBootstrapResult>()
            resolved = deferred
            bootstrap = scope.launch {
                try {
                    deferred.complete(resolver())
                } catch (e: Exception) {
                    deferred.completeExceptionally(e)
                }
            }
            deferred
        }
        val target = try {
            pending.await()
        } finally {
            synchronized(lock) {
                if (resolved === pending) resolved = null
                bootstrap = null
            }
        }
        val keyBytes = MoshCrypto.parseBase64Key(target.keyBase64)
        val crypto = try {
            MoshCrypto(keyBytes)
        } finally {
            keyBytes.fill(0)
        }
        val server = Server(
            InetSocketAddress(InetAddress.getByName(target.serverIp), target.udpPort),
            crypto,
        )
        // mosh-server expects application cursor keys, and translates them for programs that don't.
        output(APPLICATION_CURSOR_KEYS, listener)
        synchronized(lock) {
            val now = now()
            lastHeardAt = now
            expectingSince = now
            lastSentAt = now - MAX_SEND_INTERVAL_MS
        }
        return server
    }

    /** Sends whatever is due until the session ends. */
    private suspend fun exchange(server: Server, listener: TerminalTransport.Listener): End {
        while (true) {
            var instruction: TransportInstruction? = null
            var waitMs: Long? = null
            synchronized(lock) {
                val now = now()
                if (isClosing) {
                    releaseQuiescenceBarriersLocked()
                    return End(0, "Closed")
                }
                end?.let { ended ->
                    // The server waits for the acknowledgement of its last state before it exits.
                    if (remoteNum != FINAL_STATE) {
                        releaseQuiescenceBarriersLocked()
                        return ended
                    }
                    instruction = nextInstruction(now)
                    return@synchronized
                }
                val housekeepingAt = nextHousekeepingAt()
                if (housekeepingAt != null && housekeepingAt <= now) {
                    if (!hasHeard) {
                        releaseQuiescenceBarriersLocked()
                        return End(CONNECTION_ERROR, describeNoAnswer(server))
                    }
                    publishStatus(now, status.value.state, status.value.errorReason)
                }
                val sendAt = nextSendAt(now)
                if (sendAt != null && sendAt <= now) {
                    instruction = nextInstruction(now)
                } else {
                    waitMs = listOfNotNull(sendAt, nextHousekeepingAt()).minOrNull()?.let { maxOf(it - now, 1) }
                    releaseQuiescenceBarriersLocked()
                }
            }
            val next = instruction
            val timeout = waitMs
            when {
                next != null -> {
                    transmit(server, next, listener)
                    synchronized(lock) { if (next.ackNum == FINAL_STATE) end?.let { return it } }
                }
                timeout == null -> wake.receive()
                else -> withTimeoutOrNull(timeout) { wake.receive() }
            }
        }
    }

    /** Tells the server to end the session: without it, it would wait for us forever. */
    private suspend fun sayGoodbye(server: Server, listener: TerminalTransport.Listener) {
        repeat(GOODBYE_TRIES) {
            var retryMs = 0L
            val goodbye = synchronized(lock) {
                if (isGoodbyeAcknowledged || remoteNum == FINAL_STATE && it > 0) return
                retryMs = retryTimeout() + ACK_DELAY_MS
                instruction(now(), FINAL_STATE, windowEnd())
            }
            transmit(server, goodbye, listener)
            withTimeoutOrNull(retryMs) {
                while (synchronized(lock) { !isGoodbyeAcknowledged && remoteNum != FINAL_STATE }) wake.receive()
            }
        }
    }

    private fun transmit(server: Server, instruction: TransportInstruction, listener: TerminalTransport.Listener) {
        val activeFragmenter = fragmenter ?: return
        try {
            val target = currentSocket(server, listener)
            for (fragment in activeFragmenter.fragment(instruction)) {
                val encoded = fragment.encode()
                val datagram = try {
                    server.crypto.encrypt(packet(encoded))
                } finally {
                    encoded.fill(0)
                    fragment.contents.fill(0)
                }
                target.send(DatagramPacket(datagram, datagram.size, server.address))
            }
            synchronized(lock) { transmittedPackets++ }
        } catch (e: IOException) {
            // No network, most likely. The timers go on, and the next packet carries the same actions.
            synchronized(lock) {
                isRebindNeeded = true
                if (end == null) {
                    val raw = e.message ?: e.javaClass.simpleName
                    publishStatus(
                        now(),
                        status.value.state,
                        sanitizeMoshMessage(raw).ifEmpty { e.javaClass.simpleName },
                    )
                }
            }
        }
    }

    private fun packet(payload: ByteArray): MoshPacket = synchronized(lock) {
        val now = now()
        val heldMs = now - peerTimestampAt
        val reply = if (peerTimestamp != MoshPacket.NO_TIMESTAMP && heldMs in 0 until MAX_TIMESTAMP_AGE_MS) {
            (peerTimestamp + heldMs.toInt()) and 0xFFFF
        } else {
            MoshPacket.NO_TIMESTAMP
        }
        peerTimestamp = MoshPacket.NO_TIMESTAMP
        MoshPacket(nextSeq++, Direction.TO_SERVER, timestamp16(now), reply, payload)
    }

    /** The socket to send from: a new one, on another port, if the old one may no longer work. */
    private fun currentSocket(server: Server, listener: TerminalTransport.Listener): DatagramSocket {
        val current = socket
        synchronized(lock) {
            val now = now()
            val isSilent = !power.isQuiet && now - expectingSince > PORT_HOP_MS && now - boundAt > PORT_HOP_MS
            if (current != null && !isRebindNeeded && !isSilent) return current
            isRebindNeeded = false
            boundAt = now
        }
        // Not connected to the server's address: that would turn stray ICMP errors into exceptions.
        val fresh = DatagramSocket()
        socket = fresh
        current?.close()
        scope.launch { receive(fresh, server, listener) }
        return fresh
    }

    private fun receive(from: DatagramSocket, server: Server, listener: TerminalTransport.Listener) {
        val datagram = DatagramPacket(ByteArray(RECEIVE_BUFFER_BYTES), RECEIVE_BUFFER_BYTES)
        while (true) {
            try {
                datagram.length = RECEIVE_BUFFER_BYTES
                from.receive(datagram)
            } catch (_: IOException) {
                // Closed, or broken: then the next packet to send opens another one.
                synchronized(lock) { if (socket === from) isRebindNeeded = true }
                return
            }
            synchronized(receiveLock) { onDatagram(datagram, server, listener) }
        }
    }

    /** Holding [receiveLock]. */
    private fun onDatagram(datagram: DatagramPacket, server: Server, listener: TerminalTransport.Listener) {
        if (synchronized(lock) { isTornDown }) return
        val packet = try {
            server.crypto.decrypt(datagram.data, datagram.length)
        } catch (_: MoshCryptoException) {
            synchronized(lock) { receivedDatagrams++ }
            return
        }
        // Our own packet, sent back to us.
        if (packet.direction != Direction.TO_CLIENT) {
            synchronized(lock) { receivedDatagrams++ }
            return
        }
        synchronized(lock) {
            if (isTornDown) return
            onHeard(packet, now())
        }
        val instruction = try {
            assembly.add(packet.payload)
        } finally {
            packet.payload.fill(0)
        }
        instruction?.let { onInstruction(it, listener) }
        synchronized(lock) { receivedDatagrams++ }
        wake.trySend(Unit)
    }

    private fun onInstruction(instruction: TransportInstruction, listener: TerminalTransport.Listener) {
        if (synchronized(lock) { isTornDown }) return
        if (instruction.protocolVersion != TransportInstruction.MOSH_PROTOCOL_VERSION) {
            synchronized(lock) {
                if (isTornDown) return
                end = end ?: End(CONNECTION_ERROR, "The server speaks another version of the Mosh protocol")
            }
            return
        }
        val diff = instruction.diff ?: EMPTY
        val screen = try {
            MoshProtobuf.decodeHostMessage(diff)
        } catch (_: MoshProtocolException) {
            return
        }
        val isFinal = instruction.newNum == FINAL_STATE
        val isApplicable = synchronized(lock) {
            if (isTornDown) return
            val now = now()
            onAcknowledged(instruction.ackNum)
            if (java.lang.Long.compareUnsigned(instruction.newNum, remoteNum) <= 0) {
                // The server repeats itself: it doesn't know that we have this.
                if (diff.isNotEmpty() && remoteNum != FINAL_STATE) scheduleAck(now)
                return
            }
            isApplicable(instruction, screen).also {
                if (!it && !isFinal) {
                    if (java.lang.Long.compareUnsigned(instruction.oldNum, remoteNum) < 0) {
                        onStaleBase(now)
                    } else {
                        // A packet was lost on the way (oldNum > remoteNum): tell the server our
                        // current remoteNum quickly so it resends a diff from remoteNum.
                        scheduleGapAck(now)
                    }
                    return
                }
            }
        }

        if (isApplicable) {
            val includeBlank = instruction.oldNum == 0L && diff.isNotEmpty()
            val hostBytes = screen.sumOf { if (it is HostAction.HostBytes) it.bytes.size else 0 }
            val totalBytes = hostBytes + if (includeBlank) BLANK_SCREEN.size else 0
            if (totalBytes > 0) {
                val frame = ByteArray(totalBytes)
                var pos = 0
                if (includeBlank) {
                    BLANK_SCREEN.copyInto(frame, pos)
                    pos += BLANK_SCREEN.size
                }
                for (action in screen) {
                    if (action is HostAction.HostBytes) {
                        action.bytes.copyInto(frame, pos)
                        pos += action.bytes.size
                    }
                }
                val isFromOlderState = java.lang.Long.compareUnsigned(instruction.oldNum, remoteNum) < 0
                outputFrame(if (isFromOlderState) withoutReplay(frame, totalBytes - hostBytes) else frame, listener)
            }
        }

        synchronized(lock) {
            if (isTornDown) return
            remoteNum = instruction.newNum
            staleBaseSince = null
            if (isFinal) {
                end = end ?: End(0, "The remote session ended")
                return
            }
            if (diff.isNotEmpty()) {
                unacknowledgedDiffs++
                scheduleAck(now())
            }
            if (screen.any { it is HostAction.Resize }) onRepainted()
        }
    }

    /**
     * Whether the diff leads from the shown screen to its new state. It does if it starts there, and
     * also if it starts from the blank screen of state 0, which can be restored, or changes the size,
     * for which the server clears the screen and draws all of it.
     */
    private fun isApplicable(instruction: TransportInstruction, screen: List<HostAction>): Boolean =
        instruction.oldNum == remoteNum || instruction.oldNum == 0L || screen.any { it is HostAction.Resize }

    /**
     * The [frame] of a diff that starts from an older state than the shown one, without the bell and the
     * clipboard: mosh-server sends them ahead of its reset if they changed since that older state, so they
     * may have been output already. New ones look the same and are lost too, which is better than replacing
     * what the user has copied since. Title and reverse video are only sent if they differ from the older
     * state, so the ones here have to stay, and reverse video is off unless the server turns it on.
     *
     * Without a reset in the server's bytes, which begin at [start], the frame stays as it is.
     */
    private fun withoutReplay(frame: ByteArray, start: Int): ByteArray {
        val kept = ByteArrayOutputStream(frame.size + NORMAL_VIDEO.size)
        kept.write(frame, 0, start)
        kept.write(NORMAL_VIDEO, 0, NORMAL_VIDEO.size)
        var pos = start
        while (pos < frame.size) {
            if (frame.hasAt(pos, RESET)) {
                kept.write(frame, pos, frame.size - pos)
                return kept.toByteArray()
            }
            val next = if (frame.hasAt(pos, OSC)) oscEnd(frame, pos) else pos + 1
            if (frame[pos] != BEL && !frame.hasAt(pos, OSC_CLIPBOARD)) kept.write(frame, pos, next - pos)
            pos = next
        }
        return frame
    }

    /** Where the OSC string at [start] ends, by the terminal's rules: after a BEL or `ESC \`. */
    private fun oscEnd(frame: ByteArray, start: Int): Int {
        for (pos in start + OSC.size until frame.size) {
            if (frame[pos] == BEL) return pos + 1
            if (frame.hasAt(pos, STRING_TERMINATOR)) return pos + STRING_TERMINATOR.size
        }
        return frame.size
    }

    private fun ByteArray.hasAt(pos: Int, sequence: ByteArray): Boolean =
        size - pos >= sequence.size && sequence.indices.all { this[pos + it] == sequence[it] }

    /** Blocks while the terminal is behind, and with it the receiving: what gets lost is sent again. */
    private fun output(bytes: ByteArray, listener: TerminalTransport.Listener) = synchronized(receiveLock) {
        if (!isEndReported && bytes.isNotEmpty()) listener.onOutput(bytes, 0, bytes.size)
    }

    /** Delivers a whole Mosh screen diff atomically so the session can bracket it with DECSET 2026. */
    private fun outputFrame(bytes: ByteArray, listener: TerminalTransport.Listener) = synchronized(receiveLock) {
        if (!isEndReported && bytes.isNotEmpty()) listener.onFrameOutput(bytes, 0, bytes.size)
    }

    private fun reportEnd(ended: End, listener: TerminalTransport.Listener) {
        val safeReason = sanitizeMoshMessage(ended.reason)
        synchronized(receiveLock) { isEndReported = true }
        synchronized(lock) { publishStatus(now(), MoshConnectionState.DISCONNECTED, safeReason) }
        try {
            listener.onClosed(ended.code, safeReason)
        } finally {
            synchronized(lock) { isEndDelivered = true }
        }
    }

    private fun describeNoAnswer(server: Server) =
        "No answer from mosh-server on UDP port ${server.address.port}. Check that the host's firewall allows it."

    private companion object {
        /** The state number that ends a session; the largest one, as they are unsigned. */
        const val FINAL_STATE = -1L
        const val CONNECTION_ERROR = -1

        // Mosh's own timing.
        const val MIN_SEND_INTERVAL_MS = 20L
        const val MAX_SEND_INTERVAL_MS = 250L
        const val ACK_DELAY_MS = 100L
        const val MIN_RETRY_TIMEOUT_MS = 50L
        const val MAX_RETRY_TIMEOUT_MS = 1_000L
        const val ACTIVE_RETRY_MS = 10_000L
        const val PORT_HOP_MS = 10_000L
        const val MAX_TIMESTAMP_AGE_MS = 1_000L
        const val MAX_PLAUSIBLE_RTT_MS = 5_000
        const val INITIAL_RTT_MS = 1_000.0
        const val MAX_SENT_STATES = 32
        const val MAX_CHAFF_BYTES = 16
        const val RECEIVE_BUFFER_BYTES = 2048

        const val MAX_UNACKNOWLEDGED_DIFFS = 8
        const val MAX_BACKGROUND_RETRIES = 3
        const val GOODBYE_TRIES = 5
        const val STATUS_INTERVAL_MS = 1_000L
        const val RTT_PUBLISH_INTERVAL_MS = 1_000L
        const val RTT_PUBLISH_DELTA_MS = 5
        const val MAX_KEYSTROKE_BYTES = 1024
        const val MAX_DIFF_BYTES = 16 * 1024

        /** Far more than anyone types during an outage. */
        const val MAX_PENDING_KEY_BYTES = 1024 * 1024
        const val RESIZE_BYTES = 8

        val EMPTY = ByteArray(0)
        val APPLICATION_CURSOR_KEYS = "\u001b[?1h".encodeToByteArray()

        const val BEL: Byte = 7
        val OSC = "\u001b]".encodeToByteArray()
        val OSC_CLIPBOARD = "\u001b]52;".encodeToByteArray()
        val STRING_TERMINATOR = "\u001b\\".encodeToByteArray()
        val NORMAL_VIDEO = "\u001b[?5l".encodeToByteArray()

        /** With what mosh-server begins to draw the whole screen. */
        val RESET = "\u001b[r\u001b[0m\u001b[H\u001b[2J".encodeToByteArray()

        /** A blank screen in the modes that state 0 stands for. */
        val BLANK_SCREEN = (
            "\u001b[?5l\u001b[?25h\u001b[?1000l\u001b[?1002l\u001b[?1003l\u001b[?1004l" +
                "\u001b[?1005l\u001b[?1006l\u001b[?1007l\u001b[?1015l\u001b[?2004l" +
                "\u001b[r\u001b[0m\u001b[H\u001b[2J"
            ).encodeToByteArray()

        private val DEFAULT_CLOCK: () -> Long = resolveDefaultMoshClock()

        fun timestamp16(now: Long): Int = (now and 0xFFFF).toInt().let { if (it == MoshPacket.NO_TIMESTAMP) 0 else it }
    }
}

/**
 * Uses [SystemClock.elapsedRealtime] (`CLOCK_BOOTTIME`, advances during Android deep sleep)
 * on device, falling back to [System.nanoTime] under JVM unit tests where stubs return 0.
 */
internal fun resolveDefaultMoshClock(
    elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    nanoTimeMs: () -> Long = { System.nanoTime() / 1_000_000 },
): () -> Long {
    val probe = try {
        elapsedRealtimeMs()
    } catch (_: Throwable) {
        0L
    }
    return if (probe > 0L) elapsedRealtimeMs else nanoTimeMs
}
