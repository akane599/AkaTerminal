package com.ivarna.akassh.core.mosh

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MoshSspPowerTest {

    private val server = FakeMoshServer()
    private val listener = RecordingListener()
    private var transport: MoshSspTransport? = null

    @After
    fun tearDown() {
        transport?.close()
        server.close()
    }

    /** Connected, with everything acknowledged on both sides. */
    private fun connected(timings: MoshTimings = MoshTimings()): MoshSspTransport {
        val connected = server.transport(timings = timings)
        transport = connected
        connected.start(80, 24, listener)
        server.awaitFirst()
        server.send(0, 1, screen("hello"))
        await { server.received.last().instruction.ackNum == 1L }
        await { connected.statusFlow.value.state == MoshConnectionState.CONNECTED }
        server.send(1, 2)
        Thread.sleep(SETTLE_MS)
        return connected
    }

    private fun packetsWithin(ms: Long, during: () -> Unit = {}): Int {
        val before = server.received.size
        during()
        Thread.sleep(ms)
        return server.received.size - before
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_sendsNothingWhileIdle() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        // Longer than the real heartbeat.
        assertEquals(0, packetsWithin(4_000))
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_sendsNothingOverManyHeartbeats() {
        val transport = connected(MoshTimings(heartbeatMs = 50))
        assertTrue(packetsWithin(500) >= 4)
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        Thread.sleep(SETTLE_MS)
        assertEquals(0, packetsWithin(1_000))
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_showsWhatArrivesWithoutAnswering() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        val sent = packetsWithin(500) {
            server.send(2, 3, screen("passive"))
            await { listener.output.endsWith("passive") }
        }
        assertEquals(0, sent)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_ignoresNetworkChangesAndSyncRequests() {
        val transport = connected()
        val port = server.received.last().from
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        assertEquals(0, packetsWithin(500) {
            transport.onNetworkChanged()
            transport.syncNow()
        })

        transport.setPowerState(MoshPowerState.FOREGROUND)
        val before = server.received.size
        await { server.received.size > before || server.received.last().from != port }
        assertNotEquals(port, server.received.last().from)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_acknowledgesWhatWasPendingAndStops() {
        val transport = connected()
        val sent = packetsWithin(500) {
            server.send(2, 3, screen("last"))
            await { listener.output.endsWith("last") }
            transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        }
        assertTrue("$sent packets", sent <= 1)
    }

    @Test(timeout = TIMEOUT_MS)
    fun eco_stillSendsInputButGivesUpRepeatingIt() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        val before = server.received.size
        transport.write("x".encodeToByteArray(), 0, 1)
        await { server.received.size > before }
        assertEquals(listOf(UserAction.Keystroke("x".encodeToByteArray())), server.received[before].actions)

        // Never acknowledged: the first copy and three more, then silence.
        await { server.received.size == before + 4 }
        assertEquals(0, packetsWithin(2_000))
    }

    @Test(timeout = TIMEOUT_MS)
    fun foreground_synchronizesAtOnce() {
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        Thread.sleep(SETTLE_MS)

        val before = server.received.size
        val startedAt = System.nanoTime()
        transport.setPowerState(MoshPowerState.FOREGROUND)
        await { server.received.size > before }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("$elapsedMs ms", elapsedMs < 1_000)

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
        val transport = connected(MoshTimings(heartbeatMs = 50, natKeepAliveMs = 1_000))
        transport.setPowerState(MoshPowerState.BACKGROUND_NAT_60S)
        val sent = packetsWithin(2_500) { server.send(2, 3, screen("data")) }
        assertTrue("$sent packets", sent in 2..3)
        // Which carries the acknowledgement.
        assertEquals(3L, server.received.last().instruction.ackNum)
    }

    @Test(timeout = TIMEOUT_MS)
    fun nat_isQuietForAMinuteByDefault() {
        assertEquals(60_000L, MoshTimings().natKeepAliveMs)
        val transport = connected()
        transport.setPowerState(MoshPowerState.BACKGROUND_NAT_60S)
        assertEquals(0, packetsWithin(4_000))
    }

    @Test(timeout = TIMEOUT_MS)
    fun always_keepsTheHeartbeat() {
        val transport = connected(MoshTimings(heartbeatMs = 100))
        transport.setPowerState(MoshPowerState.BACKGROUND_ALWAYS)
        assertTrue(packetsWithin(1_000) >= 4)
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val SETTLE_MS = 300L
    }
}
