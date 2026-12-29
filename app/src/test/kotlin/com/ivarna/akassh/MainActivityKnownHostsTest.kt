package com.ivarna.akassh

import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.SoftwareAesGcmVaultCipher
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultCryptoException
import com.ivarna.akassh.core.vault.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivityKnownHostsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val baseCipher = SoftwareAesGcmVaultCipher(ByteArray(32) { 7 })

    private inner class HookedCipher(var onEncrypt: () -> Unit = {}) : VaultCipher by baseCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray {
            onEncrypt()
            return baseCipher.encrypt(plaintext)
        }
    }

    private fun known(host: String, algorithm: String) = KnownHostEntry(
        hostKeyId = host,
        algorithm = algorithm,
        fingerprintSha256 = "SHA256:$host",
        keyBase64 = "AAAA",
    )

    @Test
    fun clearAllKnownHosts_clearsAllEntriesInSingleWrite_withoutError() = runTest {
        var encryptCount = 0
        val cipher = HookedCipher { encryptCount++ }
        val vault = VaultRepository(File(folder.root, "vault/vault.enc"), cipher)
        vault.unlock()
        vault.save(known("h1:22", "ssh-ed25519"))
        vault.save(known("h2:22", "ssh-rsa"))
        vault.save(known("h3:2222", "ssh-ed25519"))

        encryptCount = 0
        val errors = mutableListOf<String>()
        clearAllKnownHosts(vault) { errors += it }

        assertEquals(1, encryptCount)
        assertTrue(vault.findAll().isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun clearAllKnownHosts_surfacesVaultErrors_andFallsBackWhenMessageMissing() = runTest {
        val cipher = HookedCipher()
        val vault = VaultRepository(File(folder.root, "vault/vault.enc"), cipher)
        vault.unlock()
        vault.save(known("h1:22", "ssh-ed25519"))
        vault.save(known("h2:22", "ssh-rsa"))

        val errors = mutableListOf<String>()

        cipher.onEncrypt = { throw VaultCryptoException("disk full") }
        clearAllKnownHosts(vault) { errors += it }
        assertEquals(listOf("disk full"), errors)
        assertEquals(2, vault.findAll().size)

        cipher.onEncrypt = { throw IOException() }
        clearAllKnownHosts(vault) { errors += it }
        assertEquals(listOf("disk full", "Couldn't clear known hosts"), errors)
        assertEquals(2, vault.findAll().size)

        cipher.onEncrypt = {}
        vault.lock()
        clearAllKnownHosts(vault) { errors += it }
        assertEquals(listOf("disk full", "Couldn't clear known hosts", "The vault is locked"), errors)
    }

    @Test
    fun clearAllKnownHosts_rethrowsCancellationException_withoutSurfacingError() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "vault-cancel-test") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val releaseEncrypt = CountDownLatch(1)
        try {
            val encryptEntered = CompletableDeferred<Unit>()
            var blockNextEncrypt = false
            val cipher = HookedCipher {
                if (blockNextEncrypt) {
                    encryptEntered.complete(Unit)
                    assertTrue(releaseEncrypt.await(5, TimeUnit.SECONDS))
                }
            }
            val vault = VaultRepository(File(folder.root, "vault/vault.enc"), cipher, ioDispatcher = ioDispatcher)
            vault.unlock()
            vault.save(known("h1:22", "ssh-ed25519"))
            vault.save(known("h2:22", "ssh-rsa"))

            blockNextEncrypt = true
            val holder = launch(ioDispatcher) {
                vault.upsertHost(HostProfile(id = "busy", name = "busy", hostname = "busy.example", username = "me"))
            }
            encryptEntered.await()

            val errors = mutableListOf<String>()
            var caughtCancellation: CancellationException? = null
            val clearJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    clearAllKnownHosts(vault) { errors += it }
                    fail("Expected CancellationException to be rethrown")
                } catch (e: CancellationException) {
                    caughtCancellation = e
                    throw e
                }
            }
            clearJob.cancel()
            releaseEncrypt.countDown()

            holder.join()
            clearJob.join()

            assertNotNull(caughtCancellation)
            assertTrue(clearJob.isCancelled)
            assertTrue(errors.isEmpty())
            assertEquals(2, vault.findAll().size)
        } finally {
            releaseEncrypt.countDown()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }
}
