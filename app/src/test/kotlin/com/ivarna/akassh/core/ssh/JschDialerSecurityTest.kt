package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.SshKeyManager
import com.ivarna.akassh.core.vault.SshKeyRecord
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
        assumeTrue(File(SSHD).canExecute())
        userKey = SshKeyManager.generateKey("user", KeyAlgorithm.ED25519)
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        servers.clear()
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
        val bastionLease = object : SshSessionLease {
            override val session = bastionLink.session
            override val hostProfile = bastion
            override val resolvedRemoteAddress = bastionLink.remoteAddress
            override val isConnected get() = bastionLink.isConnected
            override fun setKeepAliveSeconds(seconds: Int) = Unit
            override fun close() = bastionLink.disconnect()
        }

        try {
            var forwardsDuringPrompt: List<String>? = null
            val targetInteraction = object : SshInteraction {
                override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean {
                    forwardsDuringPrompt = bastionLease.session.portForwardingL.toList()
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
                bastionLease.session.portForwardingL.isEmpty(),
            )
        } finally {
            bastionLease.close()
        }
    }

    private fun startSshd(
        label: String,
        authorizedPublicKey: String,
        hostKeyPem: String = SshKeyManager.generateKey("$label-host", KeyAlgorithm.ED25519).privateKeyPem,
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
                """
                ListenAddress 127.0.0.1:$port
                HostKey $hostKeyFile
                AuthorizedKeysFile $authorizedFile
                AllowTcpForwarding yes
                PidFile none
                StrictModes no
                UsePAM no
                """.trimIndent() + "\n",
            )
        }
        val logFile = File(dir, "sshd.log")
        val process = ProcessBuilder(SSHD, "-D", "-e", "-f", configFile.path)
            .redirectErrorStream(true)
            .redirectOutput(logFile)
            .start()
        awaitTrue { runCatching { Socket("127.0.0.1", port).close() }.isSuccess || !process.isAlive }
        assumeTrue("sshd doesn't run without root here (${logFile.readText()})", process.isAlive)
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
