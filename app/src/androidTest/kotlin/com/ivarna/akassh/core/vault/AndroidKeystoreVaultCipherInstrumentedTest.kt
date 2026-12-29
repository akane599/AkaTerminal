package com.ivarna.akassh.core.vault

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException

/**
 * Connected instrumentation smoke tests for [AndroidKeystoreVaultCipher] against the real
 * AndroidKeyStore provider. Uses a per-test random key alias so production vault keys are never touched.
 */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreVaultCipherInstrumentedTest {

    private val createdAliases = mutableListOf<String>()

    private fun newTestCipher(): AndroidKeystoreVaultCipher {
        val alias = "AkaSshVaultTestKey_${UUID.randomUUID()}"
        createdAliases += alias
        return AndroidKeystoreVaultCipher(keyAlias = alias)
    }

    @After
    fun tearDown() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        for (alias in createdAliases) {
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
        createdAliases.clear()
    }

    @Test
    fun encryptDecrypt_roundTrip_restoresPlaintext() {
        val cipher = newTestCipher()
        val payloads = listOf(
            ByteArray(0),
            "vault-smoke-test-payload".encodeToByteArray(),
            ByteArray(64 * 1024) { (it * 17).toByte() },
        )

        for (plaintext in payloads) {
            val encrypted = cipher.encrypt(plaintext)
            assertEquals(1.toByte(), encrypted[0])
            assertArrayEquals(plaintext, cipher.decrypt(encrypted))
        }
    }

    @Test
    fun encrypt_generatesUniqueRandomIvs() {
        val cipher = newTestCipher()
        val plaintext = "same-vault-data".encodeToByteArray()

        val envelopes = List(16) { cipher.encrypt(plaintext) }
        val ivs = envelopes.map { it.copyOfRange(1, 13).toList() }

        assertEquals(envelopes.size, ivs.toSet().size)
        assertFalse(envelopes[0].contentEquals(envelopes[1]))
    }

    @Test
    fun decrypt_rejectsTamperedCiphertext_withAeadBadTagExceptionCause() {
        val cipher = newTestCipher()
        val envelope = cipher.encrypt("authentic-vault-secret".encodeToByteArray())
        val tampered = envelope.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }

        val error = assertThrows(VaultCryptoException::class.java) {
            cipher.decrypt(tampered)
        }
        assertTrue(
            "Expected AEADBadTagException cause, got ${error.cause}",
            error.cause is AEADBadTagException,
        )
    }

    @Test
    fun decrypt_failsWhenKeyAliasIsMissing() {
        val missingAlias = "AkaSshVaultMissingKey_${UUID.randomUUID()}"
        val cipher = AndroidKeystoreVaultCipher(keyAlias = missingAlias)
        val dummyEnvelope = ByteArray(1 + 12 + 16).apply { this[0] = 1 }

        val error = assertThrows(VaultCryptoException::class.java) {
            cipher.decrypt(dummyEnvelope)
        }
        assertTrue(
            "Expected missing key message, got: ${error.message}",
            error.message.orEmpty().contains("missing from the Android Keystore"),
        )
    }
}
