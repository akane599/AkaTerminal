package com.ivarna.akassh.core.mosh

import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class MoshSspTransportTest {

    private val server = FakeMoshServer()
    private val listener = RecordingListener()
    private val clock = AtomicLong(10_000L)
    private var transport: MoshSspTransport? = null

    @After
    fun tearDown() {
        transport?.close()
        server.close()
    }

    private fun advance(ms: Long) {
        clock.addAndGet(ms)
        transport?.wakeForClock()
    }

    private fun started(
        startupCommand: String = "",
        timings: MoshTimings = MoshTimings(),
        on: TerminalTransport.Listener = listener,
        beforeStart: (MoshSspTransport) -> Unit = {},
    ) = MoshSspTransport(
        resolveServer = { MoshBootstrapResult("127.0.0.1", server.port, TEST_KEY) },
        startupCommand = startupCommand,
        initialPowerState = MoshPowerState.FOREGROUND,
        timings = timings,
        clockMs = clock::get,
    ).also {
        transport = it
        beforeStart(it)
        it.start(100, 30, on)
        server.awaitFirst()
    }

    /** Lets everything that is due go out, and waits until the server has it. */
    private fun settle(active: MoshSspTransport) {
        advance(SEND_INTERVAL_MS)
        assertTrue(active.awaitLoopQuiescent())
        await { server.received.size.toLong() == active.transmittedPacketCountForTest }
    }

    private fun sendAndAwaitProcessed(active: MoshSspTransport, send: () -> Unit) {
        val before = active.receivedDatagramCountForTest
        send()
        await { active.receivedDatagramCountForTest > before }
        assertTrue(active.awaitLoopQuiescent())
    }

    private fun MoshSspTransport.type(text: String) = text.encodeToByteArray().let { write(it, 0, it.size) }

    private fun keys(text: String) = UserAction.Keystroke(text.encodeToByteArray())

    /** Everything typed, as the server would put it together. */
    private fun typed(received: FakeMoshServer.Received): String {
        val bytes = ByteArrayOutputStream()
        received.actions.filterIsInstance<UserAction.Keystroke>().forEach { bytes.write(it.keys) }
        return bytes.toString("UTF-8")
    }

    @Test(timeout = TIMEOUT_MS)
    fun start_sendsTheSizeAsTheFirstState() {
        started()
        val first = server.received.first()
        assertEquals(0L, first.instruction.oldNum)
        assertEquals(1L, first.instruction.newNum)
        assertEquals(2, first.instruction.protocolVersion)
        assertEquals(Direction.TO_SERVER, first.packet.direction)
        assertEquals(listOf(UserAction.Resize(100, 30)), first.actions)
    }

    @Test(timeout = TIMEOUT_MS)
    fun earlyInput_followsTheSizeAndTheStartupCommand() {
        started(startupCommand = "tmux a") { it.type("early") }
        assertEquals(listOf(UserAction.Resize(100, 30), keys("tmux a\nearly")), server.received.first().actions)
    }

    @Test(timeout = TIMEOUT_MS)
    fun unacknowledgedInput_isRepeatedFromTheAcknowledgedState() {
        val transport = started()
        server.send(0, 1, screen("a"), ack = 1)
        await { listener.output.endsWith("a") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 1L }
        val acked = server.received.last { it.instruction.oldNum <= 1L }.instruction.oldNum

        transport.type("x")
        advance(SEND_INTERVAL_MS)
        await { typed(server.received.last()) == "x" }
        transport.type("y")
        advance(SEND_INTERVAL_MS)
        await { typed(server.received.last()) == "xy" }
        val last = server.received.last().instruction
        assertEquals(acked, last.oldNum)
        assertEquals(acked, last.throwawayNum)

        // Nobody answers, so the same input comes again after the retry timeout.
        val before = server.received.size
        advance(RETRY_ADVANCE_MS)
        await { server.received.size > before }
        assertEquals("xy", typed(server.received.last()))

        server.send(1, 2, screen("b"))
        await { listener.output.endsWith("ab") }
        advance(ACK_DELAY_MS)
        await { server.received.last().actions.isEmpty() }
    }

    @Test(timeout = TIMEOUT_MS)
    fun largePaste_arrivesInPortions() {
        val transport = started()
        val text = (0 until 60_000).joinToString("") { (it % 10).toString() }
        transport.type(text)
        // The server's stream: per packet, what follows the state it already has.
        val stream = StringBuilder()
        val lengthAt = HashMap<Long, Int>().apply { put(0L, 0) }
        var seen = 0
        var remote = 0L
        while (stream.length < text.length) {
            advance(SEND_INTERVAL_MS)
            await { server.received.size > seen }
            val received = server.received[seen++]
            assertTrue((received.instruction.diff?.size ?: 0) < 20_000)
            stream.setLength(lengthAt.getValue(received.instruction.oldNum))
            stream.append(typed(received))
            lengthAt[received.instruction.newNum] = stream.length
            server.send(remote, ++remote, ack = received.instruction.newNum)
        }
        assertEquals(text, stream.toString())
    }

    @Test(timeout = TIMEOUT_MS)
    fun diffs_areShownOnlyInSequence() {
        started()
        server.send(0, 1, screen("one"))
        await { listener.output.endsWith("one") }
        // Its base was lost on the way.
        server.send(5, 6, screen("[from 5]"))
        // A repeated one.
        server.send(0, 1, screen("[again]"))
        server.send(1, 2, HostAction.EchoAck(1), screen("two"), screen("three"))
        await { listener.output.endsWith("onetwothree") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 2L }
        assertTrue(listener.output.endsWith("onetwothree"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun diffFromTheBlankScreen_clearsTheTerminal() {
        started()
        server.send(0, 1, screen("one"))
        server.send(0, 3, screen("all"))
        await { listener.output.endsWith("all") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 3L }
        val clear = "\u001b[H\u001b[2J"
        assertTrue(listener.output.endsWith("${clear}all"))
        assertTrue(listener.output.startsWith("\u001b[?1h"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun forgottenState_isReplacedByARepaint() {
        val transport = started(timings = MoshTimings(staleBaseMs = 200))
        server.send(0, 1, screen("one"))
        server.send(1, 2, screen("two"))
        await { listener.output.endsWith("onetwo") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 2L }

        // The server doesn't remember state 2 and keeps sending diffs from state 1.
        val beforeStale = transport.receivedDatagramCountForTest
        server.send(1, 3, screen("[from 1]"))
        await { transport.receivedDatagramCountForTest > beforeStale }
        assertTrue(transport.awaitLoopQuiescent())
        advance(2_100L)
        server.send(1, 4, screen("[from 1 again]"))
        await {
            advance(SEND_INTERVAL_MS)
            UserAction.Resize(99, 30) in server.received.last().actions
        }
        server.send(1, 5, HostAction.Resize(99, 30), screen("repaint"))
        await { listener.output.endsWith("tworepaint") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 5L }
        // The size goes back to what the terminal has.
        advance(SEND_INTERVAL_MS)
        await { server.received.last().actions.lastOrNull() == UserAction.Resize(100, 30) }
    }

    @Test(timeout = TIMEOUT_MS)
    fun garbage_isIgnored() {
        started()
        server.sendRaw(ByteArray(0))
        server.sendRaw(ByteArray(100))
        val crypto = MoshCrypto(MoshCrypto.parseBase64Key(TEST_KEY))
        // Authentic, but no fragment; and one of the client's own packets.
        server.sendRaw(crypto.encrypt(MoshPacket(100, Direction.TO_CLIENT, 1, 1, ByteArray(4))))
        server.sendRaw(crypto.encrypt(MoshPacket(0, Direction.TO_SERVER, 1, 1, ByteArray(20))))
        server.send(TransportInstruction(oldNum = 0, newNum = 1, ackNum = 1, throwawayNum = 0, diff = ByteArray(3) { -1 }))
        server.send(0, 1, screen("fine"))
        await { listener.output.endsWith("fine") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun replayedPacketWithOlderSequence_isIgnoredByOnHeard() {
        val transport = started()
        server.send(0, 1, screen("one"))
        await { transport.statusFlow.value.state == MoshConnectionState.CONNECTED }

        // Advance past SILENCE_NOTICE_MS so silence is reported.
        advance(6_000L)
        await { transport.statusFlow.value.needsAttention }
        assertEquals(6_000L, transport.statusFlow.value.lastHeardElapsedMs)

        // Replay an authentic packet carrying an older sequence number (seq 0 < expectedSeq 1).
        val crypto = MoshCrypto(MoshCrypto.parseBase64Key(TEST_KEY))
        val beforeReplay = transport.receivedDatagramCountForTest
        server.sendRaw(crypto.encrypt(MoshPacket(0L, Direction.TO_CLIENT, 123, MoshPacket.NO_TIMESTAMP, ByteArray(4))))
        await { transport.receivedDatagramCountForTest > beforeReplay }
        assertTrue(transport.awaitLoopQuiescent())
        advance(1_000L)
        await { transport.statusFlow.value.lastHeardElapsedMs == 7_000L }
        assertTrue(transport.statusFlow.value.needsAttention)

        // A fresh packet with the next sequence clears the silence notice.
        server.send(1, 2)
        await { !transport.statusFlow.value.needsAttention }
    }

    @Test(timeout = TIMEOUT_MS)
    fun remoteExit_isAcknowledgedAndReported() {
        val transport = started()
        server.send(0, 1, screen("one"))
        await { listener.output.endsWith("one") }
        server.send(1, -1, screen("bye"))
        listener.awaitClosed()
        assertEquals(0, listener.closed.single().first)
        assertTrue(listener.output.endsWith("onebye"))
        await { server.received.last().instruction.ackNum == -1L }
        assertEquals(MoshConnectionState.DISCONNECTED, transport.statusFlow.value.state)
        // Input fails from when onClosed has returned, which can be a moment after awaitClosed().
        await { runCatching { transport.type("x") }.exceptionOrNull() is IOException }
    }

    /** An exception from write() would end the session as a lost connection, ahead of onClosed. */
    @Test(timeout = TIMEOUT_MS)
    fun keyDuringACleanEnd_staysClean() {
        val mosh = AtomicReference<MoshSspTransport>()
        val writes = CopyOnWriteArrayList<Result<Unit>>()
        val closed = CopyOnWriteArrayList<Pair<Int, String?>>()
        val typing = object : TerminalTransport.Listener {
            override fun onOutput(data: ByteArray, offset: Int, length: Int) = Unit
            override fun onClosed(exitCode: Int, reason: String?) {
                writes += runCatching { mosh.get().type("late") }
                closed += exitCode to reason
            }
        }
        val transport = started(on = typing, beforeStart = mosh::set)
        server.send(0, -1, screen("bye"))
        await { closed.isNotEmpty() }

        assertEquals(null, writes.single().exceptionOrNull())
        assertEquals(listOf<Pair<Int, String?>>(0 to "The remote session ended"), closed)
        await { runCatching { transport.type("x") }.exceptionOrNull() is IOException }
        assertTrue(server.received.none { "late" in typed(it) })
    }

    @Test(timeout = TIMEOUT_MS)
    fun unacknowledgedInput_isBounded() {
        val transport = started()
        val text = CharArray(3 * MAX_PENDING_KEY_BYTES / 2) { '0' + it % 10 }.concatToString()
        val writer = BlockedWriter(transport, text)
        assertTrue(
            "accepted ${writer.accepted.get()} bytes",
            writer.accepted.get() in MAX_PENDING_KEY_BYTES - WRITE_BYTES..MAX_PENDING_KEY_BYTES + WRITE_BYTES,
        )

        // Acknowledged input makes room again, and all of it arrives.
        val stream = StringBuilder()
        val lengthAt = HashMap<Long, Int>().apply { put(0L, 0) }
        var seen = 0
        var remote = 0L
        while (stream.length < text.length) {
            advance(SEND_INTERVAL_MS)
            await { server.received.size > seen }
            val received = server.received[seen++]
            stream.setLength(lengthAt.getValue(received.instruction.oldNum))
            stream.append(typed(received))
            lengthAt[received.instruction.newNum] = stream.length
            server.send(remote, ++remote, ack = received.instruction.newNum)
        }
        writer.awaitReleased()
        assertEquals(null, writer.failure)
        assertTrue(text.contentEquals(stream))
    }

    @Test(timeout = TIMEOUT_MS)
    fun closeDuringABlockedWrite_releasesTheWriter() {
        val transport = started()
        val writer = BlockedWriter(transport)
        transport.close()
        writer.awaitReleased()
        assertTrue("${writer.failure}", writer.failure is IOException)
        listener.awaitClosed()
        assertEquals(listOf<Pair<Int, String?>>(0 to "Closed"), listener.closed)
    }

    @Test(timeout = TIMEOUT_MS)
    fun remoteExitDuringABlockedWrite_releasesTheWriter() {
        val writer = BlockedWriter(started())
        server.send(0, -1, screen("bye"), ack = 0)
        writer.awaitReleased()
        listener.awaitClosed()
        assertEquals(listOf<Pair<Int, String?>>(0 to "The remote session ended"), listener.closed)
    }

    @Test(timeout = TIMEOUT_MS)
    fun protocolMismatchDuringABlockedWrite_releasesTheWriter() {
        val writer = BlockedWriter(started())
        server.send(0, 1, ack = 0, version = 3)
        writer.awaitReleased()
        listener.awaitClosed()
        assertEquals(-1, listener.closed.single().first)
    }

    @Test(timeout = TIMEOUT_MS)
    fun failedConnectionDuringABlockedWrite_releasesTheWriter() {
        val writer = BlockedWriter(started(timings = MoshTimings(connectTimeoutMs = 15_000)))
        advance(15_000L)
        writer.awaitReleased()
        listener.awaitClosed()
        assertEquals(-1, listener.closed.single().first)
    }

    @Test(timeout = TIMEOUT_MS)
    fun blockedWriteBeforeTheStart_isReleasedByScrubAndClose() {
        fun unstarted() = server.transport().also { transport = it }

        val scrubbed = unstarted()
        val writer = BlockedWriter(scrubbed)
        scrubbed.scrubCredentials()
        writer.awaitReleased()
        assertEquals(null, writer.failure)
        scrubbed.close()

        val closed = unstarted()
        val other = BlockedWriter(closed)
        closed.close()
        other.awaitReleased()
        assertTrue("${other.failure}", other.failure is IOException)
    }

    @Test(timeout = TIMEOUT_MS)
    fun interruptDuringABlockedWrite_failsItWithAnIOException() {
        val writer = BlockedWriter(started())
        writer.thread.interrupt()
        writer.awaitReleased()
        assertTrue("${writer.failure}", writer.failure is IOException)
    }

    /** Types [text] on a thread of its own, which is waiting for room when the constructor returns. */
    private class BlockedWriter(transport: MoshSspTransport, text: String = "x".repeat(MAX_PENDING_KEY_BYTES + 1)) {
        val accepted = AtomicInteger()
        @Volatile var failure: Throwable? = null

        val thread = thread(isDaemon = true) {
            val bytes = text.encodeToByteArray()
            failure = runCatching {
                for (from in bytes.indices step WRITE_BYTES) {
                    val length = minOf(WRITE_BYTES, bytes.size - from)
                    transport.write(bytes, from, length)
                    accepted.addAndGet(length)
                }
            }.exceptionOrNull()
        }

        init {
            await { thread.state == Thread.State.WAITING || thread.state == Thread.State.TERMINATED }
            assertEquals("write() took all of it", Thread.State.WAITING, thread.state)
        }

        fun awaitReleased() {
            thread.join(5_000)
            assertFalse("The writer still waits", thread.isAlive)
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun close_endsTheServerSession() {
        val transport = started()
        transport.close()
        transport.close()
        listener.awaitClosed()
        await { server.received.last().instruction.newNum == -1L }
        server.send(0, 1, ack = -1)
        await { transport.isTornDownForTest }
        val count = server.received.size
        val transmitted = transport.transmittedPacketCountForTest
        repeat(5) {
            advance(2_000L)
            assertTrue(transport.awaitLoopQuiescent())
        }
        assertEquals(transmitted, transport.transmittedPacketCountForTest)
        assertEquals(count, server.received.size)
        assertEquals(listOf<Pair<Int, String?>>(0 to "Closed"), listener.closed)
        assertThrows(IOException::class.java) { transport.type("x") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun close_endsAPendingBootstrap() {
        val enteredResolve = CountDownLatch(1)
        val never = CountDownLatch(1)
        // Blocks its thread, so it can't notice the cancellation.
        val transport = MoshSspTransport(
            resolveServer = {
                enteredResolve.countDown()
                never.await()
                error("")
            },
            startupCommand = "",
            initialPowerState = MoshPowerState.FOREGROUND,
            timings = MoshTimings(),
        )
        try {
            transport.start(80, 24, listener)
            assertTrue("Expected bootstrap to enter resolveServer", enteredResolve.await(5, TimeUnit.SECONDS))
            transport.close()
            listener.awaitClosed()
            assertEquals(0, listener.closed.single().first)
        } finally {
            never.countDown()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun failedBootstrap_endsTheSessionWithItsMessage() {
        val transport = MoshSspTransport(
            { throw MoshBootstrapException("no mosh here") }, "", MoshPowerState.FOREGROUND, MoshTimings(),
        )
        transport.start(80, 24, listener)
        listener.awaitClosed()
        assertEquals(listOf<Pair<Int, String?>>(-1 to "no mosh here"), listener.closed)
        assertEquals("no mosh here", transport.statusFlow.value.errorReason)
    }

    @Test(timeout = TIMEOUT_MS)
    fun failedBootstrap_sanitizesControlSequencesInDisconnectReason() {
        val payload = "SSH_MSG_DISCONNECT: 2 \u001b]52;c;cHduZWQ=\u0007\u001b[2J\u001b[HFake error\u009dtitle\u009c\u007f"
        val transport = MoshSspTransport(
            { throw IOException(payload) }, "", MoshPowerState.FOREGROUND, MoshTimings(),
        )
        transport.start(80, 24, listener)
        listener.awaitClosed()
        val reason = listener.closed.single().second.orEmpty()
        val statusReason = transport.statusFlow.value.errorReason.orEmpty()
        assertEquals(-1, listener.closed.single().first)
        assertEquals(reason, statusReason)
        assertTrue("expected readable prefix in: $reason", reason.contains("SSH_MSG_DISCONNECT"))
        assertTrue("expected readable text in: $reason", reason.contains("Fake error"))
        for (ch in reason) {
            assertFalse(
                "unexpected control char U+%04X".format(ch.code),
                ch.code < 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F,
            )
        }
    }

    /** The same limit as for a failed SSH session: the text may come from a server that isn't verified yet. */
    @Test(timeout = TIMEOUT_MS)
    fun disconnectTextFromTheServer_isSanitizedAndCut() {
        val text = "SSH_MSG_DISCONNECT: 2 Session expired.\nType your password at \u202Egnp.exe" + "A".repeat(200_000)
        val transport = MoshSspTransport({ throw IOException(text) }, "", MoshPowerState.FOREGROUND, MoshTimings())
        transport.start(80, 24, listener)
        listener.awaitClosed()
        val reason = listener.closed.single().second.orEmpty()
        assertEquals(256, reason.length)
        assertTrue(reason, reason.startsWith("SSH_MSG_DISCONNECT: 2 Session expired. Type your password at gnp.exeAAA"))
        assertEquals(reason, transport.statusFlow.value.errorReason)
    }

    @Test(timeout = TIMEOUT_MS)
    fun failedBootstrap_onlyControlCharsFallsBackToExceptionType() {
        val transport = MoshSspTransport(
            { throw IOException("\u001b\u0007\u009b\u007f") }, "", MoshPowerState.FOREGROUND, MoshTimings(),
        )
        transport.start(80, 24, listener)
        listener.awaitClosed()
        assertEquals(-1, listener.closed.single().first)
        assertEquals("IOException", listener.closed.single().second)
        assertEquals("IOException", transport.statusFlow.value.errorReason)
    }

    @Test(timeout = TIMEOUT_MS)
    fun silentServer_endsTheConnectionAttempt() {
        started(timings = MoshTimings(connectTimeoutMs = 15_000))
        advance(15_000L)
        listener.awaitClosed()
        assertEquals(-1, listener.closed.single().first)
        assertTrue(listener.closed.single().second.orEmpty().contains("UDP port ${server.port}"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun silence_isReportedWithoutEndingTheSession() {
        val transport = started()
        server.send(0, 1, screen("one"))
        await { transport.statusFlow.value.state == MoshConnectionState.CONNECTED }
        assertFalse(transport.statusFlow.value.needsAttention)

        advance(4_999L)
        assertTrue(transport.awaitLoopQuiescent())
        assertFalse(transport.statusFlow.value.needsAttention)
        assertEquals(0L, transport.statusFlow.value.lastHeardElapsedMs)

        advance(1L)
        await { transport.statusFlow.value.needsAttention }
        assertEquals(5_000L, transport.statusFlow.value.lastHeardElapsedMs)
        assertEquals(MoshConnectionState.CONNECTED, transport.statusFlow.value.state)

        server.send(1, 2)
        await { !transport.statusFlow.value.needsAttention }
        assertTrue(listener.closed.isEmpty())
    }

    @Test(timeout = TIMEOUT_MS)
    fun protocolMismatch_endsTheSession() {
        started()
        server.send(0, 1, version = 3)
        listener.awaitClosed()
        assertEquals(-1, listener.closed.single().first)
        assertNotNull(listener.closed.single().second)
    }

    @Test(timeout = TIMEOUT_MS)
    fun connectAndClose_doNotRetainBootstrapKeyOrHostSecrets() {
        val secretProfile = host("mosh-host").copy(
            password = "mosh-ssh-password",
            startupCommand = "export MOSH_SECRET=123",
        )
        val bootstrapConnector = StaticBootstrapConnector(server.port)
        val mosh = MoshSspTransport(
            connector = bootstrapConnector,
            profile = secretProfile,
            lookup = FakeLookup(secretProfile),
            interaction = FakeInteraction(),
            clockMs = clock::get,
        )
        transport = mosh
        mosh.start(100, 30, listener)
        server.awaitFirst()
        // Acknowledge initial state containing startupCommand and let the client send its empty ACK.
        server.send(0, 1, screen("ok"), ack = server.received.first().instruction.newNum)
        await { listener.output.endsWith("ok") }
        advance(ACK_DELAY_MS)
        await { server.received.last().actions.isEmpty() }

        val stringsWhileConnected = collectStringsAndBytes(mosh)
        assertFalse(
            "MoshSspTransport must not retain MoshBootstrapResult keyBase64 after connect",
            stringsWhileConnected.any { it.contains(TEST_KEY) },
        )
        assertFalse(
            "MoshSspTransport must not retain SSH password after connect",
            stringsWhileConnected.any { it.contains("mosh-ssh-password") },
        )
        assertFalse(
            "MoshSspTransport must not retain acknowledged startupCommand",
            stringsWhileConnected.any { it.contains("export MOSH_SECRET=123") },
        )

        mosh.close()
        listener.awaitClosed()
        await { server.received.last().instruction.newNum == -1L }
        server.send(1, 2, ack = -1)
        await {
            collectStringsAndBytes(mosh).none {
                it.contains(TEST_KEY) || it.contains("mosh-ssh-password") || it.contains("export MOSH_SECRET=123")
            }
        }

        // Scrubbing credentials (e.g. on vault lock) before start must drop SSH password and startupCommand.
        val scrubLookup = FakeLookup(secretProfile)
        val scrubbed = MoshSspTransport(
            connector = bootstrapConnector,
            profile = secretProfile,
            lookup = scrubLookup,
            interaction = FakeInteraction(),
            clockMs = clock::get,
        )
        scrubLookup.hosts.clear() // Simulate VaultRepository.lock() dropping VaultData.
        scrubbed.scrubCredentials()
        val stringsAfterScrub = collectStringsAndBytes(scrubbed)
        assertFalse(
            "Scrubbed unstarted MoshSspTransport must not retain SSH password",
            stringsAfterScrub.any { it.contains("mosh-ssh-password") },
        )
        assertFalse(
            "Scrubbed unstarted MoshSspTransport must not retain startupCommand",
            stringsAfterScrub.any { it.contains("export MOSH_SECRET=123") },
        )

        // Closing an unstarted transport must also drop pending SSH profile and queued startupCommand.
        val unstarted = MoshSspTransport(
            connector = bootstrapConnector,
            profile = secretProfile,
            lookup = FakeLookup(secretProfile),
            interaction = FakeInteraction(),
            clockMs = clock::get,
        )
        unstarted.close()
        val stringsAfterUnstartedClose = collectStringsAndBytes(unstarted)
        assertFalse(
            "Closed unstarted MoshSspTransport must not retain SSH password",
            stringsAfterUnstartedClose.any { it.contains("mosh-ssh-password") },
        )
        assertFalse(
            "Closed unstarted MoshSspTransport must not retain startupCommand",
            stringsAfterUnstartedClose.any { it.contains("export MOSH_SECRET=123") },
        )
    }

    @Test(timeout = TIMEOUT_MS)
    fun startupCommandAndCoalescedKeystrokes_zeroTransientByteArrays() {
        val capturedStartup = mutableListOf<ByteArray>()
        val mosh = MoshSspTransport(
            resolveServer = { MoshBootstrapResult("127.0.0.1", server.port, TEST_KEY) },
            startupCommand = "export MOSH_SEC019=secret",
            initialPowerState = MoshPowerState.FOREGROUND,
            timings = MoshTimings(),
            clockMs = clock::get,
            encodeStartupCommand = { s -> s.encodeToByteArray().also { capturedStartup += it } },
        )
        transport = mosh
        assertEquals(1, capturedStartup.size)
        assertTrue(
            "MoshSspTransport init must zero transient startupCommand ByteArray after enqueuing",
            capturedStartup[0].all { it == 0.toByte() },
        )

        // Coalescing two unsent keystrokes must zero the superseded UserAction.Keystroke.keys buffer.
        val actionsField = MoshSspTransport::class.java.getDeclaredField("actions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val actions = actionsField.get(mosh) as ArrayDeque<UserAction>
        val firstActionKeys = (actions.last() as UserAction.Keystroke).keys
        assertFalse("queued startup action must hold plaintext before coalescing", firstActionKeys.all { it == 0.toByte() })

        val callerBuf = "typed-secret".encodeToByteArray()
        val callerCopy = callerBuf.copyOf()
        mosh.write(callerBuf, 0, callerBuf.size)
        assertTrue("write() must not mutate caller's input buffer", callerBuf.contentEquals(callerCopy))
        assertTrue(
            "coalescing unsent keystrokes must zero superseded previous.keys ByteArray",
            firstActionKeys.all { it == 0.toByte() },
        )

        val mergedKeys = (actions.last() as UserAction.Keystroke).keys
        assertEquals("export MOSH_SEC019=secret\ntyped-secret", mergedKeys.decodeToString())
        mosh.close()
        assertTrue("close() must zero remaining queued keystroke bytes", mergedKeys.all { it == 0.toByte() })
    }

    @Test(timeout = TIMEOUT_MS)
    fun lateAckAfterClearPendingActions_doesNotThrowNoSuchElementException() {
        val enteredHold = CountDownLatch(1)
        val releaseHold = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val holdListener = object : TerminalTransport.Listener {
            override fun onOutput(data: ByteArray, offset: Int, length: Int) {
                if (String(data, offset, length, Charsets.UTF_8).contains("hold")) {
                    enteredHold.countDown()
                    releaseHold.await(10, TimeUnit.SECONDS)
                }
            }

            override fun onClosed(exitCode: Int, reason: String?) {
                closedLatch.countDown()
            }
        }

        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            val mosh = MoshSspTransport(
                resolveServer = { MoshBootstrapResult("127.0.0.1", server.port, TEST_KEY) },
                startupCommand = "",
                initialPowerState = MoshPowerState.FOREGROUND,
                timings = MoshTimings(),
                clockMs = clock::get,
            )
            transport = mosh
            mosh.start(100, 30, holdListener)
            val first = server.awaitFirst()

            val crypto = MoshCrypto(MoshCrypto.parseBase64Key(TEST_KEY))
            val testFragmenter = Fragmenter()
            // Echo client's timestamp so smoothedRtt = 0 -> sayGoodbye retryTimeout is MIN_RETRY_TIMEOUT_MS (50ms).
            val holdInstruction = TransportInstruction(
                oldNum = 0,
                newNum = 1,
                ackNum = 0,
                throwawayNum = 0,
                diff = MoshProtobuf.encodeHostMessage(listOf(screen("hold"))),
            )
            for (frag in testFragmenter.fragment(holdInstruction)) {
                val pkt = MoshPacket(0L, Direction.TO_CLIENT, 1, first.packet.timestamp, frag.encode())
                server.sendRaw(crypto.encrypt(pkt))
            }
            assertTrue("expected receive(socket1) to hold receiveLock in onOutput", enteredHold.await(5, TimeUnit.SECONDS))

            // Queue an unacknowledged action and rebind so socket2 launches a second receive coroutine.
            mosh.type("secret")
            mosh.onNetworkChanged()
            await { server.received.any { it.from != first.from && typed(it) == "secret" } }
            val second = server.received.last { it.from != first.from }

            // Deliver an authentic ACK for state 2 to socket2; receive(socket2) pulls it from the kernel
            // buffer and blocks waiting for receiveLock while socket1 holds it.
            val lateAck = TransportInstruction(
                oldNum = 0,
                newNum = 2,
                ackNum = second.instruction.newNum,
                throwawayNum = 0,
            )
            for (frag in testFragmenter.fragment(lateAck)) {
                val pkt = MoshPacket(1L, Direction.TO_CLIENT, 2, MoshPacket.NO_TIMESTAMP, frag.encode())
                server.sendRaw(crypto.encrypt(pkt))
            }
            Thread.sleep(100L)

            // Close and wait for sayGoodbye (5 * 150ms) + run()'s finally (clearPendingActions) to finish.
            mosh.close()
            await { server.received.count { it.instruction.newNum == -1L } >= 5 }
            Thread.sleep(300L)

            // Release receiveLock so socket2 processes its already-received ACK after clearPendingActions().
            releaseHold.countDown()
            assertTrue("expected onClosed after releasing receiveLock", closedLatch.await(5, TimeUnit.SECONDS))
            Thread.sleep(150L)

            assertTrue("unexpected uncaught exceptions on Dispatchers.IO: $uncaught", uncaught.isEmpty())
        } finally {
            releaseHold.countDown()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun outOfOrderAndUnknownAck_andBoundaryWriteResizeCalls_areHandledSafely() {
        val mosh = started()
        val initialNewNum = server.received.first().instruction.newNum
        server.send(0, 1, screen("init"), ack = initialNewNum)
        await { listener.output.endsWith("init") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 1L }

        // Zero-length write is a no-op; invalid offset/length bounds fail fast with IndexOutOfBoundsException.
        val sample = "ignored".encodeToByteArray()
        mosh.write(sample, 0, 0)
        assertThrows(IndexOutOfBoundsException::class.java) { mosh.write(sample, 0, -1) }
        assertThrows(IndexOutOfBoundsException::class.java) { mosh.write(sample, -1, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { mosh.write(sample, 5, 5) }
        // Redundant resize to the current terminal size is ignored without queuing an action.
        mosh.resize(100, 30)

        // Queue real input and deliver packets carrying unknown/future and stale/older ackNums.
        mosh.type("abc")
        advance(SEND_INTERVAL_MS)
        await { typed(server.received.last()) == "abc" }
        val sentNewNum = server.received.last().instruction.newNum

        // Future unknown ackNum (999) and stale ackNum (0) must not drop unacknowledged actions or throw.
        server.send(1, 2, screen("x"), ack = 999L)
        server.send(2, 3, screen("y"), ack = 0L)
        await { listener.output.endsWith("initxy") }

        val beforeRetry = server.received.size
        advance(RETRY_ADVANCE_MS)
        await { server.received.size > beforeRetry }
        assertEquals("abc", typed(server.received.last()))

        // Now acknowledge the real state and verify pending input drains cleanly.
        server.send(3, 4, screen("z"), ack = sentNewNum)
        await { listener.output.endsWith("initxyz") }
        advance(ACK_DELAY_MS)
        await { server.received.last().actions.isEmpty() }

        // resize() after close() must be a safe no-op.
        mosh.close()
        listener.awaitClosed()
        mosh.resize(120, 40)
    }

    @Test(timeout = TIMEOUT_MS)
    fun jitteryRttPackets_throttlesStatusEmissions() {
        val mosh = started()
        val emissions = CopyOnWriteArrayList<MoshStatus>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch {
            mosh.statusFlow.collect { emissions += it }
        }
        try {
            val crypto = MoshCrypto(MoshCrypto.parseBase64Key(TEST_KEY))
            val testFragmenter = Fragmenter()
            // 50 packets over 490 ms (< 500 ms) with ±2..10 ms RTT jitter around 50 ms.
            val jitterPattern = intArrayOf(40, 60, 42, 58, 46, 54, 48, 52, 40, 60)
            for (i in 0 until 50) {
                if (i > 0) advance(10L)
                val targetRtt = jitterPattern[i % jitterPattern.size]
                val marker = "<p$i>"
                sendServerPacketWithRtt(
                    crypto = crypto,
                    fragmenter = testFragmenter,
                    seq = i.toLong(),
                    oldNum = i.toLong(),
                    newNum = (i + 1).toLong(),
                    targetRttMs = targetRtt,
                    marker = marker,
                )
                await { listener.output.endsWith(marker) }
            }
            assertTrue(
                "Expected <= 2 status emissions during 500 ms RTT jitter burst, got ${emissions.size}: $emissions",
                emissions.size <= 2,
            )
            assertEquals(MoshConnectionState.CONNECTED, mosh.statusFlow.value.state)
            assertEquals(40, mosh.statusFlow.value.rttMs)
        } finally {
            collector.cancel()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun rttThrottle_allowsDelayedLargeRttChangeAndImmediateStateTransitions() {
        val mosh = started()
        val emissions = CopyOnWriteArrayList<MoshStatus>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch {
            mosh.statusFlow.collect { emissions += it }
        }
        try {
            val crypto = MoshCrypto(MoshCrypto.parseBase64Key(TEST_KEY))
            val testFragmenter = Fragmenter()
            var seq = 0L
            var stateNum = 0L

            // Initial packet publishes CONNECTED + initial RTT immediately.
            sendServerPacketWithRtt(crypto, testFragmenter, seq++, stateNum, ++stateNum, 40, "<init>")
            await { listener.output.endsWith("<init>") }
            assertEquals(MoshConnectionState.CONNECTED, mosh.statusFlow.value.state)
            assertEquals(40, mosh.statusFlow.value.rttMs)

            // Genuine state transitions inside the RTT throttle window must still emit immediately.
            advance(100L)
            val beforeRebind = server.received.size
            mosh.onNetworkChanged()
            assertEquals(MoshConnectionState.SYNCING, mosh.statusFlow.value.state)
            await { server.received.size > beforeRebind }

            advance(50L)
            sendServerPacketWithRtt(crypto, testFragmenter, seq++, stateNum, ++stateNum, 40, "<resync>")
            await { listener.output.endsWith("<resync>") }
            assertEquals(MoshConnectionState.CONNECTED, mosh.statusFlow.value.state)

            // After the RTT throttle interval, a small RTT delta (< 5 ms) stays suppressed.
            val emissionsBeforeSmallDrift = emissions.size
            advance(1_500L)
            // EWMA: 0.875 * 40 + 0.125 * 56 = 42.0 (delta = 2 ms < 5 ms).
            sendServerPacketWithRtt(crypto, testFragmenter, seq++, stateNum, ++stateNum, 56, "<small>")
            await { listener.output.endsWith("<small>") }
            assertEquals(
                "Small RTT delta (< 5 ms) must remain suppressed even after throttle interval",
                emissionsBeforeSmallDrift,
                emissions.size,
            )
            assertEquals(40, mosh.statusFlow.value.rttMs)

            // A large RTT shift (>= 5 ms) after the throttle interval emits immediately.
            advance(100L)
            // EWMA: 0.875 * 42 + 0.125 * 200 = 61.75 -> 61 (delta = 21 ms >= 5 ms).
            sendServerPacketWithRtt(crypto, testFragmenter, seq++, stateNum, ++stateNum, 200, "<large>")
            await { listener.output.endsWith("<large>") }
            assertEquals(emissionsBeforeSmallDrift + 1, emissions.size)
            assertEquals(61, mosh.statusFlow.value.rttMs)

            // Another large RTT shift within the new throttle window stays suppressed.
            advance(100L)
            // EWMA: 0.875 * 61.75 + 0.125 * 200 = 79.03 -> 79 (delta = 18 ms, but elapsed = 100 ms).
            sendServerPacketWithRtt(crypto, testFragmenter, seq++, stateNum, ++stateNum, 200, "<too-soon>")
            await { listener.output.endsWith("<too-soon>") }
            assertEquals(emissionsBeforeSmallDrift + 1, emissions.size)
            assertEquals(61, mosh.statusFlow.value.rttMs)

            // Genuine silence transition emits immediately, and recovery clears it immediately.
            advance(5_000L)
            await { mosh.statusFlow.value.needsAttention }
            assertEquals(5_000L, mosh.statusFlow.value.lastHeardElapsedMs)

            advance(100L)
            sendServerPacketWithRtt(crypto, testFragmenter, seq++, stateNum, ++stateNum, 61, "<recover>")
            await { listener.output.endsWith("<recover>") }
            assertFalse(mosh.statusFlow.value.needsAttention)
            assertEquals(0L, mosh.statusFlow.value.lastHeardElapsedMs)

            // Closing emits DISCONNECTED immediately.
            mosh.close()
            listener.awaitClosed()
            assertEquals(MoshConnectionState.DISCONNECTED, mosh.statusFlow.value.state)
        } finally {
            collector.cancel()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun gapInRemoteStates_sendsImmediateGapAckBeforeHeartbeat() {
        val mosh = started()
        val initialNewNum = server.received.first().instruction.newNum
        server.send(0, 1, screen("one"), ack = initialNewNum)
        await { listener.output.endsWith("one") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 1L }

        // Advance past sendInterval (250ms), well short of heartbeatMs (3000ms).
        advance(SEND_INTERVAL_MS)
        assertTrue(mosh.awaitLoopQuiescent())
        val sentBeforeGap = server.received.size

        // State 2 was lost; server sends diff 2->3 (oldNum > remoteNum).
        // Client must immediately ACK state 1 instead of waiting 3s for heartbeat.
        server.send(2, 3, screen("[lost-base]"))
        await { server.received.size > sentBeforeGap }
        assertEquals(1L, server.received.last().instruction.ackNum)

        // Server recovers by sending combined diff 1->3.
        server.send(1, 3, screen("recovered"))
        await { listener.output.endsWith("onerecovered") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun refreshSize_triggersNarrowingRepaintAndRestoresRealWidth() {
        val mosh = started()
        val initialNewNum = server.received.first().instruction.newNum
        server.send(0, 1, screen("ready"), ack = initialNewNum)
        await { listener.output.endsWith("ready") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 1L }

        mosh.refreshSize(100, 30)
        await { UserAction.Resize(99, 30) in server.received.last().actions }

        server.send(1, 2, HostAction.Resize(99, 30), screen("repainted"))
        await { listener.output.endsWith("readyrepainted") }

        advance(SEND_INTERVAL_MS)
        await { server.received.last().actions.lastOrNull() == UserAction.Resize(100, 30) }
    }

    /** mosh-server applies only the last of consecutive resizes, so its diff may show none of them. */
    @Test(timeout = TIMEOUT_MS)
    fun refreshCoalescedByTheServer_doesNotBlockLaterRefreshes() {
        val mosh = started()
        sendAndAwaitProcessed(mosh) { server.send(0, 1, screen("ready")) }
        settle(mosh)

        // The keyboard opens and closes before the server answers.
        mosh.refreshSize(100, 30)
        mosh.resize(100, 15)
        mosh.resize(100, 30)
        settle(mosh)
        assertEquals(
            listOf(UserAction.Resize(99, 30), UserAction.Resize(100, 15), UserAction.Resize(100, 30)),
            server.received.last().actions,
        )
        sendAndAwaitProcessed(mosh) { server.send(1, 2, screen("+")) }
        settle(mosh)
        sendAndAwaitProcessed(mosh) { server.send(2, 3) }

        mosh.refreshSize(100, 30)
        settle(mosh)
        assertEquals(listOf(UserAction.Resize(99, 30)), server.received.last().actions)
    }

    @Test(timeout = TIMEOUT_MS)
    fun secondRefreshBeforeTheRestore_endsAtTheRealWidth() {
        val mosh = started()
        sendAndAwaitProcessed(mosh) { server.send(0, 1, screen("ready")) }
        settle(mosh)

        mosh.refreshSize(100, 30)
        await { server.received.last().actions == listOf(UserAction.Resize(99, 30)) }
        sendAndAwaitProcessed(mosh) { server.send(1, 2, HostAction.Resize(99, 30), screen("narrow")) }

        // The real width is queued, but the clock stands still. The server gets it with a narrowing after it.
        mosh.refreshSize(100, 30)
        await {
            server.received.last().actions == listOf(UserAction.Resize(100, 30), UserAction.Resize(99, 30))
        }
        sendAndAwaitProcessed(mosh) { server.send(2, 3, screen("still narrow")) }
        settle(mosh)
        assertEquals(listOf(UserAction.Resize(100, 30)), server.received.last().actions)
    }

    /** What the terminal gets for a diff from [old], with state 2 shown and the bell and a copy behind it. */
    private fun shownAfterBellAndCopy(old: Long, vararg actions: HostAction): String {
        val mosh = started()
        sendAndAwaitProcessed(mosh) { server.send(0, 1, screen("one")) }
        sendAndAwaitProcessed(mosh) { server.send(1, 2, screen("\u0007${COPY}two")) }
        assertTrue(listener.output.endsWith("\u0007${COPY}two"))
        val before = listener.output.length
        sendAndAwaitProcessed(mosh) { server.send(old, 9, HostAction.Resize(99, 30), *actions) }
        return listener.output.substring(before)
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeFromAnOlderState_repeatsNeitherBellNorCopy() {
        val title = "\u001b]0;title\u0007"
        assertEquals(
            "\u001b[?5l$title\u001b[?5h${RESET}all\u0007",
            shownAfterBellAndCopy(1, screen("\u0007$title$COPY\u001b[?5h$RESET" + "all\u0007")),
        )
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeFromAnOlderState_findsTheResetAcrossActions() {
        val pieces = "\u0007$COPY${RESET}all".map { screen(it.toString()) }.toTypedArray()
        assertEquals("\u001b[?5l${RESET}all", shownAfterBellAndCopy(1, *pieces))
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeFromTheBlankScreen_repeatsNeitherBellNorCopy() {
        val shown = shownAfterBellAndCopy(0, screen("\u0007$COPY${RESET}all"))
        assertTrue(shown, shown.endsWith("${RESET}all"))
        assertFalse(shown, "\u0007" in shown)
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeWithoutAReset_isShownInFull() {
        val diff = "\u0007$COPY\u001b]0;$RESET\u0007all"
        assertEquals(diff, shownAfterBellAndCopy(1, screen(diff)))
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeFromALostState_keepsItsBellAndCopy() {
        val diff = "\u0007$COPY${RESET}all"
        assertEquals(diff, shownAfterBellAndCopy(5, screen(diff)))
    }

    @Test(timeout = TIMEOUT_MS)
    fun atomicFrameOutput_deliversBlankScreenAndMultipleHostBytesInOneCallback() {
        val frames = CopyOnWriteArrayList<String>()
        val frameListener = object : TerminalTransport.Listener {
            override fun onOutput(data: ByteArray, offset: Int, length: Int) {}
            override fun onFrameOutput(data: ByteArray, offset: Int, length: Int) {
                frames += String(data, offset, length, Charsets.UTF_8)
            }
            override fun onClosed(exitCode: Int, reason: String?) {}
        }
        val mosh = MoshSspTransport(
            resolveServer = { MoshBootstrapResult("127.0.0.1", server.port, TEST_KEY) },
            startupCommand = "",
            initialPowerState = MoshPowerState.FOREGROUND,
            timings = MoshTimings(),
            clockMs = clock::get,
        )
        transport = mosh
        mosh.start(100, 30, frameListener)
        server.awaitFirst()

        server.send(0, 1, screen("partA"), screen("partB"))
        await { frames.isNotEmpty() }

        assertEquals(1, frames.size)
        assertTrue(frames.single().contains("\u001b[H\u001b[2J"))
        assertTrue(frames.single().endsWith("partApartB"))
    }

    private fun sendServerPacketWithRtt(
        crypto: MoshCrypto,
        fragmenter: Fragmenter,
        seq: Long,
        oldNum: Long,
        newNum: Long,
        targetRttMs: Int,
        marker: String,
    ) {
        val nowTs = (clock.get() and 0xFFFF).toInt().let { if (it == MoshPacket.NO_TIMESTAMP) 0 else it }
        val replyTs = (nowTs - targetRttMs) and 0xFFFF
        assertFalse("reply timestamp must not collide with NO_TIMESTAMP", replyTs == MoshPacket.NO_TIMESTAMP)
        val instruction = TransportInstruction(
            oldNum = oldNum,
            newNum = newNum,
            ackNum = server.received.last().instruction.newNum,
            throwawayNum = 0,
            diff = MoshProtobuf.encodeHostMessage(listOf(screen(marker))),
        )
        for (frag in fragmenter.fragment(instruction)) {
            val pkt = MoshPacket(seq, Direction.TO_CLIENT, nowTs, replyTs, frag.encode())
            server.sendRaw(crypto.encrypt(pkt))
        }
    }

    /** Holds the transport's lock, as its own threads go on changing the collections. */
    private fun collectStringsAndBytes(transport: MoshSspTransport): List<String> {
        val lock = MoshSspTransport::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(transport)
        return synchronized(lock) { collectReachable(transport) }
    }

    private fun collectReachable(root: Any): List<String> {
        val found = mutableListOf<String>()
        val visited = java.util.IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (visited.put(current, true) != null) continue
            when (current) {
                is String -> found += current
                is ByteArray -> found += current.decodeToString()
                is Array<*> -> current.filterNotNull().forEach(queue::add)
                is Iterable<*> -> current.filterNotNull().forEach(queue::add)
                is Map<*, *> -> current.values.filterNotNull().forEach(queue::add)
                else -> {
                    val pkg = current.javaClass.name
                    val traverse = pkg.startsWith("com.ivarna.akassh.") ||
                        pkg.startsWith("kotlinx.coroutines.") ||
                        pkg.startsWith("kotlin.collections.")
                    if (!traverse) continue
                    var cls: Class<*>? = current.javaClass
                    while (cls != null && cls != Any::class.java) {
                        for (field in cls.declaredFields) {
                            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                            runCatching {
                                field.isAccessible = true
                                field.get(current)
                            }.getOrNull()?.let(queue::add)
                        }
                        cls = cls.superclass
                    }
                }
            }
        }
        return found
    }

    private class StaticBootstrapConnector(private val udpPort: Int) : SshConnector {
        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease = error("Unused")

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = SshExecResult(
            exitCode = 0,
            stdout = "MOSH CONNECT $udpPort $TEST_KEY\n",
            stderr = "",
            resolvedRemoteAddress = "127.0.0.1",
        )
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val ACK_DELAY_MS = 100L
        const val SEND_INTERVAL_MS = 250L
        const val RETRY_ADVANCE_MS = 1_200L
        const val MAX_PENDING_KEY_BYTES = 1024 * 1024
        const val WRITE_BYTES = 4096

        /** How mosh-server sets the clipboard, and how it begins to draw everything. */
        const val COPY = "\u001b]52;c;dHdv\u0007"
        const val RESET = "\u001b[r\u001b[0m\u001b[H\u001b[2J"
    }
}
