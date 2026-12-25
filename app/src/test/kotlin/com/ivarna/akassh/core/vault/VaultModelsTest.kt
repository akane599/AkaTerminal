package com.ivarna.akassh.core.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a log line or a crash report would show. */
class VaultModelsTest {

    private val host = HostProfile(
        id = "h1",
        name = "web",
        hostname = "example.com",
        username = "me",
        password = "hunter2",
        startupCommand = "TOKEN=hunter2 tmux",
    )
    private val key = SshKeyRecord(
        id = "k1",
        name = "laptop",
        algorithm = KeyAlgorithm.ED25519,
        publicKeyOpenSsh = "ssh-ed25519 AAAA",
        privateKeyPem = "-----BEGIN hunter2",
        passphrase = "hunter2",
        fingerprintSha256 = "SHA256:abc",
    )

    @Test
    fun `texts never contain secrets`() {
        val data = VaultData(hosts = listOf(host), keys = listOf(key))
        for (value in listOf(host, key, data, KeyImportResult.Ok(key), VaultState.Unlocked(data), listOf(host))) {
            assertFalse(value.toString(), "hunter2" in value.toString())
        }
    }

    @Test
    fun `texts still say what it is about`() {
        assertTrue("me@example.com" in host.toString() && "hasPassword=true" in host.toString())
        assertTrue("hasPassword=false" in host.copy(password = null).toString())
        assertTrue("SHA256:abc" in KeyImportResult.Ok(key).toString() && "hasPassphrase=true" in key.toString())
        assertEquals(
            "VaultData(version=1, hosts=1, keys=1, tunnels=0, knownHosts=0)",
            VaultData(hosts = listOf(host), keys = listOf(key)).toString(),
        )
    }
}
