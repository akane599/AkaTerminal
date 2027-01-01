package com.ivarna.akassh.core.mosh

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MoshSspPowerTest {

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

    private fun awaitQuiescent(active: MoshSspTransport = checkNotNull(transport)) {
        assertTrue("MoshSspTransport loop did not reach quiescence", active.awaitLoopQuiescent())
    }

    private fun sendAndAwaitProcessed(active: MoshSspTransport, send: () -> Unit) {
        val before = active.receivedDatagramCountForTest
        send()
        await { active.receivedDatagramCountForTest > before }
        awaitQuiescent(active)
    }

    /** Connected, with everything acknowledged on both sides. */
    private fun connected(timings: MoshTimings = MoshTimings()): MoshSspTransport {
        val connected = MoshSspTransport(
            resolveServer = { MoshBootstrapResult("127.0.0.1", server.port, TEST_KEY) },
            startupCommand = "",
            initialPowerState = MoshPowerState.FOREGROUND,
            timings = timings,
            clockMs = clock::get,
        )
        transport = connected
        connected.start(80, 24, listener)
        server.awaitFirst()
        server.send(0, 1, screen("hello"))
        await { listener.output.endsWith("hello") }
        advance(ACK_DELAY_MS)
        await { server.received.last().instruction.ackNum == 1L }
        await { connected.statusFlow.value.state == MoshConnectionState.CONNECTED }
        sendAndAwaitProcessed(connected) { server.send(1, 2) }
        return connected
    }

    private fun assertNoPacketsSent(steps: Int = 5, stepMs: Long = 3_000L, during: () -> Unit = {}) {
        val active = checkNotNull(transport)
        awaitQuiescent(active)
        val beforeServer = server.received.size
        val beforeTransmitted = active.transmittedPacketCountForTest
        during()
        repeat(steps) {
            advance(stepMs)
            awaitQuiescent(active)
        }
        assertEquals(0L, active.transmittedPacketCountForTest - beforeTransmitted)
        assertEquals(0, server.received.size - beforeServer)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_sendsNothingWhileIdle() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        // Well past the 3-second foreground heartbeat.
        assertNoPacketsSent(steps = 5, stepMs = 3_000L)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_sendsNothingOverManyHeartbeats() {
        val transport = connected(MoshTimings(heartbeatMs = 500))
        repeat(4) {
            val before = server.received.size
            advance(500L)
            await { server.received.size > before }
        }
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        awaitQuiescent(transport)
        assertNoPacketsSent(steps = 10, stepMs = 500L)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_showsWhatArrivesWithoutAnswering() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        assertNoPacketsSent(steps = 5, stepMs = 1_000L) {
            server.send(2, 3, screen("passive"))
            await { listener.output.endsWith("passive") }
        }
    }

    /** Without acknowledgements, mosh-server starts every diff from the last acknowledged state. */
    @Test(timeout = TIMEOUT_MS)
    fun eco_showsOnlyTheFirstDiffFromTheAcknowledgedState() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        assertNoPacketsSent(steps = 5, stepMs = 1_000L) {
            sendAndAwaitProcessed(transport) { server.send(2, 3, screen("first")) }
            sendAndAwaitProcessed(transport) { server.send(2, 4, screen("second")) }
        }
        assertTrue(listener.output.endsWith("first"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun nat_showsOneDiffAfterEachKeepAlive() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_NAT_60S)
        awaitQuiescent(transport)
        sendAndAwaitProcessed(transport) { server.send(2, 3, screen("first")) }
        sendAndAwaitProcessed(transport) { server.send(2, 4, screen("[dropped]")) }

        val before = server.received.size
        advance(60_000L)
        await { server.received.size == before + 1 }
        assertEquals(3L, server.received.last().instruction.ackNum)
        assertNoPacketsSent(steps = 5, stepMs = 10_000L) {
            sendAndAwaitProcessed(transport) { server.send(3, 5, screen("second")) }
            sendAndAwaitProcessed(transport) { server.send(3, 6, screen("[dropped]")) }
        }
        assertTrue(listener.output.endsWith("firstsecond"))
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_doesNotAnswerAGapInTheRemoteStates() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        assertNoPacketsSent(steps = 5, stepMs = 1_000L) { sendDiffsWithLostBases(transport) }
    }

    @Test(timeout = TIMEOUT_MS)
    fun nat_doesNotAnswerAGapInTheRemoteStatesBeforeItsKeepAlive() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_NAT_60S)
        assertNoPacketsSent(steps = 5, stepMs = 10_000L) { sendDiffsWithLostBases(transport) }

        val before = server.received.size
        advance(10_000L)
        await { server.received.size == before + 1 }
        assertEquals(2L, server.received.last().instruction.ackNum)
    }

    private fun sendDiffsWithLostBases(active: MoshSspTransport) = repeat(5) { i ->
        sendAndAwaitProcessed(active) { server.send(10L + i, 11L + i, screen("lost")) }
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_ignoresNetworkChangesAndSyncRequests() {
        val transport = connected()
        val port = server.received.last().from
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        assertNoPacketsSent(steps = 5, stepMs = 1_000L) {
            transport.onNetworkChanged()
            transport.syncNow()
        }

        val before = server.received.size
        transport.setPowerState(MoshPowerState.FOREGROUND)
        await { server.received.size > before }
        assertNotEquals(port, server.received.last().from)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_acknowledgesWhatWasPendingAndStops() {
        val transport = connected()
        val before = server.received.size
        server.send(2, 3, screen("last"))
        await { listener.output.endsWith("last") }
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        await { server.received.size == before + 1 }
        assertNoPacketsSent(steps = 5, stepMs = 3_000L)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_stillSendsInputButGivesUpRepeatingIt() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        val before = server.received.size
        transport.write("x".encodeToByteArray(), 0, 1)
        advance(SEND_INTERVAL_MS)
        await { server.received.size == before + 1 }
        assertEquals(listOf(UserAction.Keystroke("x".encodeToByteArray())), server.received[before].actions)

        // Never acknowledged: the first copy and three retries, then silence.
        repeat(3) { retry ->
            advance(2_000L)
            await { server.received.size == before + 2 + retry }
        }
        assertNoPacketsSent(steps = 5, stepMs = 5_000L)
    }

    @Test(timeout = TIMEOUT_MS)
    fun foreground_synchronizesAtOnce() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        awaitQuiescent(transport)

        // With a frozen virtual clock, sending without advancing time proves immediate sync.
        val before = server.received.size
        transport.setPowerState(MoshPowerState.FOREGROUND)
        await { server.received.size > before }

        val sync = server.received[before]
        assertEquals(2L, sync.instruction.ackNum)
        // The server answers actions at once, and this one changes nothing.
        assertEquals(listOf(UserAction.Resize(80, 24)), sync.actions)
        assertEquals(MoshConnectionState.SYNCING, transport.statusFlow.value.state)
        assertFalse(transport.statusFlow.value.needsAttention)

        server.send(2, 3, screen("back"))
        await { transport.statusFlow.value.state == MoshConnectionState.CONNECTED }
        await { listener.output.endsWith("back") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun foreground_movesToAnotherPortWhenTheNetworkChanges() {
        val transport = connected()
        val port = server.received.last().from
        val before = server.received.size
        transport.onNetworkChanged()
        await { server.received.size > before }
        assertNotEquals(port, server.received[before].from)
        // And receives there.
        server.send(2, 3, screen("roamed"))
        await { listener.output.endsWith("roamed") }
    }

    @Test(timeout = TIMEOUT_MS)
    fun nat_sendsOnlyItsKeepAlive() {
        val transport = connected(MoshTimings(heartbeatMs = 3_000, natKeepAliveMs = 60_000))
        transport.setPowerState(MoshPowerState.BACKGROUND_NAT_60S)
        val before = server.received.size
        val beforeTransmitted = transport.transmittedPacketCountForTest
        server.send(2, 3, screen("data"))
        await { listener.output.endsWith("data") }

        // Quiet until the full NAT keep-alive interval elapses (not on the 3 s heartbeat).
        advance(59_999L)
        awaitQuiescent(transport)
        assertEquals(beforeTransmitted, transport.transmittedPacketCountForTest)
        assertEquals(before, server.received.size)

        advance(1L)
        await { server.received.size == before + 1 }
        // Which carries the acknowledgement.
        assertEquals(3L, server.received.last().instruction.ackNum)

        advance(60_000L)
        await { server.received.size == before + 2 }
    }

    @Test(timeout = TIMEOUT_MS)
    fun nat_isQuietForAMinuteByDefault() {
        assertEquals(60_000L, MoshTimings().natKeepAliveMs)
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_NAT_60S)
        awaitQuiescent(transport)
        val before = server.received.size
        val beforeTransmitted = transport.transmittedPacketCountForTest
        advance(59_999L)
        awaitQuiescent(transport)
        assertEquals(beforeTransmitted, transport.transmittedPacketCountForTest)
        assertEquals(before, server.received.size)

        advance(1L)
        await { server.received.size == before + 1 }
    }

    @Test(timeout = TIMEOUT_MS)
    fun always_keepsTheHeartbeat() {
        val transport = connected(MoshTimings(heartbeatMs = 3_000))
        transport.setPowerState(MoshPowerState.BACKGROUND_ALWAYS)
        repeat(4) {
            val before = server.received.size
            advance(3_000L)
            await { server.received.size > before }
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_clearsPeerTimestampWhenEnteringQuietState() {
        val transport = connected()
        // Server packet with empty diff sets peerTimestamp without scheduling an ack.
        sendAndAwaitProcessed(transport) { server.send(2, 2) }
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        awaitQuiescent(transport)
        val before = server.received.size
        transport.setPowerState(MoshPowerState.FOREGROUND)
        await { server.received.size > before }
        assertEquals(MoshPacket.NO_TIMESTAMP, server.received[before].packet.timestampReply)
    }

    @Test(timeout = TIMEOUT_MS)
    fun deepSleep_hopsPortAndDropsStalePeerTimestampOnWake() {
        val t = connected()
        val portBeforeSleep = server.received.last().from

        t.setPowerState(MoshPowerState.BACKGROUND_ECO)
        // Server sends a packet right before suspend while in BACKGROUND_ECO (sets peerTimestamp/lastHeardAt).
        server.send(2, 3, screen("pre-sleep"))
        await { listener.output.endsWith("pre-sleep") }

        // Simulate 2 minutes of Android deep sleep (CLOCK_BOOTTIME advances while wall/awake time does not).
        clock.addAndGet(120_000L)
        val before = server.received.size
        t.setPowerState(MoshPowerState.FOREGROUND)
        await { server.received.size > before }

        val sync = server.received[before]
        assertNotEquals("expected immediate NAT port hop after deep sleep", portBeforeSleep, sync.from)
        assertEquals(
            "expected stale pre-sleep peerTimestamp not to be echoed",
            MoshPacket.NO_TIMESTAMP,
            sync.packet.timestampReply,
        )
        assertEquals(MoshConnectionState.SYNCING, t.statusFlow.value.state)
        assertFalse(t.statusFlow.value.needsAttention)
    }

    @Test
    fun defaultClock_prefersElapsedRealtimeAndFallsBackWhenUnavailable() {
        var bootTime = 42_000L
        val nanoTime = 1_000L
        val onDevice = resolveDefaultMoshClock(
            elapsedRealtimeMs = { bootTime },
            nanoTimeMs = { nanoTime },
        )
        assertEquals(42_000L, onDevice())
        bootTime += 120_000L
        assertEquals(162_000L, onDevice())

        val onJvmStub = resolveDefaultMoshClock(
            elapsedRealtimeMs = { 0L },
            nanoTimeMs = { nanoTime },
        )
        assertEquals(1_000L, onJvmStub())

        val onThrowingStub = resolveDefaultMoshClock(
            elapsedRealtimeMs = { throw RuntimeException("not mocked") },
            nanoTimeMs = { nanoTime },
        )
        assertEquals(1_000L, onThrowingStub())
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val ACK_DELAY_MS = 100L
        const val SEND_INTERVAL_MS = 250L
    }
}
