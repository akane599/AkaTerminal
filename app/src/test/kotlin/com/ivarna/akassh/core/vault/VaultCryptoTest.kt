package com.ivarna.akassh.core.vault

import android.security.keystore.KeyProperties
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VaultCryptoTest {

    private val key = ByteArray(32) { it.toByte() }
    private val cipher = SoftwareAesGcmVaultCipher(key)
    private val plaintext = "secret vault".encodeToByteArray()

    private fun assertRejected(envelope: ByteArray, messagePart: String) {
        val error = assertThrows(VaultCryptoException::class.java) { cipher.decrypt(envelope) }
        assertTrue("was: ${error.message}", error.message.orEmpty().contains(messagePart))
    }

    @Test
    fun roundTrip_restoresPlaintext() {
        assertArrayEquals(plaintext, cipher.decrypt(cipher.encrypt(plaintext)))
        assertArrayEquals(ByteArray(0), cipher.decrypt(cipher.encrypt(ByteArray(0))))
        val large = ByteArray(300_000) { (it * 31).toByte() }
        assertArrayEquals(large, cipher.decrypt(cipher.encrypt(large)))
    }

    @Test
    fun envelope_isVersionThenIvThenCiphertextAndTag() {
        val envelope = cipher.encrypt(plaintext)
        assertEquals(1 + 12 + plaintext.size + 16, envelope.size)
        assertEquals(1.toByte(), envelope[0])

        // Decrypts with plain JCA, so the layout is the documented one.
        val jca = Cipher.getInstance("AES/GCM/NoPadding")
        jca.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, envelope.copyOfRange(1, 13)),
        )
        assertArrayEquals(plaintext, jca.doFinal(envelope.copyOfRange(13, envelope.size)))
    }

    @Test
    fun encrypt_neverReusesAnIv() {
        val ivs = List(500) { cipher.encrypt(plaintext).copyOfRange(1, 13).toList() }
        assertEquals(ivs.size, ivs.toSet().size)
        assertFalse(cipher.encrypt(plaintext).contentEquals(cipher.encrypt(plaintext)))
    }

    @Test
    fun decrypt_rejectsAChangeInAnyByte() {
        val envelope = cipher.encrypt(plaintext)
        for (index in envelope.indices) {
            val tampered = envelope.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertThrows("byte $index", VaultCryptoException::class.java) { cipher.decrypt(tampered) }
        }
    }

    @Test
    fun decrypt_rejectsAnyTruncation() {
        val envelope = cipher.encrypt(plaintext)
        for (size in envelope.indices) {
            assertThrows("$size bytes", VaultCryptoException::class.java) {
                cipher.decrypt(envelope.copyOf(size))
            }
        }
        assertRejected(ByteArray(0), "empty")
        assertRejected(envelope.copyOf(28), "truncated")
    }

    @Test
    fun decrypt_namesAnUnknownVersion() {
        assertRejected(cipher.encrypt(plaintext).also { it[0] = 2 }, "version 2")
        assertRejected(cipher.encrypt(plaintext).also { it[0] = -1 }, "version 255")
    }

    @Test
    fun decrypt_rejectsAnotherKey() {
        val other = SoftwareAesGcmVaultCipher(ByteArray(32) { 7 })
        assertRejected(other.encrypt(plaintext), "another key")
    }

    @Test
    fun softwareCipher_acceptsOnly256BitKeys() {
        assertThrows(IllegalArgumentException::class.java) { SoftwareAesGcmVaultCipher(ByteArray(16)) }
    }

    @Test
    fun envelopeSeal_rejectsWrongIvLength() {
        for (badLength in listOf(0, 1, 11, 13, 16)) {
            val error = assertThrows("IV length $badLength", VaultCryptoException::class.java) {
                VaultEnvelope.seal { ByteArray(badLength) to ByteArray(32) }
            }
            assertTrue("was: ${error.message}", error.message.orEmpty().contains("Unexpected $badLength-byte IV"))
        }
    }

    @Test
    fun envelopeWrapFailures_translatesProviderIoAndSecurityExceptions() {
        val providerError = ProviderException("keystore daemon died")
        val wrappedProvider = assertThrows(VaultCryptoException::class.java) {
            VaultEnvelope.wrapFailures("op failed") { throw providerError }
        }
        assertEquals("op failed", wrappedProvider.message)
        assertSame(providerError, wrappedProvider.cause)

        val ioError = IOException("keystore load io error")
        val wrappedIo = assertThrows(VaultCryptoException::class.java) {
            VaultEnvelope.wrapFailures("op failed") { throw ioError }
        }
        assertEquals("op failed", wrappedIo.message)
        assertSame(ioError, wrappedIo.cause)

        val secError = GeneralSecurityException("cipher failed")
        val wrappedSec = assertThrows(VaultCryptoException::class.java) {
            VaultEnvelope.wrapFailures("op failed") { throw secError }
        }
        assertEquals("op failed", wrappedSec.message)
        assertSame(secError, wrappedSec.cause)
    }

    @Test
    fun androidKeystoreVaultCipher_decryptMissingAlias_failsClosedWithoutGeneratingKey() {
        val findCalls = AtomicInteger(0)
        val generateCalls = AtomicInteger(0)
        val backend = object : KeystoreBackend {
            override fun findKey(alias: String): SecretKey? {
                findCalls.incrementAndGet()
                return null
            }

            override fun generateKey(spec: VaultKeySpec): SecretKey {
                generateCalls.incrementAndGet()
                error("decrypt must never generate a new key")
            }
        }
        val keystoreCipher = AndroidKeystoreVaultCipher(keyAlias = "MissingVaultKey", backend = backend)
        val validLookingEnvelope = ByteArray(VaultEnvelope.MIN_BYTES).apply { this[0] = VaultEnvelope.VERSION }

        val error = assertThrows(VaultCryptoException::class.java) {
            keystoreCipher.decrypt(validLookingEnvelope)
        }
        assertTrue(
            "Expected missing key message, got: ${error.message}",
            error.message.orEmpty().contains("missing from the Android Keystore"),
        )
        assertEquals(1, findCalls.get())
        assertEquals(0, generateCalls.get())
    }

    @Test
    fun androidKeystoreVaultCipher_concurrentEncrypt_generatesAes256GcmKeyOnceUnderLock() {
        val keys = ConcurrentHashMap<String, SecretKey>()
        val generateCalls = AtomicInteger(0)
        val activeGenerates = AtomicInteger(0)
        val maxConcurrentGenerates = AtomicInteger(0)
        val capturedSpec = AtomicReference<VaultKeySpec?>(null)
        val firstGeneratorEntered = CountDownLatch(1)

        val backend = object : KeystoreBackend {
            override fun findKey(alias: String): SecretKey? = keys[alias]

            override fun generateKey(spec: VaultKeySpec): SecretKey {
                val active = activeGenerates.incrementAndGet()
                maxConcurrentGenerates.accumulateAndGet(active, Math::max)
                try {
                    capturedSpec.set(spec)
                    generateCalls.incrementAndGet()
                    firstGeneratorEntered.countDown()
                    // Hold the creation path briefly so sibling threads definitely contend on keyCreationLock.
                    Thread.sleep(50)
                    val generated = KeyGenerator.getInstance("AES").run {
                        init(spec.keySizeBits)
                        generateKey()
                    }
                    keys[spec.alias] = generated
                    return generated
                } finally {
                    activeGenerates.decrementAndGet()
                }
            }
        }

        val alias = "ConcurrentVaultMasterKey"
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val envelopes = try {
            val futures = List(threads) { idx ->
                pool.submit<Pair<String, ByteArray>> {
                    // Use distinct cipher instances sharing the process-wide keyCreationLock.
                    val instance = AndroidKeystoreVaultCipher(keyAlias = alias, backend = backend)
                    assertTrue(start.await(5, TimeUnit.SECONDS))
                    val msg = "vault-payload-$idx"
                    msg to instance.encrypt(msg.encodeToByteArray())
                }
            }
            start.countDown()
            futures.map { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals("Concurrent first encrypts must generate the master key exactly once", 1, generateCalls.get())
        assertEquals("Key generation must be mutually exclusive under keyCreationLock", 1, maxConcurrentGenerates.get())

        val spec = capturedSpec.get()
        assertNotNull("Expected VaultKeySpec to be passed to backend", spec)
        assertEquals(alias, spec!!.alias)
        assertEquals(KeyProperties.KEY_ALGORITHM_AES, spec.algorithm)
        assertEquals(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, spec.purposes)
        assertEquals(KeyProperties.BLOCK_MODE_GCM, spec.blockMode)
        assertEquals(KeyProperties.ENCRYPTION_PADDING_NONE, spec.encryptionPadding)
        assertEquals(256, spec.keySizeBits)
        assertTrue("Master key must require randomized encryption (fresh IV per encrypt)", spec.randomizedEncryptionRequired)

        val reader = AndroidKeystoreVaultCipher(keyAlias = alias, backend = backend)
        val ivs = envelopes.map { (_, env) -> env.copyOfRange(1, VaultEnvelope.HEADER_BYTES).toList() }
        assertEquals("Every concurrent encryption must produce a distinct IV", envelopes.size, ivs.toSet().size)
        for ((expected, envelope) in envelopes) {
            assertEquals(expected, reader.decrypt(envelope).decodeToString())
        }
    }

    @Test
    fun androidKeystoreVaultCipher_wrapsProviderAndIoExceptionsFromKeystore() {
        val providerFailure = ProviderException("Keystore binder failure")
        val ioFailure = IOException("Keystore I/O failure")
        val validEnvelope = ByteArray(VaultEnvelope.MIN_BYTES).apply { this[0] = VaultEnvelope.VERSION }

        val failingProviderCipher = AndroidKeystoreVaultCipher(
            keyAlias = "ProviderFailKey",
            backend = object : KeystoreBackend {
                override fun findKey(alias: String): SecretKey? = throw providerFailure
                override fun generateKey(spec: VaultKeySpec): SecretKey = throw providerFailure
            },
        )
        val encProviderErr = assertThrows(VaultCryptoException::class.java) {
            failingProviderCipher.encrypt(plaintext)
        }
        assertSame(providerFailure, encProviderErr.cause)
        val decProviderErr = assertThrows(VaultCryptoException::class.java) {
            failingProviderCipher.decrypt(validEnvelope)
        }
        assertSame(providerFailure, decProviderErr.cause)

        val failingIoCipher = AndroidKeystoreVaultCipher(
            keyAlias = "IoFailKey",
            backend = object : KeystoreBackend {
                override fun findKey(alias: String): SecretKey? = throw ioFailure
                override fun generateKey(spec: VaultKeySpec): SecretKey = throw ioFailure
            },
        )
        val encIoErr = assertThrows(VaultCryptoException::class.java) {
            failingIoCipher.encrypt(plaintext)
        }
        assertSame(ioFailure, encIoErr.cause)
        val decIoErr = assertThrows(VaultCryptoException::class.java) {
            failingIoCipher.decrypt(validEnvelope)
        }
        assertSame(ioFailure, decIoErr.cause)
    }

    @Test
    fun ciWorkflow_compilesAndroidTestKotlin() {
        val buildGradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .first { it.isFile }.canonicalFile
        val repoRoot = requireNotNull(buildGradle.parentFile?.parentFile) { "Missing repo root" }
        val ciFile = File(repoRoot, ".github/workflows/ci.yml")
        assertTrue("Expected CI workflow at $ciFile", ciFile.isFile)
        val text = ciFile.readText()
        assertTrue(
            "ci.yml must run :app:compileDebugAndroidTestKotlin so AndroidKeystoreVaultCipherInstrumentedTest stays compiled",
            text.contains(":app:compileDebugAndroidTestKotlin"),
        )
    }
}
