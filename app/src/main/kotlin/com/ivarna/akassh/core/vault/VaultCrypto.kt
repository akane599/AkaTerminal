package com.ivarna.akassh.core.vault

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The vault can't be encrypted or decrypted: damaged or foreign data, or an unusable master key. */
class VaultCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Authenticated encryption of the vault file. Both directions throw [VaultCryptoException] on failure.
 *
 * Envelope: `[1-byte version = 1][12-byte random IV][AES-256-GCM ciphertext + 16-byte tag]`.
 */
interface VaultCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
}

/** AES-256-GCM under a non-exportable AndroidKeyStore key, created on the first [encrypt]. */
class AndroidKeystoreVaultCipher(
    private val keyAlias: String = "AkaSshVaultMasterKey",
) : VaultCipher {

    override fun encrypt(plaintext: ByteArray): ByteArray = VaultEnvelope.seal {
        // No IV is passed in: with randomized encryption required, the keystore makes its own.
        val cipher = Cipher.getInstance(VaultEnvelope.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.iv to cipher.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray = VaultEnvelope.open(ciphertext) { iv, body ->
        // A key made here could never open existing data, so a missing one is an error.
        val key = findKey() ?: throw VaultCryptoException("The vault master key is missing from the Android Keystore")
        val cipher = Cipher.getInstance(VaultEnvelope.TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(VaultEnvelope.TAG_BITS, iv))
        cipher.doFinal(body)
    }

    private fun findKey(): SecretKey? =
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.getKey(keyAlias, null) as? SecretKey

    private fun getOrCreateKey(): SecretKey = synchronized(keyCreationLock) {
        findKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(VaultEnvelope.KEY_BYTES * 8)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"

        /** Generating under an existing alias replaces the key, so creation is serialized process-wide. */
        val keyCreationLock = Any()
    }
}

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

/** Packs and unpacks the binary format described on [VaultCipher]. */
internal object VaultEnvelope {
    const val VERSION: Byte = 1
    const val IV_BYTES = 12
    const val TAG_BITS = 128
    const val KEY_BYTES = 32
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val HEADER_BYTES = 1 + IV_BYTES
    const val MIN_BYTES = HEADER_BYTES + TAG_BITS / 8

    /** [encrypt] returns the IV it used and the ciphertext with its tag. */
    inline fun seal(encrypt: () -> Pair<ByteArray, ByteArray>): ByteArray {
        val (iv, body) = wrapFailures("Couldn't encrypt the vault", encrypt)
        if (iv.size != IV_BYTES) throw VaultCryptoException("Unexpected ${iv.size}-byte IV from the cipher")
        return byteArrayOf(VERSION) + iv + body
    }

    /** [decrypt] gets the IV and the ciphertext with its tag. */
    inline fun open(envelope: ByteArray, decrypt: (iv: ByteArray, body: ByteArray) -> ByteArray): ByteArray {
        if (envelope.isEmpty()) throw VaultCryptoException("The vault data is empty")
        if (envelope[0] != VERSION) {
            throw VaultCryptoException("Unsupported vault format version ${envelope[0].toInt() and 0xff}")
        }
        if (envelope.size < MIN_BYTES) throw VaultCryptoException("The vault data is truncated")
        return wrapFailures("Couldn't decrypt the vault: it is damaged or belongs to another key") {
            decrypt(envelope.copyOfRange(1, HEADER_BYTES), envelope.copyOfRange(HEADER_BYTES, envelope.size))
        }
    }

    inline fun <T> wrapFailures(message: String, block: () -> T): T =
        try {
            block()
        } catch (e: GeneralSecurityException) {
            throw VaultCryptoException(message, e)
        } catch (e: ProviderException) {
            // What keystore daemon failures surface as.
            throw VaultCryptoException(message, e)
        } catch (e: IOException) {
            throw VaultCryptoException(message, e)
        }
}
