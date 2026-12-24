package com.ivarna.akassh.core.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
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
}
