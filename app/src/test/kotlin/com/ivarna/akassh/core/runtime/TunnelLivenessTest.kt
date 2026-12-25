package com.ivarna.akassh.core.runtime

import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLease
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.tunnel.OpenForward
import com.ivarna.akassh.core.tunnel.TunnelManager
import com.ivarna.akassh.core.tunnel.TunnelStatus
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TunnelManager.refreshLiveness], which the runtime calls when connections may have been lost. */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelLivenessTest {

    private class Lease(private val fake: FakeLease) : SshSessionLease by fake {
        var isUp = true
        val closeCount get() = fake.closeCount
        override val isConnected: Boolean get() = isUp && fake.isConnected
    }

    private val leases = mutableListOf<Lease>()
    private val connector = object : SshConnector {
        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease = Lease(FakeLease(profile)).also { leases += it }

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = error("Not used by tunnels")
    }

    @Test
    fun `a lost connection fails its tunnel, frees the port and lowers the count`() = runTest {
        val counts = mutableListOf<Int>()
        val closed = mutableListOf<String>()
        val manager = TunnelManager(
            connector,
            { counts += it },
            { _, rule, _ -> OpenForward(rule.localPort) { closed += rule.id } },
            UnconfinedTestDispatcher(testScheduler),
        ) { 0L }
        val web = host("web")
        for (id in listOf("a", "b")) {
            val rule = PortForwardRule(id, id, "web", ForwardDirection.DYNAMIC, localPort = 1080)
            manager.startTunnel(rule, web, FakeLookup(web), FakeInteraction()).getOrThrow()
        }

        manager.refreshLiveness()
        assertEquals(2, manager.activeCount)

        leases.first().isUp = false
        manager.refreshLiveness()
        manager.refreshLiveness()

        val (lost, alive) = manager.activeTunnels.value
        assertEquals(TunnelStatus.ERROR to "Connection lost", lost.status to lost.errorMessage)
        assertEquals(TunnelStatus.ACTIVE, alive.status)
        assertEquals(listOf(1, 2, 1), counts)
        assertEquals(listOf("a"), closed)
        assertEquals(listOf(1, 0), leases.map { it.closeCount })

        // And it can be started again.
        assertTrue(manager.startTunnel(lost.rule, web, FakeLookup(web), FakeInteraction()).isSuccess)
        assertEquals(2, manager.activeCount)
    }
}
