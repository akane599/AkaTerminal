package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.SoftwareAesGcmVaultCipher
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultCryptoException
import com.ivarna.akassh.core.vault.VaultLockedException
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.VaultState
import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Base64

class HostKeyVerifierTest {

    @get:Rule
    val folder = TemporaryFolder()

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
    fun otherKeyTypeOfAKnownHost_warnsAndReplacesAllPriorKeys() {
        store.entries += entry(firstKey)

        assertEquals(TrustOutcome.CHANGED_ACCEPTED, verify(rsaKey, "ssh-rsa"))

        assertEquals(
            HostKeyPrompt.ChangedHost("example.com:22", "ssh-rsa", fingerprint(firstKey), fingerprint(rsaKey)),
            interaction.hostKeyPrompts.single(),
        )
        assertEquals(listOf(entry(rsaKey, algorithm = "ssh-rsa")), store.entries)
        assertEquals(TrustOutcome.TRUSTED, verify(rsaKey, "ssh-rsa"))

        interaction.trust = false
        assertEquals(TrustOutcome.CHANGED_REJECTED, verify(firstKey))
    }

    @Test
    fun crossAlgorithmReplaceAndConnect_removesOldRsaKeyAtomicallyAndLeavesOnlyEd25519Trusted() = runBlocking {
        val vaultFile = File(folder.root, "cross-algo-vault.enc")
        val baseCipher = SoftwareAesGcmVaultCipher(ByteArray(32) { 7 })
        var encryptCount = 0
        val countingCipher = object : VaultCipher by baseCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray {
                encryptCount++
                return baseCipher.encrypt(plaintext)
            }
        }
        val vault = VaultRepository(vaultFile, countingCipher).also { it.unlock() }
        val otherHostEntry = entry(secondKey).copy(hostKeyId = "other.example.com:22")
        vault.save(entry(rsaKey, algorithm = "ssh-rsa"))
        vault.save(otherHostEntry)
        val vaultVerifier = HostKeyVerifier(vault, now = { 1234L })
        val vaultInteraction = FakeInteraction(trust = true)

        encryptCount = 0
        val outcome = vaultVerifier.verify("example.com", 22, "ssh-ed25519", firstKey, vaultInteraction)

        assertEquals(TrustOutcome.CHANGED_ACCEPTED, outcome)
        assertEquals(1, encryptCount)
        assertEquals(
            listOf(HostKeyPrompt.ChangedHost("example.com:22", "ssh-ed25519", fingerprint(rsaKey), fingerprint(firstKey))),
            vaultInteraction.hostKeyPrompts,
        )
        assertEquals(listOf(entry(firstKey)), vault.findAnyForHost("example.com:22"))
        assertEquals(listOf(otherHostEntry), vault.findAnyForHost("other.example.com:22"))

        val repo = TofuHostKeyRepository(vaultVerifier, "example.com", 22, vaultInteraction)
        assertEquals(listOf("ssh-ed25519"), repo.getHostKey("example.com:22", null).map { it.type })

        val reloaded = VaultRepository(vaultFile, baseCipher).also { it.unlock() }
        assertEquals(listOf(entry(firstKey)), reloaded.findAnyForHost("example.com:22"))

