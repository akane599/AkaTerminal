package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.KnownHostsStore
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ServerSocketFactory
import java.io.IOException

internal fun host(id: String, jump: String? = null, name: String = id, keepAlive: Int? = null) = HostProfile(
    id = id,
    name = name,
    hostname = "$id.example.com",
    username = "akane",
    jumpHostId = jump,
    keepAliveSeconds = keepAlive,
)

internal class FakeLookup(vararg hosts: HostProfile) : HostLookup {
    val hosts = hosts.associateBy { it.id }.toMutableMap()

    override fun findHost(hostId: String): HostProfile? = hosts[hostId]

    override fun findKey(keyId: String): SshKeyRecord? = null
}

internal class FakeKnownHosts(vararg entries: KnownHostEntry) : KnownHostsStore {
    val entries = entries.toMutableList()

    override fun findAll(): List<KnownHostEntry> = entries.toList()

    override fun find(hostKeyId: String, algorithm: String): KnownHostEntry? =
        entries.firstOrNull { it.hostKeyId == hostKeyId && it.algorithm == algorithm }

    override fun findAnyForHost(hostKeyId: String): List<KnownHostEntry> =
        entries.filter { it.hostKeyId == hostKeyId }

    override suspend fun save(entry: KnownHostEntry) {
        entries.removeAll { it.hostKeyId == entry.hostKeyId && it.algorithm == entry.algorithm }
        entries += entry
    }

    override suspend fun replaceForHost(entry: KnownHostEntry) {
        entries.removeAll { it.hostKeyId == entry.hostKeyId }
        entries += entry
    }

    override suspend fun remove(hostKeyId: String, algorithm: String?) {
        entries.removeAll { it.hostKeyId == hostKeyId && (algorithm == null || it.algorithm == algorithm) }
    }
}

/** Answers host key prompts with [trust] and records them; nothing else may be asked. */
internal class FakeInteraction(var trust: Boolean = true) : SshInteraction {
    val hostKeyPrompts = mutableListOf<HostKeyPrompt>()

    override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean {
        hostKeyPrompts += prompt
        return trust
    }

    override suspend fun promptPassword(hostLabel: String, username: String): String? = error("Unexpected prompt")

    override suspend fun promptPassphrase(keyName: String): String? = error("Unexpected prompt")

    override suspend fun promptKeyboardInteractive(
        name: String,
        instruction: String,
        fields: List<KeyboardInteractiveField>,
    ): List<String>? = error("Unexpected prompt")
}

internal class FakeLease(override val hostProfile: HostProfile) : SshSessionLease {
    @Volatile
    var closeCount = 0

    override val resolvedRemoteAddress = "192.0.2.1"
    override val isConnected: Boolean get() = closeCount == 0

    override fun setKeepAliveSeconds(seconds: Int) = Unit

    override fun openChannel(type: String): Channel {
        if (closeCount > 0) throw IOException("SSH lease is closed")
        error("No real session")
    }

    override fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream {
        if (closeCount > 0) throw IOException("SSH lease is closed")
        error("No real session")
    }

    override fun setPortForwardingL(
        bindAddress: String,
        lport: Int,
        host: String,
        rport: Int,
        serverSocketFactory: ServerSocketFactory?,
        connectTimeoutMs: Int,
    ): Int {
        if (closeCount > 0) throw IOException("SSH lease is closed")
        error("No real session")
    }

    override fun delPortForwardingL(bindAddress: String, lport: Int) {
        if (closeCount > 0) throw IOException("SSH lease is closed")
        error("No real session")
    }

    override fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int) {
        if (closeCount > 0) throw IOException("SSH lease is closed")
        error("No real session")
    }

    override fun delPortForwardingR(bindAddress: String?, rport: Int) {
        if (closeCount > 0) throw IOException("SSH lease is closed")
        error("No real session")
    }

    @Synchronized
    override fun close() {
        closeCount++
    }
}
