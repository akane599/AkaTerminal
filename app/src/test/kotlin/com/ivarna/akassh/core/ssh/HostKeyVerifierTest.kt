package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.KnownHostEntry
import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64

class HostKeyVerifierTest {

    private val store = FakeKnownHosts()
    private val interaction = FakeInteraction()
    private val verifier = HostKeyVerifier(store, now = { 1234L })

    private val firstKey = blob("ssh-ed25519", 1)
    private val secondKey = blob("ssh-ed25519", 2)
    private val rsaKey = blob("ssh-rsa", 3)

    @Test
    fun firstConnection_asksAndRemembers() {
        assertEquals(TrustOutcome.NEW_ACCEPTED, verify(firstKey))

        assertEquals(
            listOf(HostKeyPrompt.NewHost("example.com:22", "ssh-ed25519", fingerprint(firstKey))),
            interaction.hostKeyPrompts,
        )
        assertEquals(listOf(entry(firstKey)), store.entries)
    }

    @Test
    fun rejectedNewHost_isNotRemembered() {
        interaction.trust = false

        assertEquals(TrustOutcome.NEW_REJECTED, verify(firstKey))

        assertTrue(store.entries.isEmpty())
    }

    @Test
    fun knownKey_isTrustedSilently() {
        store.entries += entry(firstKey)

        assertEquals(TrustOutcome.TRUSTED, verify(firstKey))

        assertTrue(interaction.hostKeyPrompts.isEmpty())
    }

    @Test
    fun changedKey_rejected_keepsTheOldKey() {
        store.entries += entry(firstKey)
        interaction.trust = false

        assertEquals(TrustOutcome.CHANGED_REJECTED, verify(secondKey))

        assertEquals(
            listOf(
                HostKeyPrompt.ChangedHost(
                    "example.com:22", "ssh-ed25519", fingerprint(firstKey), fingerprint(secondKey),
                ),
            ),
            interaction.hostKeyPrompts,
        )
        assertEquals(listOf(entry(firstKey)), store.entries)
    }

    @Test
    fun changedKey_accepted_replacesTheOldKey() {
        store.entries += entry(firstKey)

        assertEquals(TrustOutcome.CHANGED_ACCEPTED, verify(secondKey))
        assertEquals(listOf(entry(secondKey)), store.entries)

        interaction.trust = false
        assertEquals(TrustOutcome.TRUSTED, verify(secondKey))
        assertEquals(TrustOutcome.CHANGED_REJECTED, verify(firstKey))
    }

    @Test
    fun otherKeyTypeOfAKnownHost_warnsAndIsAddedToTheKnownOne() {
        store.entries += entry(firstKey)

        assertEquals(TrustOutcome.CHANGED_ACCEPTED, verify(rsaKey, "ssh-rsa"))

        assertEquals(
            HostKeyPrompt.ChangedHost("example.com:22", "ssh-rsa", fingerprint(firstKey), fingerprint(rsaKey)),
            interaction.hostKeyPrompts.single(),
        )
        assertEquals(TrustOutcome.TRUSTED, verify(firstKey))
        assertEquals(TrustOutcome.TRUSTED, verify(rsaKey, "ssh-rsa"))
    }

    @Test
    fun changedKey_showsTheOldKeyOfTheSameType() {
        store.entries += listOf(entry(rsaKey, algorithm = "ssh-rsa"), entry(firstKey))

        verify(secondKey)

        val prompt = interaction.hostKeyPrompts.single() as HostKeyPrompt.ChangedHost
        assertEquals(fingerprint(firstKey), prompt.oldFingerprintSha256)
    }

    @Test
    fun rsaKeyStoredUnderItsSignatureName_isTheSameKeyType() {
        val otherRsaKey = blob("ssh-rsa", 4)
        store.entries += entry(rsaKey, algorithm = "rsa-sha2-512")

        assertEquals(TrustOutcome.TRUSTED, verify(rsaKey, "ssh-rsa"))
        assertEquals(TrustOutcome.CHANGED_ACCEPTED, verify(otherRsaKey, "ssh-rsa"))

        assertEquals("the replaced key must not stay trusted", listOf(entry(otherRsaKey, algorithm = "ssh-rsa")), store.entries)
    }

    @Test
    fun hostKeyId_isCanonical() {
        verify(firstKey, hostname = "Example.COM ", port = 2222)
        verify(firstKey, hostname = "2001:DB8::1")
        verify(firstKey, hostname = "[2001:db8::1]", port = 2222)

        assertEquals(
            listOf("example.com:2222", "[2001:db8::1]:22", "[2001:db8::1]:2222"),
            interaction.hostKeyPrompts.map { it.hostKeyId },
        )
        assertEquals(TrustOutcome.TRUSTED, verify(firstKey, hostname = "[2001:db8::1]"))
    }

    @Test
    fun sameHostOnAnotherPort_isAnotherHost() {
        store.entries += entry(firstKey)

        assertEquals(TrustOutcome.NEW_ACCEPTED, verify(secondKey, port = 2222))
    }

    @Test
    fun repository_checksTheRealTargetWhateverJschIsConnectedTo() {
        val repository = TofuHostKeyRepository(verifier, "example.com", 22, interaction)

        assertEquals(HostKeyRepository.OK, repository.check("[127.0.0.1]:41234", firstKey))
        assertEquals(listOf(entry(firstKey)), store.entries)

        interaction.trust = false
        assertEquals(HostKeyRepository.CHANGED, repository.check("[127.0.0.1]:41234", secondKey))
        assertEquals(
            HostKeyRepository.NOT_INCLUDED,
            TofuHostKeyRepository(verifier, "other.example.com", 22, interaction).check("example.com:22", firstKey),
        )
    }

    @Test
    fun repository_offersTheStoredKeysToJsch() {
        store.entries += entry(firstKey)
        val repository = TofuHostKeyRepository(verifier, "example.com", 22, interaction)

        assertEquals(listOf("ssh-ed25519"), repository.getHostKey("example.com:22", null).map { it.type })
        assertEquals(0, repository.getHostKey("example.com:22", "ssh-rsa").size)
    }

    @Test
    fun keyType_isReadFromTheKey() {
        assertEquals("ssh-ed25519", keyTypeFromBlob(firstKey))
        assertThrows(IllegalArgumentException::class.java) { keyTypeFromBlob(byteArrayOf(0, 0)) }
        assertThrows(IllegalArgumentException::class.java) { keyTypeFromBlob(byteArrayOf(127, 0, 0, 0, 1)) }
    }

    private fun verify(
        key: ByteArray,
        algorithm: String = "ssh-ed25519",
        hostname: String = "example.com",
        port: Int = 22,
    ) = runBlocking { verifier.verify(hostname, port, algorithm, key, interaction) }

    private fun fingerprint(key: ByteArray) = CryptoBootstrap.sha256Fingerprint(key)

    private fun entry(key: ByteArray, algorithm: String = "ssh-ed25519") = KnownHostEntry(
        hostKeyId = "example.com:22",
        algorithm = algorithm,
        fingerprintSha256 = fingerprint(key),
        keyBase64 = Base64.getEncoder().encodeToString(key),
        trustedAt = 1234L,
    )

    private fun blob(type: String, fill: Byte): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run {
            writeInt(type.length)
            writeBytes(type)
            writeInt(32)
            write(ByteArray(32) { fill })
        }
        return bytes.toByteArray()
    }
}
