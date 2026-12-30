package com.ivarna.akassh.core.vault

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshDirectStream
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.tunnel.JschForwarder
import com.ivarna.akassh.ui.screens.ForwardDraft
import com.ivarna.akassh.ui.screens.isNonLoopbackBind
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ServerSocketFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PortForwardValidationTest {

    @Test
    fun isLoopbackBindAddress_acceptsCanonicalLoopbackAndRejectsSpoofed127Hosts() {
        val loopback = listOf(
            "",
            "   ",
            "127.0.0.1",
            "127.0.0.2",
            "127.0.0.0",
            "127.255.255.254",
            "localhost",
            "LOCALHOST",
            "  LocalHost  ",
            "::1",
            "[::1]",
            "0:0:0:0:0:0:0:1",
            "[0:0:0:0:0:0:0:1]",
            "0000:0000:0000:0000:0000:0000:0000:0001",
            "0::1",
        )
        for (addr in loopback) {
            assertTrue("Expected loopback for '$addr'", PortForwardValidation.isLoopbackBindAddress(addr))
        }

        val nonLoopback = listOf(
            "127.example.com",
            "127.0.0.1.nip.io",
            "127.0.0.256",
            "127.0.1",
            "127.0.0.1.2",
            "127.+0.0.1",
            "127.01.0.1",
            "[127.0.0.1]",
            "[localhost]",
            "[::1",
            "::1]",
            ":::1",
            "::",
            "::2",
            "0.0.0.0",
            "*",
            "192.168.1.10",
            "10.0.0.1",
            "example.com",
        )
        for (addr in nonLoopback) {
            assertFalse("Expected non-loopback for '$addr'", PortForwardValidation.isLoopbackBindAddress(addr))
        }
    }

    @Test
    fun isNonLoopbackBind_isConsistentAcrossValidationAndImportDialog() {
        assertFalse(PortForwardValidation.isNonLoopbackBind("127.0.0.2", ForwardDirection.LOCAL))
        assertFalse(isNonLoopbackBind("127.0.0.2", ForwardDirection.LOCAL))
        assertFalse(PortForwardValidation.isNonLoopbackBind("[::1]", ForwardDirection.LOCAL))
        assertFalse(isNonLoopbackBind("[::1]", ForwardDirection.LOCAL))
        assertFalse(PortForwardValidation.isNonLoopbackBind("0:0:0:0:0:0:0:1", ForwardDirection.DYNAMIC))
        assertFalse(isNonLoopbackBind("0:0:0:0:0:0:0:1", ForwardDirection.DYNAMIC))
        assertFalse(PortForwardValidation.isNonLoopbackBind("", ForwardDirection.LOCAL))
        assertFalse(isNonLoopbackBind("", ForwardDirection.LOCAL))

        assertTrue(PortForwardValidation.isNonLoopbackBind("127.example.com", ForwardDirection.LOCAL))
        assertTrue(isNonLoopbackBind("127.example.com", ForwardDirection.LOCAL))
        assertTrue(PortForwardValidation.isNonLoopbackBind("", ForwardDirection.REMOTE))
        assertTrue(isNonLoopbackBind("", ForwardDirection.REMOTE))
        assertTrue(PortForwardValidation.isNonLoopbackBind("0.0.0.0", ForwardDirection.LOCAL))
        assertTrue(PortForwardValidation.isNonLoopbackBind("*", ForwardDirection.DYNAMIC))
    }

    @Test
    fun portValidation_distinguishesEphemeralListenFromTargetPorts() {
        assertTrue(PortForwardValidation.isValidPort(0, allowEphemeral = true))
        assertFalse(PortForwardValidation.isValidPort(0, allowEphemeral = false))
        assertTrue(PortForwardValidation.isValidPort(1, allowEphemeral = false))
        assertTrue(PortForwardValidation.isValidPort(65535, allowEphemeral = false))
        assertFalse(PortForwardValidation.isValidPort(-1, allowEphemeral = true))
        assertFalse(PortForwardValidation.isValidPort(65536, allowEphemeral = true))

        assertEquals(0, PortForwardValidation.parsePort("0", allowEphemeral = true))
        assertNull(PortForwardValidation.parsePort("0", allowEphemeral = false))
        assertNull(PortForwardValidation.parsePort("+80", allowEphemeral = false))
        assertEquals(8080, PortForwardValidation.parsePort("8080", allowEphemeral = false))

        assertTrue(PortForwardValidation.allowsEphemeralListenPort(ForwardDirection.LOCAL))
        assertTrue(PortForwardValidation.allowsEphemeralListenPort(ForwardDirection.DYNAMIC))
        assertFalse(PortForwardValidation.allowsEphemeralListenPort(ForwardDirection.REMOTE))
    }

    @Test
    fun sshConfigParser_acceptsEphemeralPortZeroForLocalAndDynamic_andRejectsForRemoteOrTargets() {
        val config = """
            Host app
              HostName app.example.com
              LocalForward 0 localhost:8080
              DynamicForward 0
              RemoteForward 0 localhost:3000
              LocalForward 9000 localhost:0
        """.trimIndent()

        val parsed = SshConfigParser.parse(config)
        val rules = parsed.entries.single().tunnels
        assertEquals(2, rules.size)
        assertEquals(ForwardDirection.LOCAL, rules[0].direction)
        assertEquals(0, rules[0].localPort)
        assertEquals(8080, rules[0].remotePort)
        assertEquals(ForwardDirection.DYNAMIC, rules[1].direction)
        assertEquals(0, rules[1].localPort)

        assertEquals(
            listOf(
                SshConfigWarning(5, "remoteforward", SshConfigWarning.Reason.INVALID_VALUE),
                SshConfigWarning(6, "localforward", SshConfigWarning.Reason.INVALID_VALUE),
            ),
            parsed.warnings,
        )
    }

    @Test
    fun forwardDraft_rejectsControlCharsEmbeddedPortAndMalformedBrackets() {
        val base = ForwardDraft(
            name = "test",
            hostId = "h1",
            direction = ForwardDirection.LOCAL,
            bindAddress = "127.0.0.1",
            localPort = "8080",
            socksPort = "1080",
            localHost = "127.0.0.1",
            remoteHost = "10.0.0.2",
            remotePort = "5432",
            autoStart = false,
        )

        assertNull(base.copy(bindAddress = "[::1]").check().bindAddress)
        assertNull(base.copy(bindAddress = "*").check().bindAddress)
        assertNull(base.copy(remoteHost = "2001:db8::1").check().remoteHost)
        assertNull(base.copy(remoteHost = "[2001:db8::1]").check().remoteHost)

        for (
            bad in listOf(
                "host:8080",
                "[::1",
                "::1]",
                "-bad",
                "bad\u0007host",
                "bad\u202Ehost",
                "bad\uDB40\uDC01host",
                "[fe80::1%\u202Eeth0]",
                "[fe80::1%\uDB40\uDC01eth0]",
                "a/b",
                "u@h",
            )
        ) {
            assertNotNull("Expected bindAddress error for '$bad'", base.copy(bindAddress = bad).check().bindAddress)
            assertNotNull("Expected remoteHost error for '$bad'", base.copy(remoteHost = bad).check().remoteHost)
        }
        // Wildcard "*" is only valid as a bind address, not as a target host.
        assertNotNull(base.copy(remoteHost = "*").check().remoteHost)
    }

    @Test
    fun jschForwarder_validatesListenAndTargetPortsAndAddressesViaSharedValidator() {
        val dummyHost = HostProfile(id = "h1", name = "h1", hostname = "example.com", username = "user")
        val dummyLease = object : SshSessionLease {
            override val hostProfile: HostProfile = dummyHost
            override val resolvedRemoteAddress: String = "127.0.0.1"
            override val isConnected: Boolean = true
            override fun setKeepAliveSeconds(seconds: Int) = Unit
            override fun openChannel(type: String): Channel = error("should fail validation before touching lease")
            override fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream =
                error("should fail validation before touching lease")
            override fun setPortForwardingL(
                bindAddress: String,
                lport: Int,
                host: String,
                rport: Int,
                serverSocketFactory: ServerSocketFactory?,
                connectTimeoutMs: Int,
            ): Int = error("should fail validation before touching lease")
            override fun delPortForwardingL(bindAddress: String, lport: Int) = Unit
            override fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int) =
                error("should fail validation before touching lease")
            override fun delPortForwardingR(bindAddress: String?, rport: Int) = Unit
            override fun close() = Unit
        }

        val badDynamicPort = PortForwardRule(
            id = "d-bad",
            name = "d-bad",
            hostId = "h1",
            direction = ForwardDirection.DYNAMIC,
            bindAddress = "127.0.0.1",
            localPort = 70000,
        )
        assertThrows(IllegalArgumentException::class.java) {
            JschForwarder.open(dummyLease, badDynamicPort, SshConnectOptions())
        }

        val badLocalHost = PortForwardRule(
            id = "l-bad-host",
            name = "l-bad-host",
            hostId = "h1",
            direction = ForwardDirection.LOCAL,
            bindAddress = "127.0.0.1",
            localPort = 0,
            remoteHost = "host:8080",
            remotePort = 80,
        )
        assertThrows(IllegalArgumentException::class.java) {
            JschForwarder.open(dummyLease, badLocalHost, SshConnectOptions())
        }

        assertEquals("127.0.0.1", PortForwardValidation.normalizeBindAddress("", ForwardDirection.LOCAL))
        assertEquals("127.0.0.1", PortForwardValidation.normalizeBindAddress("   ", ForwardDirection.DYNAMIC))
        assertNull(PortForwardValidation.normalizeBindAddress("", ForwardDirection.REMOTE))
        assertEquals("0.0.0.0", PortForwardValidation.normalizeBindAddress("*", ForwardDirection.LOCAL))
        assertEquals("::1", PortForwardValidation.normalizeBindAddress("[::1]", ForwardDirection.LOCAL))
    }
}
