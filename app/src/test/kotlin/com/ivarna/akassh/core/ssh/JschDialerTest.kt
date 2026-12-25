package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.jcraft.jsch.JSchException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class JschDialerTest {

    private class EmptyLookup(override val isUnlocked: Boolean) : HostLookup {
        override fun findHost(hostId: String): HostProfile? = null
        override fun findKey(keyId: String): SshKeyRecord? = null
    }

    private suspend fun failureOf(lookup: HostLookup): String? {
        val profile = host("a").copy(authMethod = AuthMethod.KEY, keyId = "k")
        try {
            JschDialer(HostKeyVerifier(FakeKnownHosts()))
                .dial(profile, lookup, FakeInteraction(), SshConnectOptions(), via = null)
        } catch (e: JSchException) {
            return e.message
        }
        fail("Connected without a key")
        return null
    }

    @Test
    fun `a locked vault isn't mistaken for a deleted key`() = runTest {
        assertEquals("Unlock the vault to use this SSH key", failureOf(EmptyLookup(isUnlocked = false)))
        assertEquals("The SSH key of a no longer exists", failureOf(EmptyLookup(isUnlocked = true)))
    }

    @Test(timeout = 10_000)
    fun `the socket tells when it is waiting and when something arrived`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val sockets = TrackingSocketFactory(connectTimeoutMs = 5_000)
            val socket = sockets.createSocket(server.inetAddress.hostAddress, server.localPort)
            val peer = server.accept()
            val input = sockets.getInputStream(socket)
            val start = System.nanoTime()
            assertFalse(sockets.isAwaitingData)

            var count = 0
            val reader = thread { count = input.read(ByteArray(8), 0, 8) }
            while (!sockets.isAwaitingData) Thread.sleep(1)
            assertTrue(sockets.lastReadAtNanos - start < 0)
            peer.getOutputStream().write(byteArrayOf(1, 2))
            reader.join()

            assertEquals(2, count)
            assertFalse(sockets.isAwaitingData)
            assertTrue(sockets.lastReadAtNanos - start > 0)

            // Cutting it off ends a read that would wait forever, and isn't taken for an answer.
            val readAt = sockets.lastReadAtNanos
            val blocked = thread { runCatching { input.read() } }
            while (!sockets.isAwaitingData) Thread.sleep(1)
            sockets.abort()
            blocked.join()
            assertEquals(readAt, sockets.lastReadAtNanos)
            peer.close()
        }
    }
}
