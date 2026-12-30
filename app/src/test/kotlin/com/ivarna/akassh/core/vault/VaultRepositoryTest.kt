package com.ivarna.akassh.core.vault

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class VaultRepositoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val cipher = SoftwareAesGcmVaultCipher(ByteArray(32) { 1 })
    private lateinit var file: File

    @Before
    fun setUp() {
        // The directory doesn't exist yet, as on a fresh install.
        file = File(folder.root, "vault/vault.enc")
    }

    private fun repository(cipher: VaultCipher = this.cipher) = VaultRepository(file, cipher)

    private suspend fun unlocked(cipher: VaultCipher = this.cipher) = repository(cipher).also { it.unlock() }

    private fun VaultRepository.data() = (state.value as VaultState.Unlocked).data

    private fun host(id: String, jump: String? = null, key: String? = null) =
        HostProfile(id = id, name = id, hostname = "$id.example", username = "me", jumpHostId = jump, keyId = key)

    private fun key(id: String) = SshKeyRecord(
        id = id,
        name = id,
        algorithm = KeyAlgorithm.ED25519,
        publicKeyOpenSsh = "ssh-ed25519 AAAA $id",
        privateKeyPem = "PRIVATE-$id",
        fingerprintSha256 = "SHA256:$id",
    )

    private fun tunnel(id: String, hostId: String) =
        PortForwardRule(id = id, name = id, hostId = hostId, direction = ForwardDirection.LOCAL, localPort = 8080)

    private fun known(host: String, algorithm: String, fingerprint: String = "SHA256:a") =
        KnownHostEntry(host, algorithm, fingerprint, keyBase64 = "AAAA")

    private suspend inline fun <reified T : Throwable> assertFails(crossinline block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            assertTrue("expected ${T::class.simpleName}, got $e", e is T)
            return
        }
        fail("expected ${T::class.simpleName}")
    }

    /** Runs [duringEncrypt] while a write is under way. */
    private inner class HookedCipher(var duringEncrypt: () -> Unit = {}) : VaultCipher by cipher {
        override fun encrypt(plaintext: ByteArray): ByteArray {
            duringEncrypt()
            return cipher.encrypt(plaintext)
        }
    }

    @Test
    fun unlock_withoutAFile_isAnEmptyVault() = runTest {
        val repository = repository()
        assertEquals(VaultState.Locked, repository.state.value)
        assertEquals(VaultState.Unlocked(VaultData()), repository.unlock())
        assertFalse(file.exists())
    }

    @Test
    fun changes_surviveInANewInstance_encrypted() = runTest {
        val repository = unlocked()
        repository.upsertHost(host("a").copy(password = "hunter2"))
        repository.upsertKey(key("k"))
        repository.upsertTunnel(tunnel("t", "a"))
        repository.save(known("a.example:22", "ssh-ed25519"))

        assertEquals(repository.data(), unlocked().data())
        val onDisk = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(onDisk.contains("hunter2") || onDisk.contains("PRIVATE"))
        assertEquals(listOf("vault.enc"), file.parentFile?.list()?.toList())
    }

    @Test
    fun upsert_replacesInPlace_andDeleteRemoves() = runTest {
        val repository = unlocked()
        repository.upsertHost(host("a"))
        repository.upsertHost(host("b"))
        repository.upsertHost(host("a").copy(name = "renamed"))
        assertEquals(listOf("renamed", "b"), repository.data().hosts.map { it.name })

        repository.upsertTunnel(tunnel("t", "a"))
        repository.upsertTunnel(tunnel("t", "a").copy(localPort = 9090))
        assertEquals(listOf(9090), repository.data().tunnels.map { it.localPort })
        repository.deleteTunnel("t")
        assertTrue(repository.data().tunnels.isEmpty())
    }

    @Test
    fun deleteHost_removesItsTunnels_andUnlinksJumps() = runTest {
        val repository = unlocked()
        repository.importHostsAndTunnels(
            hosts = listOf(host("bastion"), host("db", jump = "bastion"), host("web", jump = "db")),
            tunnels = listOf(tunnel("t1", "bastion"), tunnel("t2", "db")),
        )
        repository.deleteHost("bastion")

        assertEquals(listOf(host("db"), host("web", jump = "db")), repository.data().hosts)
        assertEquals(listOf("t2"), repository.data().tunnels.map { it.id })
        assertEquals(repository.data(), unlocked().data())
    }

    @Test
    fun deleteKey_unlinksHosts() = runTest {
        val repository = unlocked()
        repository.upsertKey(key("k1"))
        repository.upsertKey(key("k2"))
        repository.upsertHost(host("a", key = "k1"))
        repository.upsertHost(host("b", key = "k2"))
        repository.deleteKey("k1")

        assertEquals(listOf(null, "k2"), repository.data().hosts.map { it.keyId })
        assertEquals(listOf("k2"), repository.data().keys.map { it.id })
    }

    @Test
    fun markHostConnected_changesOnlyThatHost() = runTest {
        val repository = unlocked()
        repository.importHostsAndTunnels(listOf(host("a"), host("b")), emptyList())
        repository.markHostConnected("b", 1234L)
        repository.markHostConnected("missing", 99L)
        assertEquals(listOf(0L, 1234L), repository.data().hosts.map { it.lastConnectedAt })
    }

    @Test
    fun import_replacesSameIds_andKeepsTheRest() = runTest {
        val repository = unlocked()
        repository.upsertHost(host("a"))
        repository.upsertHost(host("b"))
        repository.importHostsAndTunnels(
            listOf(host("b").copy(port = 2222), host("c")),
            listOf(tunnel("t", "c")),
        )
        assertEquals(listOf("a" to 22, "b" to 2222, "c" to 22), repository.data().hosts.map { it.id to it.port })
        assertEquals(listOf("t"), repository.data().tunnels.map { it.id })
    }

    @Test
    fun importHostsAndTunnels_runsLinearMergeOffCallerThread() = runBlocking {
        val callerThreadRef = AtomicReference<Thread>()
        val ioThreadRef = AtomicReference<Thread>()
        val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, "vault-caller-test").also(callerThreadRef::set) }
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "vault-io-test").also(ioThreadRef::set) }
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val encryptEntered = CountDownLatch(1)
        val allowEncryptFinish = CountDownLatch(1)
        val encryptThread = AtomicReference<Thread>()
        val probeThread = AtomicReference<Thread>()
        val pauseNs = AtomicLong(0L)
        try {
            val hooked = HookedCipher()
            val repository = VaultRepository(file, hooked, ioDispatcher = ioDispatcher)
            repository.unlock()
            repository.upsertHost(host("existing"))

            val hosts = List(200) { host("h$it") } + host("existing").copy(port = 2222)
            val tunnels = List(15_000) { tunnel("t$it", "h${it % 200}") }

            hooked.duringEncrypt = {
                encryptThread.set(Thread.currentThread())
                val pauseStart = System.nanoTime()
                encryptEntered.countDown()
                assertTrue("Timed out waiting to resume encrypt", allowEncryptFinish.await(10, TimeUnit.SECONDS))
                pauseNs.set(System.nanoTime() - pauseStart)
            }

            val totalStartNs = System.nanoTime()
            val importJob = launch(callerDispatcher) {
                repository.importHostsAndTunnels(hosts, tunnels)
            }

            // Wait deterministically until importHostsAndTunnels is inside cipher.encrypt on ioDispatcher.
            assertTrue("Expected importHostsAndTunnels to reach cipher.encrypt on ioDispatcher", encryptEntered.await(10, TimeUnit.SECONDS))

            // While encrypt is blocked on ioDispatcher, a probe coroutine on the single-threaded
            // callerDispatcher must execute freely to completion.
            val probeJob = launch(callerDispatcher) {
                probeThread.set(Thread.currentThread())
            }
            withTimeout(5_000L) { probeJob.join() }

            allowEncryptFinish.countDown()
            withTimeout(15_000L) { importJob.join() }
            val activeMs = ((System.nanoTime() - totalStartNs) - pauseNs.get()).coerceAtLeast(0L) / 1_000_000L

            assertTrue("Expected encrypt to run on ioDispatcher thread", encryptThread.get() === ioThreadRef.get())
            assertTrue("Expected probe to run on callerDispatcher thread", probeThread.get() === callerThreadRef.get())
            assertTrue("Expected encrypt and caller threads to be distinct", encryptThread.get() !== probeThread.get())
            assertEquals(201, repository.data().hosts.size)
            assertEquals("existing" to 2222, repository.data().hosts.first().let { it.id to it.port })
            assertEquals(15_000, repository.data().tunnels.size)
            assertTrue("Expected O(N+M) import (< 10000 ms active time), took ${activeMs}ms", activeMs < 10_000)
        } finally {
            allowEncryptFinish.countDown()
            callerDispatcher.close()
            ioDispatcher.close()
            callerExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun knownHosts_areKeyedByHostAndAlgorithm() = runTest {
        val repository = unlocked()
        repository.save(known("h:22", "ssh-ed25519", "SHA256:old"))
        repository.save(known("h:22", "ssh-rsa"))
        repository.save(known("h:2222", "ssh-ed25519"))
        repository.save(known("h:22", "ssh-ed25519", "SHA256:new"))

        assertEquals(3, repository.findAll().size)
        assertEquals("SHA256:new", repository.find("h:22", "ssh-ed25519")?.fingerprintSha256)
        assertNull(repository.find("h:22", "ecdsa-sha2-nistp256"))
        assertEquals(listOf("ssh-ed25519", "ssh-rsa"), repository.findAnyForHost("h:22").map { it.algorithm })

        repository.remove("h:22", "ssh-rsa")
        assertEquals(2, repository.findAll().size)
        repository.remove("h:22")
        assertEquals(listOf("h:2222"), repository.findAll().map { it.hostKeyId })
    }

    @Test
    fun replaceForHost_replacesAllAlgorithmsInOneWrite_andKeepsOtherHosts() = runTest {
        var encryptCount = 0
        val hooked = HookedCipher { encryptCount++ }
        val repository = unlocked(hooked)
        repository.save(known("h:22", "ssh-rsa", "SHA256:rsa"))
        repository.save(known("h:22", "rsa-sha2-512", "SHA256:rsa512"))
        repository.save(known("h:22", "ecdsa-sha2-nistp256", "SHA256:ecdsa"))
        repository.save(known("other:22", "ssh-ed25519", "SHA256:other"))

        encryptCount = 0
        val replacement = known("h:22", "ssh-ed25519", "SHA256:new")
        repository.replaceForHost(replacement)

        assertEquals(1, encryptCount)
        assertEquals(listOf(replacement), repository.findAnyForHost("h:22"))
        assertEquals(listOf(known("other:22", "ssh-ed25519", "SHA256:other")), repository.findAnyForHost("other:22"))
        assertEquals(repository.data(), unlocked().data())
    }

    @Test
    fun replaceForHost_whenLockedOrFailing_throwsAndLeavesEntriesIntact() = runTest {
        val hooked = HookedCipher()
        val repository = unlocked(hooked)
        val initial = known("h:22", "rsa-sha2-512", "SHA256:old")
        repository.save(initial)
        val before = file.readBytes()

        hooked.duringEncrypt = { throw VaultCryptoException("keystore error") }
        assertFails<VaultCryptoException> { repository.replaceForHost(known("h:22", "ssh-ed25519", "SHA256:new")) }
        assertEquals(listOf(initial), repository.findAnyForHost("h:22"))
        assertArrayEquals(before, file.readBytes())

        hooked.duringEncrypt = {}
        repository.lock()
        assertFails<VaultLockedException> { repository.replaceForHost(known("h:22", "ssh-ed25519", "SHA256:new")) }
        assertEquals(listOf(initial), unlocked().findAnyForHost("h:22"))
    }

    @Test
    fun clearKnownHosts_removesAllEntriesInOneWrite_andKeepsOtherVaultData() = runTest {
        var encryptCount = 0
        val hooked = HookedCipher { encryptCount++ }
        val repository = unlocked(hooked)
        repository.upsertHost(host("a"))
        repository.upsertKey(key("k"))
        repository.upsertTunnel(tunnel("t", "a"))
        repository.save(known("h1:22", "ssh-ed25519", "SHA256:1"))
        repository.save(known("h1:22", "ssh-rsa", "SHA256:2"))
        repository.save(known("h2:2222", "ssh-ed25519", "SHA256:3"))

        encryptCount = 0
        repository.clearKnownHosts()

        assertEquals(1, encryptCount)
        assertTrue(repository.findAll().isEmpty())
        assertEquals(listOf("a"), repository.data().hosts.map { it.id })
        assertEquals(listOf("k"), repository.data().keys.map { it.id })
        assertEquals(listOf("t"), repository.data().tunnels.map { it.id })
        assertEquals(repository.data(), unlocked().data())

        // Clearing an already-empty known_hosts list should not rewrite the vault file.
        repository.clearKnownHosts()
        assertEquals(1, encryptCount)
    }

    @Test
    fun clearKnownHosts_whenLockedOrFailing_throwsAndLeavesEntriesIntact() = runTest {
        val hooked = HookedCipher()
        val repository = unlocked(hooked)
        repository.save(known("h1:22", "ssh-ed25519", "SHA256:1"))
        repository.save(known("h2:22", "ssh-rsa", "SHA256:2"))
        val before = file.readBytes()

        hooked.duringEncrypt = { throw VaultCryptoException("keystore error") }
        assertFails<VaultCryptoException> { repository.clearKnownHosts() }
        assertEquals(2, repository.findAll().size)
        assertArrayEquals(before, file.readBytes())

        hooked.duringEncrypt = {}
        repository.lock()
        assertFails<VaultLockedException> { repository.clearKnownHosts() }
        assertEquals(2, unlocked().findAll().size)
    }

    @Test
    fun lookup_findsById_andNothingWhenLocked() = runTest {
        val repository = unlocked()
        repository.upsertHost(host("a"))
        repository.upsertKey(key("k"))
        assertEquals("a.example", repository.findHost("a")?.hostname)
        assertEquals("PRIVATE-k", repository.findKey("k")?.privateKeyPem)
        assertNull(repository.findHost("nope"))
        assertNull(repository.findKey("nope"))

        repository.lock()
        assertNull(repository.findHost("a"))
        assertNull(repository.findKey("k"))
    }

    @Test
    fun lock_blocksAccess_untilUnlockedAgain() = runTest {
        val repository = unlocked()
        repository.save(known("h:22", "ssh-ed25519"))
        repository.lock()

        assertEquals(VaultState.Locked, repository.state.value)
        assertFails<VaultLockedException> { repository.upsertHost(host("a")) }
        // An empty answer would pass a changed host key off as a new host.
        assertFails<VaultLockedException> { repository.find("h:22", "ssh-ed25519") }
        assertFails<VaultLockedException> { repository.findAnyForHost("h:22") }
        assertFails<VaultLockedException> { repository.findAll() }

        repository.unlock()
        assertEquals(1, repository.findAll().size)
    }

    @Test
    fun lock_duringAWrite_keepsTheChange_butStaysLocked() = runTest {
        val hooked = HookedCipher()
        val repository = unlocked(hooked)
        hooked.duringEncrypt = { repository.lock() }
        repository.upsertHost(host("a"))

        assertEquals(VaultState.Locked, repository.state.value)
        assertEquals(listOf("a"), unlocked().data().hosts.map { it.id })
    }

    @Test
    fun lock_duringUnlock_wins() = runTest {
        unlocked().upsertHost(host("a"))
        lateinit var repository: VaultRepository
        val lockingCipher = object : VaultCipher by cipher {
            override fun decrypt(ciphertext: ByteArray): ByteArray {
                repository.lock()
                return cipher.decrypt(ciphertext)
            }
        }
        repository = repository(lockingCipher)
        assertEquals(VaultState.Locked, repository.unlock())
    }

    @Test
    fun failedWrite_keepsFileAndState_andLeavesNoTempFile() = runTest {
        val hooked = HookedCipher()
        val repository = unlocked(hooked)
        repository.upsertHost(host("a"))
        val before = file.readBytes()

        hooked.duringEncrypt = { throw VaultCryptoException("keystore is gone") }
        assertFails<VaultCryptoException> { repository.upsertHost(host("b")) }

        assertEquals(listOf("a"), repository.data().hosts.map { it.id })
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf("vault.enc"), file.parentFile?.list()?.toList())
    }

    @Test
    fun failedMove_removesTheTempFile() = runTest {
        // A non-empty directory in the vault's place can't be replaced by the move.
        val repository = unlocked()
        File(file, "occupied").mkdirs()
        assertFails<java.io.IOException> { repository.upsertHost(host("a")) }

        assertTrue(repository.data().hosts.isEmpty())
        assertEquals(listOf("vault.enc"), file.parentFile?.list()?.toList())
    }

    @Test
    fun replaceVaultFile_syncsParentDirectoryAfterAtomicMove() {
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp").apply { writeBytes("new-vault".encodeToByteArray()) }
        val moveCalls = mutableListOf<List<CopyOption>>()
        var syncedFile: Path? = null
        var syncedDir: Path? = null

        replaceVaultFile(
            temp = temp.toPath(),
            target = file.toPath(),
            move = { src, dst, opts ->
                moveCalls += opts.toList()
                Files.move(src, dst, *opts)
            },
            syncFile = { syncedFile = it },
            syncDirectory = { syncedDir = it },
        )

        assertEquals(listOf(listOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)), moveCalls)
        assertNull(syncedFile)
        assertEquals(file.toPath().toAbsolutePath().parent, syncedDir)
        assertFalse(temp.exists())
        assertEquals("new-vault", file.readText())
    }

    @Test
    fun replaceVaultFile_onAtomicMoveUnsupported_fallsBackToMoveAndSyncsTargetAndParent() {
        file.parentFile?.mkdirs()
        file.writeBytes("old-vault".encodeToByteArray())
        val temp = File(file.path + ".tmp").apply { writeBytes("new-vault".encodeToByteArray()) }
        val moveCalls = mutableListOf<List<CopyOption>>()
        var syncedFile: Path? = null
        var syncedDir: Path? = null

        replaceVaultFile(
            temp = temp.toPath(),
            target = file.toPath(),
            move = { src, dst, opts ->
                moveCalls += opts.toList()
                if (StandardCopyOption.ATOMIC_MOVE in opts) {
                    throw AtomicMoveNotSupportedException(src.toString(), dst.toString(), "simulated")
                }
                Files.move(src, dst, *opts)
            },
            syncFile = { path ->
                syncedFile = path
                java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
            },
            syncDirectory = { dir ->
                syncedDir = dir
                java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ).use { it.force(true) }
            },
        )

        assertEquals(
            listOf(
                listOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING),
                listOf(StandardCopyOption.REPLACE_EXISTING),
            ),
            moveCalls,
        )
        assertEquals(file.toPath(), syncedFile)
        assertEquals(file.toPath().toAbsolutePath().parent, syncedDir)
        assertFalse(temp.exists())
        assertEquals("new-vault", file.readText())
    }

    @Test
    fun staleTempFile_isIgnoredAndRemoved() = runTest {
        unlocked().upsertHost(host("a"))
        val temp = File(file.path + ".tmp").apply { writeText("half a vault") }
        assertEquals(listOf("a"), unlocked().data().hosts.map { it.id })
        assertFalse(temp.exists())
    }

    @Test
    fun damagedVault_isAnError_andIsNeverOverwritten() = runTest {
        unlocked().upsertHost(host("a"))
        val damaged = file.readBytes().also { it[it.size - 1] = (it.last().toInt() xor 1).toByte() }
        file.writeBytes(damaged)

        val repository = repository()
        assertTrue(repository.unlock() is VaultState.Error)
        assertFails<VaultLockedException> { repository.upsertHost(host("b")) }
        assertArrayEquals(damaged, file.readBytes())
    }

    @Test
    fun unlock_retriesAfterAnError() = runTest {
        unlocked().upsertHost(host("a"))
        val good = file.readBytes()
        file.writeBytes(good.copyOf(20))
        val repository = repository()
        assertTrue(repository.unlock() is VaultState.Error)

        file.writeBytes(good)
        assertTrue(repository.unlock() is VaultState.Unlocked)
    }

    @Test
    fun malformedContents_dontLeakIntoTheError() = runTest {
        file.parentFile?.mkdirs()
        file.writeBytes(cipher.encrypt("""{"hosts":"hunter2"}""".encodeToByteArray()))
        val state = repository().unlock()
        assertTrue(state is VaultState.Error)
        assertFalse(state.toString().contains("hunter2"))
    }

    @Test
    fun vaultFromANewerApp_isAnError() = runTest {
        file.parentFile?.mkdirs()
        file.writeBytes(cipher.encrypt("""{"version":2}""".encodeToByteArray()))
        assertTrue(repository().unlock() is VaultState.Error)
    }

    @Test
    fun vaultFromANewerApp_withBreakingSchema_reportsNewerVersion() = runTest {
        file.parentFile?.mkdirs()
        val v2UnknownEnum = """{"version":2,"hosts":[{"id":"1","name":"h","hostname":"h","username":"u","authMethod":"FIDO2"}]}"""
        file.writeBytes(cipher.encrypt(v2UnknownEnum.encodeToByteArray()))
        assertEquals(
            VaultState.Error("The vault was written by a newer version of the app"),
            repository().unlock(),
        )

        val v2ChangedShape = """{"version":2,"hosts":"incompatible-v2-shape"}"""
        file.writeBytes(cipher.encrypt(v2ChangedShape.encodeToByteArray()))
        assertEquals(
            VaultState.Error("The vault was written by a newer version of the app"),
            repository().unlock(),
        )
    }

    @Test
    fun unlockedState_doesntPrintSecrets() = runTest {
        val repository = unlocked()
        repository.upsertHost(host("a").copy(password = "hunter2"))
        assertFalse(repository.state.value.toString().contains("hunter2"))
    }

    @Test
    fun spacedUnicodeUsernames_roundTripThroughEncryptedVault() = runTest {
        val repository = unlocked()
        val profile = HostProfile(
            id = "acil-1",
            name = "Acil Servis",
            hostname = "192.168.1.50",
            port = 22,
            username = "ACİL DR",
            authMethod = AuthMethod.ASK_EVERY_TIME,
        )
        repository.upsertHost(profile)

        val reloaded = unlocked().data().hosts.single()
        assertEquals(profile, reloaded)
        assertEquals("ACİL DR", reloaded.username)
        assertEquals("ACİL DR@192.168.1.50", reloaded.endpointLabel)
    }

    @Test
    fun parallelChanges_areAllKept() = runTest {
        val repository = unlocked()
        List(50) { async { repository.upsertHost(host("h$it")) } }.awaitAll()
        assertEquals(50, repository.data().hosts.size)
        assertEquals(repository.data(), unlocked().data())
    }

    @Test
    fun persistAndRead_zeroTransientPlaintextByteArrays() = runTest {
        val encryptedPlaintexts = mutableListOf<ByteArray>()
        val decryptedPlaintexts = mutableListOf<ByteArray>()
        var failEncrypt = false
        val spyCipher = object : VaultCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray {
                encryptedPlaintexts += plaintext
                if (failEncrypt) throw VaultCryptoException("simulated keystore failure")
                return cipher.encrypt(plaintext)
            }

            override fun decrypt(ciphertext: ByteArray): ByteArray =
                cipher.decrypt(ciphertext).also { decryptedPlaintexts += it }
        }

        val repository = unlocked(spyCipher)
        repository.upsertHost(host("sec019").copy(password = "vault-sec019-secret"))
        assertEquals(1, encryptedPlaintexts.size)
        assertTrue("persist plaintext buffer must be non-empty", encryptedPlaintexts[0].isNotEmpty())
        assertTrue(
            "persist must zero transient plaintext JSON ByteArray after encrypt",
            encryptedPlaintexts[0].all { it == 0.toByte() },
        )

        val reloaded = unlocked(spyCipher)
        assertEquals("vault-sec019-secret", reloaded.findHost("sec019")?.password)
        assertEquals(1, decryptedPlaintexts.size)
        assertTrue("read decrypted buffer must be non-empty", decryptedPlaintexts[0].isNotEmpty())
        assertTrue(
            "read must zero transient decrypted JSON ByteArray after decode",
            decryptedPlaintexts[0].all { it == 0.toByte() },
        )

        failEncrypt = true
        assertFails<VaultCryptoException> {
            repository.upsertHost(host("sec019-fail").copy(password = "vault-sec019-fail-secret"))
        }
        assertEquals(2, encryptedPlaintexts.size)
        assertTrue(
            "persist must zero transient plaintext JSON ByteArray even when encrypt throws",
            encryptedPlaintexts[1].all { it == 0.toByte() },
        )

        // Identity pass-through VaultCipher (returning the same ByteArray) must still persist readable data
        // and wipe the transient array once disk write completes.
        val passThroughBuffers = mutableListOf<ByteArray>()
        val identityCipher = object : VaultCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.also { passThroughBuffers += it }
            override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.also { passThroughBuffers += it }
        }
        val identityFile = File(folder.root, "identity-vault/vault.enc")
        val idRepo = VaultRepository(identityFile, identityCipher)
        idRepo.unlock()
        idRepo.upsertHost(host("id-host").copy(password = "id-secret"))
        assertEquals(1, passThroughBuffers.size)
        assertTrue("identity cipher persist must zero buffer after write", passThroughBuffers[0].all { it == 0.toByte() })
        val idReloaded = VaultRepository(identityFile, identityCipher)
        assertTrue(idReloaded.unlock() is VaultState.Unlocked)
        assertEquals("id-secret", idReloaded.findHost("id-host")?.password)
        assertEquals(2, passThroughBuffers.size)
        assertTrue("identity cipher read must zero buffer after decode", passThroughBuffers[1].all { it == 0.toByte() })
    }
}
