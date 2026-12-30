package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.RealServerTestGate
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.SshKeyManager
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.ivarna.akassh.core.vault.SoftwareAesGcmVaultCipher
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.canonicalHostKeyId
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.ServerSocketFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/** Security boundary integration tests for [JschDialer] against local sshd instances. */
class JschDialerSecurityTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val servers = mutableListOf<TestSshd>()
    private lateinit var userKey: SshKeyRecord

    @Before
    fun setUp() {
        RealServerTestGate.require(File(SSHD).canExecute(), "Missing executable $SSHD")
        userKey = SshKeyManager.generateKey("user", KeyAlgorithm.ED25519)
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        servers.clear()
    }

    @Test(timeout = TIMEOUT_MS)
    fun hostKeyRejected_failsHandshakeWithoutConnecting() = runBlocking {
        val server = startSshd("reject", userKey.publicKeyOpenSsh)
        val profile = profileFor("reject", server.port, userKey.id)
        val lookup = mapLookup(listOf(profile), listOf(userKey))
        val knownHosts = FakeKnownHosts()
        val interaction = FakeInteraction(trust = false)
        val dialer = JschDialer(HostKeyVerifier(knownHosts))

        val failure = runCatching {
            dialer.dial(profile, lookup, interaction, SshConnectOptions(), via = null)
        }.exceptionOrNull()

        assertTrue("expected JSchException when host key is rejected, got $failure", failure is JSchException)
        assertEquals(1, interaction.hostKeyPrompts.size)
        assertTrue(interaction.hostKeyPrompts.single() is HostKeyPrompt.NewHost)
        assertTrue("rejected host key must not be persisted", knownHosts.entries.isEmpty())
    }

    @Test(timeout = TIMEOUT_MS)
    fun changedHostKey_rejectedThenReplaced_againstRealSshd() = runBlocking {
        val server = startSshd("changed", userKey.publicKeyOpenSsh)
        val profile = profileFor("changed", server.port, userKey.id)
        val lookup = mapLookup(listOf(profile), listOf(userKey))
        val hostKeyId = canonicalHostKeyId("127.0.0.1", server.port)
        val staleEntry = KnownHostEntry(
            hostKeyId = hostKeyId,
            algorithm = "ssh-ed25519",
            fingerprintSha256 = "SHA256:stale-fingerprint",
            keyBase64 = "AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            trustedAt = 1L,
        )
        val knownHosts = FakeKnownHosts(staleEntry)
        val dialer = JschDialer(HostKeyVerifier(knownHosts))

        val rejectInteraction = FakeInteraction(trust = false)
        val rejected = runCatching {
            dialer.dial(profile, lookup, rejectInteraction, SshConnectOptions(), via = null)
        }.exceptionOrNull()

        assertTrue("expected JSchException when changed host key is rejected, got $rejected", rejected is JSchException)
        assertTrue(rejectInteraction.hostKeyPrompts.single() is HostKeyPrompt.ChangedHost)
        assertEquals("rejecting changed host key must keep previous entry", listOf(staleEntry), knownHosts.entries)

        val acceptInteraction = FakeInteraction(trust = true)
        val link = dialer.dial(profile, lookup, acceptInteraction, SshConnectOptions(), via = null)
        try {
            assertTrue(link.isConnected)
        } finally {
            link.disconnect()
        }
        assertTrue(acceptInteraction.hostKeyPrompts.single() is HostKeyPrompt.ChangedHost)
        assertEquals(1, knownHosts.entries.size)
        assertEquals(hostKeyId, knownHosts.entries.single().hostKeyId)
        assertFalse(
            "accepted replacement must overwrite stale fingerprint",
            knownHosts.entries.single().fingerprintSha256 == staleEntry.fingerprintSha256,
        )
    }

    @Test(timeout = TIMEOUT_MS)
    fun proxyJump_bindsTargetHostKeyAndClosesLoopbackListener() = runBlocking {
        val bastionServer = startSshd("bastion-bind", userKey.publicKeyOpenSsh)
        val targetServer = startSshd("target-bind", userKey.publicKeyOpenSsh)

        val bastion = profileFor("bastion", bastionServer.port, userKey.id)
        val target = profileFor("target", targetServer.port, userKey.id, jumpHostId = bastion.id)
        val lookup = mapLookup(listOf(bastion, target), listOf(userKey))
        val knownHosts = FakeKnownHosts()
        val dialer = JschDialer(HostKeyVerifier(knownHosts))

        val bastionLink = dialer.dial(bastion, lookup, FakeInteraction(trust = true), SshConnectOptions(), via = null)
        val bastionLease = leaseOf(bastion, bastionLink)

        try {
            // Rejected target host key must fail and leave no -L listener on the bastion.
            val rejected = runCatching {
                dialer.dial(target, lookup, FakeInteraction(trust = false), SshConnectOptions(), via = bastionLease)
            }.exceptionOrNull()
            assertTrue("expected JSchException on rejected target host key, got $rejected", rejected is JSchException)
            assertTrue("no leftover -L listener after failed dial", bastionLink.session.portForwardingL.isEmpty())

            // Accepted target must be recorded under the real target's canonicalHostKeyId, never an ephemeral port.
            val targetLink = dialer.dial(
                target,
                lookup,
                FakeInteraction(trust = true),
                SshConnectOptions(),
                via = bastionLease,
            )
            try {
                assertTrue(targetLink.isConnected)
            } finally {
                targetLink.disconnect()
            }
            assertTrue("no leftover -L listener after successful dial", bastionLink.session.portForwardingL.isEmpty())
            val expectedIds = setOf(
                canonicalHostKeyId("127.0.0.1", bastionServer.port),
                canonicalHostKeyId("127.0.0.1", targetServer.port),
            )
            assertEquals(expectedIds, knownHosts.entries.map { it.hostKeyId }.toSet())
        } finally {
            bastionLease.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun encryptedKey_promptsPassphraseAndHandlesCancellation() = runBlocking {
        val secret = "correct-horse-battery-staple"
        val encryptedKey = SshKeyManager.generateKey("enc", KeyAlgorithm.ED25519, passphrase = secret)
            .copy(passphrase = null)
        val server = startSshd("encrypted-key", encryptedKey.publicKeyOpenSsh)
        val profile = profileFor("encrypted-key", server.port, encryptedKey.id)
        val lookup = mapLookup(listOf(profile), listOf(encryptedKey))
        val knownHosts = FakeKnownHosts()
        val dialer = JschDialer(HostKeyVerifier(knownHosts))

        val promptedNames = mutableListOf<String>()
        var passphraseToReturn: String? = null
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = true
            override suspend fun promptPassword(hostLabel: String, username: String): String? = null
            override suspend fun promptPassphrase(keyName: String): String? {
                promptedNames += keyName
                return passphraseToReturn
            }
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? = null
        }

        val cancelled = runCatching {
            dialer.dial(profile, lookup, interaction, SshConnectOptions(), via = null)
        }.exceptionOrNull()
        assertTrue("returning null passphrase must throw SshAuthCancelledException, got $cancelled", cancelled is SshAuthCancelledException)
        assertEquals(listOf("enc"), promptedNames)

        passphraseToReturn = secret
        val link = dialer.dial(profile, lookup, interaction, SshConnectOptions(), via = null)
        try {
            assertTrue(link.isConnected)
        } finally {
            link.disconnect()
        }
        assertEquals(listOf("enc", "enc"), promptedNames)
    }

    @Test(timeout = TIMEOUT_MS)
    fun proxyJumpLoopbackForward_isClosedBeforeHostKeyPrompt() = runBlocking {
        val bastionServer = startSshd("bastion", userKey.publicKeyOpenSsh)
        val targetServer = startSshd("target", userKey.publicKeyOpenSsh)

        val bastion = profileFor("bastion", bastionServer.port, userKey.id)
        val target = profileFor("target", targetServer.port, userKey.id, jumpHostId = bastion.id)
        val lookup = mapLookup(listOf(bastion, target), listOf(userKey))
        val knownHosts = FakeKnownHosts()
        val dialer = JschDialer(HostKeyVerifier(knownHosts))

        val bastionLink = dialer.dial(bastion, lookup, FakeInteraction(trust = true), SshConnectOptions(), via = null)
        val bastionLease = leaseOf(bastion, bastionLink)

        try {
            var forwardsDuringPrompt: List<String>? = null
            val targetInteraction = object : SshInteraction {
                override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean {
                    forwardsDuringPrompt = bastionLink.session.portForwardingL.toList()
                    return true
                }

                override suspend fun promptPassword(hostLabel: String, username: String): String? = null
                override suspend fun promptPassphrase(keyName: String): String? = null
                override suspend fun promptKeyboardInteractive(
                    name: String,
                    instruction: String,
                    fields: List<KeyboardInteractiveField>,
                ): List<String>? = null
            }

            val targetLink = dialer.dial(target, lookup, targetInteraction, SshConnectOptions(), via = bastionLease)
            try {
                assertTrue("target session should connect through bastion", targetLink.isConnected)
            } finally {
                targetLink.disconnect()
            }

            assertTrue(
                "ProxyJump loopback forward must already be closed during host-key prompt, found: $forwardsDuringPrompt",
                forwardsDuringPrompt != null && forwardsDuringPrompt!!.isEmpty(),
            )
            assertTrue(
                "ProxyJump loopback forward must remain closed after connect",
                bastionLink.session.portForwardingL.isEmpty(),
            )
        } finally {
            bastionLease.close()
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun midSessionRekey_whileVaultLocked_keepsSessionAlive() = runBlocking {
        val server = startSshd("rekey-locked", userKey.publicKeyOpenSsh, extraConfig = "RekeyLimit default 1")
        val profile = profileFor("rekey-locked", server.port, userKey.id)
        val lookup = mapLookup(listOf(profile), listOf(userKey))
        val vault = VaultRepository(
            File(temp.root, "rekey-vault.enc"),
            SoftwareAesGcmVaultCipher(ByteArray(32) { 13 }),
        ).also { it.unlock() }
        val dialer = JschDialer(HostKeyVerifier(vault))

        val link = dialer.dial(profile, lookup, FakeInteraction(trust = true), SshConnectOptions(), via = null)
        try {
            assertTrue(link.isConnected)
            vault.lock()

            // Trigger both client-initiated rekey and wait past server RekeyLimit default 1s.
            link.session.rekey()
            Thread.sleep(2_200)

            assertTrue("session must remain connected after mid-session rekey while vault is locked", link.isConnected)
            val exec = link.session.openChannel("exec") as ChannelExec
            try {
                exec.setCommand("true")
                exec.connect(5_000)
                awaitTrue { exec.isClosed }
                assertEquals(0, exec.exitStatus)
            } finally {
                exec.disconnect()
            }
        } finally {
            link.disconnect()
        }
    }

    private fun startSshd(
        label: String,
        authorizedPublicKey: String,
        hostKeyPem: String = SshKeyManager.generateKey("$label-host", KeyAlgorithm.ED25519).privateKeyPem,
        extraConfig: String = "",
    ): TestSshd {
        val dir = temp.newFolder(label)
        val hostKeyFile = File(dir, "host_key").apply {
            writeText(hostKeyPem)
            Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        val authorizedFile = File(dir, "authorized_keys").apply {
            writeText(authorizedPublicKey.trim() + "\n")
        }
        val port = ServerSocket(0).use { it.localPort }
        val configFile = File(dir, "sshd_config").apply {
            writeText(
                buildString {
                    appendLine("ListenAddress 127.0.0.1:$port")
                    appendLine("HostKey $hostKeyFile")
                    appendLine("AuthorizedKeysFile $authorizedFile")
                    appendLine("AllowTcpForwarding yes")
                    appendLine("PidFile none")
                    appendLine("StrictModes no")
                    appendLine("UsePAM no")
                    if (extraConfig.isNotBlank()) appendLine(extraConfig)
                },
            )
        }
        val logFile = File(dir, "sshd.log")
        val process = ProcessBuilder(SSHD, "-D", "-e", "-f", configFile.path)
            .redirectErrorStream(true)
            .redirectOutput(logFile)
            .start()
        awaitTrue { runCatching { Socket("127.0.0.1", port).close() }.isSuccess || !process.isAlive }
        RealServerTestGate.require(
            process.isAlive,
            if (process.isAlive) "" else "sshd doesn't run without root here (${logFile.readText().trim()})",
        )
        return TestSshd(port, process).also { servers += it }
    }

    private fun profileFor(
        id: String,
        port: Int,
        keyId: String,
        jumpHostId: String? = null,
    ) = HostProfile(
        id = id,
        name = id,
        hostname = "127.0.0.1",
        port = port,
        username = System.getProperty("user.name").orEmpty(),
        authMethod = AuthMethod.KEY,
        keyId = keyId,
        jumpHostId = jumpHostId,
    )

    private fun mapLookup(hosts: List<HostProfile>, keys: List<SshKeyRecord>): HostLookup {
        val hostMap = hosts.associateBy { it.id }
        val keyMap = keys.associateBy { it.id }
        return object : HostLookup {
            override fun findHost(hostId: String): HostProfile? = hostMap[hostId]
            override fun findKey(keyId: String): SshKeyRecord? = keyMap[keyId]
        }
    }

    private fun leaseOf(profile: HostProfile, link: SshLink): SshSessionLease = object : SshSessionLease {
        private val closed = AtomicBoolean()
        override val hostProfile = profile
        override val resolvedRemoteAddress = link.remoteAddress
        override val isConnected get() = !closed.get() && link.isConnected
        override fun setKeepAliveSeconds(seconds: Int) = Unit
        override fun openChannel(type: String): Channel {
            if (closed.get()) throw IOException("SSH lease is closed")
            return link.session.openChannel(type)
        }
        override fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream {
            if (closed.get()) throw IOException("SSH lease is closed")
            error("Unused in test")
        }
        override fun setPortForwardingL(
            bindAddress: String,
            lport: Int,
            host: String,
            rport: Int,
            serverSocketFactory: ServerSocketFactory?,
            connectTimeoutMs: Int,
        ): Int {
            if (closed.get()) throw IOException("SSH lease is closed")
            return if (serverSocketFactory != null || connectTimeoutMs > 0) {
                link.session.setPortForwardingL(bindAddress, lport, host, rport, serverSocketFactory, connectTimeoutMs)
            } else {
                link.session.setPortForwardingL(bindAddress, lport, host, rport)
            }
        }
        override fun delPortForwardingL(bindAddress: String, lport: Int) {
            if (closed.get()) throw IOException("SSH lease is closed")
            link.session.delPortForwardingL(bindAddress, lport)
        }
        override fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int) {
            if (closed.get()) throw IOException("SSH lease is closed")
            link.session.setPortForwardingR(bindAddress, rport, host, lport)
        }
        override fun delPortForwardingR(bindAddress: String?, rport: Int) {
            if (closed.get()) throw IOException("SSH lease is closed")
            link.session.delPortForwardingR(bindAddress, rport)
        }
        override fun close() {
            if (closed.compareAndSet(false, true)) link.disconnect()
        }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < end) { "Timed out waiting for sshd" }
            Thread.sleep(10)
        }
    }

    private class TestSshd(val port: Int, private val process: Process) : Closeable {
        override fun close() {
            process.destroy()
            process.waitFor(2, TimeUnit.SECONDS)
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private companion object {
        const val SSHD = "/usr/sbin/sshd"
        const val TIMEOUT_MS = 30_000L
    }
}
