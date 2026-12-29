package com.ivarna.akassh.core.mosh

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch

class MoshSspTransportTest {

    private val server = FakeMoshServer()
    private val listener = RecordingListener()
    private var transport: MoshSspTransport? = null

    @After
    fun tearDown() {
        transport?.close()
        server.close()
    }

    private fun started(
        startupCommand: String = "",
        timings: MoshTimings = MoshTimings(),
        beforeStart: (MoshSspTransport) -> Unit = {},
    ) = server.transport(startupCommand = startupCommand, timings = timings).also {
        transport = it
        beforeStart(it)
        it.start(100, 30, listener)
        server.awaitFirst()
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
        await { server.received.last().instruction.ackNum == 1L }
        val acked = server.received.last { it.instruction.oldNum <= 1L }.instruction.oldNum

        transport.type("x")
        await { typed(server.received.last()) == "x" }
        transport.type("y")
        await { typed(server.received.last()) == "xy" }
        val last = server.received.last().instruction
        assertEquals(acked, last.oldNum)
        assertEquals(acked, last.throwawayNum)

        // Nobody answers, so the same input comes again.
        val before = server.received.size
        await { server.received.size > before }
        assertEquals("xy", typed(server.received.last()))

        server.send(1, 2, screen("b"))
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
        await { server.received.last().instruction.ackNum == 2L }
        assertTrue(listener.output.endsWith("onetwothree"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun diffFromTheBlankScreen_clearsTheTerminal() {
        started()
        server.send(0, 1, screen("one"))
        server.send(0, 3, screen("all"))
        await { server.received.last().instruction.ackNum == 3L }
        val clear = "\u001b[H\u001b[2J"
        assertTrue(listener.output.endsWith("${clear}all"))
        assertTrue(listener.output.startsWith("\u001b[?1h"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun forgottenState_isReplacedByARepaint() {
        started(timings = MoshTimings(staleBaseMs = 200))
        server.send(0, 1, screen("one"))
        server.send(1, 2, screen("two"))
        await { server.received.last().instruction.ackNum == 2L }

        // The server doesn't remember state 2 and keeps sending diffs from state 1.
        var next = 3L
        await {
            server.send(1, next++, screen("[from 1]"))
            Thread.sleep(50)
            UserAction.Resize(99, 30) in server.received.last().actions
        }
        server.send(1, next, HostAction.Resize(99, 30), screen("repaint"))
        await { listener.output.endsWith("tworepaint") }
        await { server.received.last().instruction.ackNum == next }
        // The size goes back to what the terminal has.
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
        assertThrows(IOException::class.java) { transport.type("x") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun close_endsTheServerSession() {
        val transport = started()
        transport.close()
        transport.close()
        listener.awaitClosed()
        await { server.received.last().instruction.newNum == -1L }
        server.send(0, 1, ack = -1)
        Thread.sleep(300)
        val count = server.received.size
        Thread.sleep(1_500)
        assertEquals(count, server.received.size)
        assertEquals(listOf<Pair<Int, String?>>(0 to "Closed"), listener.closed)
        assertThrows(IOException::class.java) { transport.type("x") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun close_endsAPendingBootstrap() {
        val never = CountDownLatch(1)
        // Blocks its thread, so it can't notice the cancellation.
        val transport = MoshSspTransport({ never.await(); error("") }, "", MoshPowerState.FOREGROUND, MoshTimings())
        transport.start(80, 24, listener)
        Thread.sleep(50)
        transport.close()
        listener.awaitClosed()
        assertEquals(0, listener.closed.single().first)
        never.countDown()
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
        started(timings = MoshTimings(connectTimeoutMs = 300))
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
        await { transport.statusFlow.value.needsAttention }
        assertTrue(transport.statusFlow.value.lastHeardElapsedMs in 5_000L..6_500L)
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

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}
