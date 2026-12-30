package com.ivarna.akassh.core.tunnel

import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLease
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class TunnelManagerTest {

    private val web = host("web", name = "Web server")
    private val db = host("db")
    private val connector = FakeConnector()
    private val forwarder = FakeForwarder()
    private val counts = mutableListOf<Int>()

    @Test
    fun `a started tunnel is listed with the port it got`() = runTest {
        val manager = manager()

        val tunnel = manager.start(rule("a", localPort = 0)).getOrThrow()

        val expected = ActiveTunnel(
            rule("a", localPort = 0), "Web server", TunnelStatus.ACTIVE, boundPort = 40_000, startedAtMs = NOW,
        )
        assertEquals(expected, tunnel)
        assertEquals(listOf(expected), manager.activeTunnels.value)
        assertEquals(1, manager.activeCount)
        assertEquals(listOf(1), counts)
    }

    @Test
    fun `tunnels stay off the connection the terminals use`() = runTest {
        val manager = manager()
        manager.start(rule("a"))
        manager.start(rule("b"))
        assertEquals(listOf(true, true), connector.options.map { it.isolated })
    }

    @Test
    fun `starting a running tunnel changes nothing`() = runTest {
        val manager = manager()
        val first = manager.start(rule("a")).getOrThrow()

        assertEquals(first, manager.start(rule("a")).getOrThrow())

        assertEquals(1, connector.leases.size)
        assertEquals(listOf(1), counts)
    }

    @Test
    fun `starting a tunnel that is still connecting doesn't connect again`() = runTest {
        val manager = manager()
        connector.gate = CompletableDeferred()
        val first = async { manager.start(rule("a")) }
        testScheduler.runCurrent()

        val second = manager.start(rule("a")).getOrThrow()
        assertEquals(TunnelStatus.STARTING, second.status)
        assertEquals(0, manager.activeCount)

        connector.gate?.complete(Unit)
        assertEquals(TunnelStatus.ACTIVE, first.await().getOrThrow().status)
        assertEquals(1, connector.leases.size)
    }

    @Test
    fun `stopping closes the forward before the connection`() = runTest {
        val manager = manager()
        manager.start(rule("a"))
        val lease = connector.leases.single()
        forwarder.onClose = { assertEquals(0, lease.closeCount) }

        manager.stopTunnel("a")
        manager.stopTunnel("a")

        assertEquals(listOf("a"), forwarder.closed)
        assertEquals(1, lease.closeCount)
        assertTrue(manager.activeTunnels.value.isEmpty())
        assertEquals(listOf(1, 0), counts)
    }

    @Test
    fun `a forward that can't be closed still releases the connection`() = runTest {
        val manager = manager()
        manager.start(rule("a"))
        forwarder.onClose = { throw IOException("The connection is gone") }

        manager.stopTunnel("a")

        assertEquals(1, connector.leases.single().closeCount)
        assertEquals(listOf(1, 0), counts)
    }

    @Test
    fun `the server's own words are cleaned up before they are shown`() = runTest {
        val manager = manager()
        forwarder.error = IOException("Session expired.\nType your password at \u202Egnp.exe" + "A".repeat(200_000))

        manager.start(rule("a"))

        val shown = manager.activeTunnels.value.single().errorMessage.orEmpty()
        assertTrue(shown, shown.startsWith("Session expired.Type your password at gnp.exeAAA"))
        assertEquals(256, shown.length)
    }

    @Test
    fun `a forward that fails releases the connection and can be retried`() = runTest {
        val manager = manager()
        forwarder.error = IOException("The port is taken")

        val result = manager.start(rule("a"))

        assertEquals("The port is taken", result.exceptionOrNull()?.message)
        val failed = manager.activeTunnels.value.single()
        assertEquals(TunnelStatus.ERROR, failed.status)
        assertEquals("The port is taken", failed.errorMessage)
        assertEquals(1, connector.leases.single().closeCount)
        assertTrue(counts.isEmpty())

        forwarder.error = null
        val retried = manager.start(rule("a")).getOrThrow()

        assertEquals(TunnelStatus.ACTIVE, retried.status)
        assertNull(retried.errorMessage)
        assertEquals(listOf(retried), manager.activeTunnels.value)
        assertEquals(listOf(1), counts)
    }

    @Test
    fun `a failed connection is reported, and stopping clears it`() = runTest {
        val manager = manager()
        connector.error = IOException("No route to host")

        assertTrue(manager.start(rule("a")).isFailure)
        assertEquals("No route to host", manager.activeTunnels.value.single().errorMessage)

        manager.stopTunnel("a")
        assertTrue(manager.activeTunnels.value.isEmpty())
    }

    @Test
    fun `a cancelled prompt fails the tunnel, not the caller`() = runTest {
        val manager = manager()
        connector.error = CancellationException("Dismissed")

        assertTrue(manager.start(rule("a")).exceptionOrNull() is IOException)
        assertEquals(TunnelStatus.ERROR, manager.activeTunnels.value.single().status)
    }

    @Test
    fun `stopping ends a start in progress`() = runTest {
        val manager = manager()
        connector.gate = CompletableDeferred()
        val start = async { manager.start(rule("a")) }
        testScheduler.runCurrent()

        manager.stopTunnel("a")

        assertTrue(start.await().isFailure)
        assertTrue(manager.activeTunnels.value.isEmpty())
        assertTrue(connector.leases.isEmpty())
        assertTrue(counts.isEmpty())
    }

    @Test
    fun `cancelling the caller while it connects leaves nothing behind`() = runTest {
        val manager = manager()
        connector.gate = CompletableDeferred()
        val start = launch { manager.start(rule("a")) }
        testScheduler.runCurrent()

        start.cancelAndJoin()

        assertTrue(manager.activeTunnels.value.isEmpty())
        connector.gate = null
        assertTrue(manager.start(rule("a")).isSuccess)
    }

    @Test
    fun `a tunnel whose connection was lost is started anew`() = runTest {
        val manager = manager()
        manager.start(rule("a"))
        connector.leases.single().isUp = false

        manager.start(rule("a")).getOrThrow()

        assertEquals(2, connector.leases.size)
        assertEquals(1, connector.leases.first().closeCount)
        assertEquals(0, connector.leases.last().closeCount)
        assertEquals(listOf("a"), forwarder.closed)
        assertEquals(1, manager.activeCount)
    }

    @Test
    fun `only the host's automatic rules start with it`() = runTest {
        val manager = manager()
        val rules = listOf(
            rule("a", isAutomatic = true),
            rule("b", isAutomatic = false),
            rule("c", hostId = "db", isAutomatic = true),
            rule("d", isAutomatic = true),
        )

        manager.startAutoTunnelsForHost(web, rules, FakeLookup(web, db), FakeInteraction())

        assertEquals(listOf("a", "d"), manager.activeTunnels.value.map { it.rule.id })
        assertEquals(listOf(1, 2), counts)
    }

    @Test
    fun `one failing automatic rule doesn't hold up the others`() = runTest {
        val manager = manager()
        forwarder.failingRules += "a"

        manager.startAutoTunnelsForHost(
            web,
            listOf(rule("a", isAutomatic = true), rule("b", isAutomatic = true)),
            FakeLookup(web),
            FakeInteraction(),
        )

        assertEquals(
            listOf(TunnelStatus.ERROR, TunnelStatus.ACTIVE),
            manager.activeTunnels.value.map { it.status },
        )
    }

    @Test
    fun `stopping a host's tunnels leaves the others alone`() = runTest {
        val manager = manager()
        manager.start(rule("a"))
        manager.start(rule("b", hostId = "db"), db)
        manager.start(rule("c"))

        manager.stopTunnelsForHost("web")

        assertEquals(listOf("b"), manager.activeTunnels.value.map { it.rule.id })
        assertEquals(listOf(1, 2, 3, 2, 1), counts)
    }

    @Test
    fun `stopping everything releases every connection`() = runTest {
        val manager = manager()
        manager.start(rule("a"))
        manager.start(rule("b", hostId = "db"), db)
        forwarder.error = IOException("Nope")
        manager.start(rule("c"))

        manager.stopAll()

        assertTrue(manager.activeTunnels.value.isEmpty())
        assertEquals(listOf(1, 1, 1), connector.leases.map { it.closeCount })
        assertEquals(listOf("a", "b"), forwarder.closed)
        assertEquals(0, counts.last())
    }

    @Test(timeout = 10_000)
    fun `stopping all tunnels closes healthy tunnels without waiting for a stalled forward close`() =
        runBlocking(Dispatchers.Default) {
        val stalledClosing = CountDownLatch(1)
        val unblockStalled = CountDownLatch(1)
        val healthyClosed = CountDownLatch(1)
        val blockingForwarder = TunnelForwarder { _, rule, _ ->
            OpenForward(rule.localPort) {
                if (rule.id == "stalled") {
                    stalledClosing.countDown()
                    unblockStalled.await(5, TimeUnit.SECONDS)
                } else {
                    healthyClosed.countDown()
                }
            }
        }
        val manager = TunnelManager(connector, { counts += it }, blockingForwarder, Dispatchers.IO) { NOW }
        manager.start(rule("stalled")).getOrThrow()
        manager.start(rule("healthy", hostId = "db", localPort = 8081), db).getOrThrow()

        val stopJob = launch { manager.stopAll() }
        try {
            assertTrue("stalled tunnel did not enter close", stalledClosing.await(2, TimeUnit.SECONDS))
            assertTrue(
                "healthy tunnel should close concurrently while stalled tunnel is blocked",
                healthyClosed.await(2, TimeUnit.SECONDS),
            )
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (connector.leases[1].closeCount == 0 && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(1, connector.leases[1].closeCount)
        } finally {
            unblockStalled.countDown()
            stopJob.join()
        }
        assertTrue(manager.activeTunnels.value.isEmpty())
        assertEquals(0, manager.activeCount)
    }

    @Test(timeout = 10_000)
    fun `stopping a host interrupts a stalled open and closes sibling tunnels concurrently`() =
        runBlocking(Dispatchers.Default) {
        val openStarted = CountDownLatch(1)
        val openInterrupted = AtomicBoolean(false)
        val unblockOpen = CountDownLatch(1)
        val healthyClosed = CountDownLatch(1)
        val blockingForwarder = TunnelForwarder { _, rule, _ ->
            if (rule.id == "opening") {
                openStarted.countDown()
                try {
                    unblockOpen.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    openInterrupted.set(true)
                }
                throw IOException("aborted")
            }
            OpenForward(rule.localPort) { healthyClosed.countDown() }
        }
        val manager = TunnelManager(connector, { counts += it }, blockingForwarder, Dispatchers.IO) { NOW }
        val startJob = launch { manager.start(rule("opening")) }
        assertTrue(openStarted.await(2, TimeUnit.SECONDS))
        manager.start(rule("healthy", localPort = 8081)).getOrThrow()

        val stopJob = launch { manager.stopTunnelsForHost("web") }
        try {
            assertTrue(
                "healthy sibling tunnel should close without blocking behind stalled open",
                healthyClosed.await(2, TimeUnit.SECONDS),
            )
            stopJob.join()
            assertTrue("stalled forwarder.open should be interrupted on stop", openInterrupted.get())
        } finally {
            unblockOpen.countDown()
            stopJob.join()
            startJob.join()
        }
        assertTrue(manager.activeTunnels.value.isEmpty())
    }

    private fun TestScope.manager() =
        TunnelManager(connector, { counts += it }, forwarder, UnconfinedTestDispatcher(testScheduler)) { NOW }

    private suspend fun TunnelManager.start(rule: PortForwardRule, host: HostProfile = web) =
        startTunnel(rule, host, FakeLookup(web, db), FakeInteraction())

    private fun rule(id: String, hostId: String = "web", localPort: Int = 8080, isAutomatic: Boolean = false) =
        PortForwardRule(
            id = id,
            name = id,
            hostId = hostId,
            direction = ForwardDirection.LOCAL,
            localPort = localPort,
            remotePort = 80,
            autoStartWithSession = isAutomatic,
        )

    private class TestLease(private val fake: FakeLease) : SshSessionLease by fake {
        var isUp = true
        val closeCount get() = fake.closeCount

        override val isConnected: Boolean get() = isUp && fake.isConnected
    }

    private class FakeConnector : SshConnector {
        val leases = mutableListOf<TestLease>()
        val options = mutableListOf<SshConnectOptions>()
        var gate: CompletableDeferred<Unit>? = null
        var error: Exception? = null

        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease {
            this.options += options
            gate?.await()
            error?.let { throw it }
            return TestLease(FakeLease(profile)).also { leases += it }
        }

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = error("Not used by tunnels")
    }

    private class FakeForwarder : TunnelForwarder {
        val closed = mutableListOf<String>()
        val failingRules = mutableSetOf<String>()
        var error: Exception? = null
        var onClose: () -> Unit = {}

        override fun open(lease: SshSessionLease, rule: PortForwardRule, options: SshConnectOptions): OpenForward {
            error?.let { throw it }
            if (rule.id in failingRules) throw IOException("${rule.id} fails")
            return OpenForward(if (rule.localPort == 0) 40_000 else rule.localPort) {
                onClose()
                closed += rule.id
            }
        }
    }

    private companion object {
        const val NOW = 1_234L
    }
}
