package com.ivarna.akassh.core.vault

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The same envelope under a key held in memory: lets JVM tests run without AndroidKeyStore. */
internal class SoftwareAesGcmVaultCipher(rawKey: ByteArray) : VaultCipher {
    init {
        require(rawKey.size == VaultEnvelope.KEY_BYTES) { "AES-256 needs a ${VaultEnvelope.KEY_BYTES}-byte key" }
    }

    private val key = SecretKeySpec(rawKey, "AES")
    private val random = SecureRandom()

    override fun encrypt(plaintext: ByteArray): ByteArray = VaultEnvelope.seal {
        val iv = ByteArray(VaultEnvelope.IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(VaultEnvelope.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(VaultEnvelope.TAG_BITS, iv))
        iv to cipher.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray = VaultEnvelope.open(ciphertext) { iv, body ->
        val cipher = Cipher.getInstance(VaultEnvelope.TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(VaultEnvelope.TAG_BITS, iv))
        cipher.doFinal(body)
    }
}