        vaultInteraction.trust = false
        assertEquals(TrustOutcome.TRUSTED, vaultVerifier.verify("example.com", 22, "ssh-ed25519", firstKey, vaultInteraction))
        assertEquals(TrustOutcome.CHANGED_REJECTED, vaultVerifier.verify("example.com", 22, "ssh-rsa", rsaKey, vaultInteraction))
    }

    @Test
    fun changedKey_showsTheOldKeyOfTheSameType() {
        store.entries += listOf(entry(rsaKey, algorithm = "ssh-rsa"), entry(firstKey))

        verify(secondKey)

        val prompt = interaction.hostKeyPrompts.single() as HostKeyPrompt.ChangedHost
        assertEquals(fingerprint(firstKey), prompt.oldFingerprintSha256)
        assertEquals(listOf(entry(secondKey)), store.entries)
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
    fun rsaAliasReplacement_cleansUpLegacyAliasesInSingleVaultPersist() = runBlocking {
        val otherRsaKey = blob("ssh-rsa", 4)
        val vaultFile = File(folder.root, "rsa-alias-vault.enc")
        val baseCipher = SoftwareAesGcmVaultCipher(ByteArray(32) { 9 })
        var encryptCount = 0
        var onEncrypt: () -> Unit = {}
        val hookedCipher = object : VaultCipher by baseCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray {
                encryptCount++
                onEncrypt()
                return baseCipher.encrypt(plaintext)
            }
        }
        val vault = VaultRepository(vaultFile, hookedCipher).also { it.unlock() }
        vault.save(entry(rsaKey, algorithm = "rsa-sha2-512"))
        vault.save(entry(rsaKey, algorithm = "rsa-sha2-256"))
        val vaultVerifier = HostKeyVerifier(vault, now = { 1234L })
        val vaultInteraction = FakeInteraction(trust = true)

        // Failing during persist must leave legacy entries intact.
        onEncrypt = { throw VaultCryptoException("simulated failure") }
        encryptCount = 0
        val failed = runCatching {
            vaultVerifier.verify("example.com", 22, "ssh-rsa", otherRsaKey, vaultInteraction)
        }.exceptionOrNull()
        assertTrue("expected VaultCryptoException, got $failed", failed is VaultCryptoException)
        assertEquals(1, encryptCount)
        assertEquals(setOf("rsa-sha2-512", "rsa-sha2-256"), vault.findAnyForHost("example.com:22").map { it.algorithm }.toSet())

        // Locking mid-write must still commit the single atomic replacement without leaving legacy aliases behind.
        onEncrypt = { vault.lock() }
        encryptCount = 0
        val outcome = vaultVerifier.verify("example.com", 22, "ssh-rsa", otherRsaKey, vaultInteraction)
        assertEquals(TrustOutcome.CHANGED_ACCEPTED, outcome)
        assertEquals(1, encryptCount)
        assertEquals(VaultState.Locked, vault.state.value)

        val reloaded = VaultRepository(vaultFile, baseCipher).also { it.unlock() }
        assertEquals(listOf(entry(otherRsaKey, algorithm = "ssh-rsa")), reloaded.findAnyForHost("example.com:22"))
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
    fun repository_midSessionRekey_usesCachedVerifiedKeyWhenVaultLocked_andRejectsChangedKey() = runBlocking {
        val vault = VaultRepository(
            File(folder.root, "rekey-lock-vault.enc"),
            SoftwareAesGcmVaultCipher(ByteArray(32) { 11 }),
        ).also { it.unlock() }
        val vaultVerifier = HostKeyVerifier(vault, now = { 1234L })
        val vaultInteraction = FakeInteraction(trust = true)
        val repository = TofuHostKeyRepository(vaultVerifier, "example.com", 22, vaultInteraction)

        assertEquals(HostKeyRepository.OK, repository.check("example.com:22", firstKey))

        vault.lock()

        val rekeyKeys = repository.getHostKey("example.com:22", null)
        assertEquals(listOf("ssh-ed25519"), rekeyKeys.map { it.type })
        assertEquals(0, repository.getHostKey("example.com:22", "ssh-rsa").size)
        assertEquals(HostKeyRepository.OK, repository.check("example.com:22", firstKey))
        assertEquals(HostKeyRepository.CHANGED, repository.check("example.com:22", secondKey))

        // Fresh connections must still fail closed when the vault is locked.
        val freshRepository = TofuHostKeyRepository(vaultVerifier, "example.com", 22, vaultInteraction)
        assertThrows(VaultLockedException::class.java) { freshRepository.getHostKey() }
        assertThrows(VaultLockedException::class.java) { freshRepository.getHostKey("example.com:22", null) }
        assertThrows(VaultLockedException::class.java) { freshRepository.check("example.com:22", firstKey) }
        Unit
    }

    @Test
    fun repository_lockedVault_proxyJumpNoArgGetHostKey_corruptStoredEntries_andNoOpMutators() = runBlocking {
        val vault = VaultRepository(
            File(folder.root, "rekey-proxyjump-vault.enc"),
            SoftwareAesGcmVaultCipher(ByteArray(32) { 19 }),
        ).also { it.unlock() }
        val vaultVerifier = HostKeyVerifier(vault, now = { 1234L })
        val vaultInteraction = FakeInteraction(trust = true)
        val repository = TofuHostKeyRepository(vaultVerifier, "example.com", 22, vaultInteraction)

        // ProxyJump connects over a loopback port, but TofuHostKeyRepository binds to example.com:22.
        assertEquals(HostKeyRepository.OK, repository.check("[127.0.0.1]:54321", firstKey))
        assertEquals("AkaSSH vault", repository.getKnownHostsRepositoryID())

        vault.lock()

        // No-arg getHostKey() and check() across a different loopback string still serve the cached verified key.
        assertEquals(listOf("ssh-ed25519"), repository.getHostKey().map { it.type })
        assertEquals(HostKeyRepository.OK, repository.check("[127.0.0.1]:54322", firstKey))
        assertEquals(HostKeyRepository.CHANGED, repository.check("[127.0.0.1]:54322", secondKey))

        // Corrupt stored known_hosts entries are skipped without breaking valid ones; add/remove are no-ops.
        store.entries += KnownHostEntry("example.com:22", "ssh-ed25519", "SHA256:bad", "!!!not-base64!!!", 1L)
        store.entries += KnownHostEntry("example.com:22", "ssh-ed25519", "SHA256:short", Base64.getEncoder().encodeToString(byteArrayOf(0, 1)), 2L)
        store.entries += entry(firstKey)
        val unverifiedRepo = TofuHostKeyRepository(verifier, "example.com", 22, interaction)
        assertEquals(listOf("ssh-ed25519"), unverifiedRepo.getHostKey().map { it.type })

        val snapshotBeforeMutators = store.entries.toList()
        unverifiedRepo.add(null, null)
        unverifiedRepo.remove("example.com:22", "ssh-ed25519")
        unverifiedRepo.remove("example.com:22", "ssh-ed25519", firstKey)
        assertEquals(snapshotBeforeMutators, store.entries)

        assertThrows(IllegalArgumentException::class.java) {
            unverifiedRepo.check("example.com:22", byteArrayOf(0, 1))
        }
        Unit
    }

    @Test
    fun keyType_isReadFromTheKey() {
        assertEquals("ssh-ed25519", keyTypeFromBlob(firstKey))
        assertThrows(IllegalArgumentException::class.java) { keyTypeFromBlob(byteArrayOf(0, 0)) }
        assertThrows(IllegalArgumentException::class.java) { keyTypeFromBlob(byteArrayOf(127, 0, 0, 0, 1)) }
    }

    @Test(timeout = 10_000)
    fun concurrentVerify_sameHostDifferentKeys_secondSeesChangedHostAndReplacesAtomically() = runBlocking {
        val vault = VaultRepository(
            File(folder.root, "conc007-vault.enc"),
            SoftwareAesGcmVaultCipher(ByteArray(32) { 17 }),
        ).also { it.unlock() }
        vault.save(entry(secondKey).copy(hostKeyId = "known.example.com:22"))
        val vaultVerifier = HostKeyVerifier(vault, now = { 1234L })

        val promptLock = Mutex()
        val prompts = mutableListOf<HostKeyPrompt>()
        val firstPromptShown = CompletableDeferred<Unit>()
        val allowFirstDecision = CompletableDeferred<Unit>()
        val interaction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = promptLock.withLock {
                prompts += prompt
                if (prompts.size == 1) {
                    firstPromptShown.complete(Unit)
                    allowFirstDecision.await()
                }
                true
            }

            override suspend fun promptPassword(hostLabel: String, username: String): String? = error("Unused")
            override suspend fun promptPassphrase(keyName: String): String? = error("Unused")
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? = error("Unused")
        }

        val first = async(Dispatchers.Default) {
            vaultVerifier.verify("example.com", 22, "ssh-ed25519", firstKey, interaction)
        }
        firstPromptShown.await()

        val secondDifferent = async(Dispatchers.Default) {
            vaultVerifier.verify("example.com", 22, "ssh-rsa", rsaKey, interaction)
        }
        // Give secondDifferent a moment to reach verification while first is paused in confirmHostKey.
        delay(50)

        // An already-known different host must not stall behind example.com's pending prompt.
        assertEquals(
            TrustOutcome.TRUSTED,
            vaultVerifier.verify("known.example.com", 22, "ssh-ed25519", secondKey, interaction),
        )

        allowFirstDecision.complete(Unit)
        assertEquals(TrustOutcome.NEW_ACCEPTED, first.await())
        assertEquals(TrustOutcome.CHANGED_ACCEPTED, secondDifferent.await())

        assertEquals(
            listOf(
                HostKeyPrompt.NewHost("example.com:22", "ssh-ed25519", fingerprint(firstKey)),
                HostKeyPrompt.ChangedHost("example.com:22", "ssh-rsa", fingerprint(firstKey), fingerprint(rsaKey)),
            ),
            prompts,
        )
        assertEquals(listOf(entry(rsaKey, algorithm = "ssh-rsa")), vault.findAnyForHost("example.com:22"))

        // Concurrent identical-key dials to a fresh host must prompt only once.
        val samePrompts = mutableListOf<HostKeyPrompt>()
        val sameShown = CompletableDeferred<Unit>()
        val sameRelease = CompletableDeferred<Unit>()
        val sameInteraction = object : SshInteraction {
            override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean {
                samePrompts += prompt
                sameShown.complete(Unit)
                sameRelease.await()
                return true
            }

            override suspend fun promptPassword(hostLabel: String, username: String): String? = error("Unused")
            override suspend fun promptPassphrase(keyName: String): String? = error("Unused")
            override suspend fun promptKeyboardInteractive(
                name: String,
                instruction: String,
                fields: List<KeyboardInteractiveField>,
            ): List<String>? = error("Unused")
        }
        val sameA = async(Dispatchers.Default) {
            vaultVerifier.verify("same.example.com", 22, "ssh-ed25519", firstKey, sameInteraction)
        }
        sameShown.await()
        val sameB = async(Dispatchers.Default) {
            vaultVerifier.verify("same.example.com", 22, "ssh-ed25519", firstKey, sameInteraction)
        }
        delay(50)
        sameRelease.complete(Unit)
        assertEquals(TrustOutcome.NEW_ACCEPTED, sameA.await())
        assertEquals(TrustOutcome.TRUSTED, sameB.await())
        assertEquals(1, samePrompts.size)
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
