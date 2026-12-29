package com.ivarna.akassh.core.vault

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.Security
import java.util.Base64
import java.util.UUID

sealed interface KeyImportResult {
    data class Ok(val record: SshKeyRecord) : KeyImportResult
    data object PassphraseRequired : KeyImportResult
    data object WrongPassphrase : KeyImportResult
    data class InvalidKey(val reason: String) : KeyImportResult
}

/**
 * Creates and imports SSH keys. Call off the main thread: RSA generation takes seconds on a
 * phone, and passphrases go through a deliberately slow key derivation.
 */
object SshKeyManager {

    private const val RSA_BITS = 4096
    private const val ECDSA_BITS = 256

    init {
        SshCryptoSupport.ensureBouncyCastleProvider()
    }

    /**
     * Makes a key pair in OpenSSH format. With a [passphrase] the private key is encrypted under
     * it, and the record keeps the passphrase so that connecting doesn't have to ask for it.
     *
     * @throws JSchException if the key can't be generated
     */
    fun generateKey(name: String, algorithm: KeyAlgorithm, passphrase: String? = null): SshKeyRecord {
        SshCryptoSupport.ensureBouncyCastleProvider()
        val secret = passphrase?.takeIf { it.isNotEmpty() }
        val keyPair = when (algorithm) {
            KeyAlgorithm.ED25519 -> KeyPair.genKeyPair(JSch(), KeyPair.ED25519)
            KeyAlgorithm.RSA -> KeyPair.genKeyPair(JSch(), KeyPair.RSA, RSA_BITS)
            KeyAlgorithm.ECDSA -> KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, ECDSA_BITS)
        }
        return try {
            keyPair.publicKeyComment = commentFor(name)
            val pem = ByteArrayOutputStream()
            keyPair.writeOpenSSHv1PrivateKey(pem, secret?.encodeToByteArray())
            record(name, algorithm, keyPair, pem.toByteArray().decodeToString(), secret)
        } finally {
            keyPair.dispose()
        }
    }

    /**
     * Reads a private key in OpenSSH, PEM, PKCS#8 or PuTTY format. The record keeps the key text
     * as given, so an encrypted key stays encrypted, next to its passphrase.
     */
    fun importPrivateKey(name: String, privateKeyText: String, passphrase: String? = null): KeyImportResult {
        SshCryptoSupport.ensureBouncyCastleProvider()
        val text = normalize(privateKeyText)
        if (text.isBlank()) return KeyImportResult.InvalidKey("The key is empty")
        if (PUBLIC_KEY.containsMatchIn(text)) {
            return KeyImportResult.InvalidKey("This is a public key; the private key is needed")
        }
        val keyPair = try {
            KeyPair.load(JSch(), text.encodeToByteArray(), null)
        } catch (_: JSchException) {
            return KeyImportResult.InvalidKey("Not a readable private key")
        }
        return try {
            readKey(name, text, keyPair, passphrase?.takeIf { it.isNotEmpty() })
        } finally {
            keyPair.dispose()
        }
    }

    /** OpenSSH's `SHA256:<base64-no-pad>` fingerprint of a public key in SSH wire format. */
    fun computeSha256Fingerprint(publicKeyBlob: ByteArray): String =
        SshCryptoSupport.sha256Fingerprint(publicKeyBlob)

    private fun readKey(name: String, text: String, keyPair: KeyPair, passphrase: String?): KeyImportResult {
        val encrypted = keyPair.isEncrypted
        if (encrypted) {
            if (passphrase == null) return KeyImportResult.PassphraseRequired
            if (!keyPair.decrypt(passphrase.encodeToByteArray())) return KeyImportResult.WrongPassphrase
        }
        // Only now: an encrypted PKCS#8 file doesn't say what it holds.
        val algorithm = when (keyPair.keyType) {
            KeyPair.ED25519 -> KeyAlgorithm.ED25519
            KeyPair.RSA -> KeyAlgorithm.RSA
            KeyPair.ECDSA -> KeyAlgorithm.ECDSA
            else -> return KeyImportResult.InvalidKey("Unsupported key type; use Ed25519, RSA or ECDSA")
        }
        if (keyPair.publicKeyBlob == null) return KeyImportResult.InvalidKey("The key is incomplete")
        return KeyImportResult.Ok(record(name, algorithm, keyPair, text, passphrase.takeIf { encrypted }))
    }

    private fun record(
        name: String,
        algorithm: KeyAlgorithm,
        keyPair: KeyPair,
        privateKeyPem: String,
        passphrase: String?,
    ): SshKeyRecord {
        val publicKey = ByteArrayOutputStream()
        keyPair.writePublicKey(publicKey, commentFor(name))
        return SshKeyRecord(
            id = UUID.randomUUID().toString(),
            name = name,
            algorithm = algorithm,
            publicKeyOpenSsh = publicKey.toByteArray().decodeToString().trim(),
            privateKeyPem = privateKeyPem,
            passphrase = passphrase,
            fingerprintSha256 = computeSha256Fingerprint(keyPair.publicKeyBlob),
            createdAt = System.currentTimeMillis(),
        )
    }

    /** One line, so a name can't add a second entry to an `authorized_keys` file. */
    private fun commentFor(name: String): String = name.replace(LINE_BREAKING, " ").trim()

    /** Undoes what pasting does to keys: CRLF line ends, indentation, no final newline. */
    private fun normalize(keyText: String): String {
        val lines = keyText.removePrefix("\uFEFF").trim().lines()
        // PuTTY files authenticate their comment line, whose spaces therefore count.
        val clean = if (lines.first().startsWith("PuTTY-")) lines else lines.map { it.trim() }
        return clean.joinToString("\n", postfix = "\n")
    }

    private val LINE_BREAKING = Regex("[\\p{Cntrl}\\u2028\\u2029]+")
    private val PUBLIC_KEY = Regex("^(ssh-|ecdsa-sha2-|sk-|-----BEGIN (RSA )?PUBLIC KEY|---- BEGIN SSH2 PUBLIC KEY)")
}

/**
 * Shared JCA BouncyCastle provider setup and SSH SHA-256 fingerprinting used by both
 * [SshKeyManager] (`core/vault`) and `CryptoBootstrap` (`core/ssh`).
 */
internal object SshCryptoSupport {

    /**
     * Registers the full BouncyCastle provider last so it never shadows Android's Conscrypt or
     * Keystore providers. Android's own cut-down `"BC"` stub blocks the name and is replaced.
     */
    @Synchronized
    fun ensureBouncyCastleProvider() {
        val current = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (current is BouncyCastleProvider) return
        val full = BouncyCastleProvider()
        if (current != null) Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.addProvider(full)
    }

    /** OpenSSH's `SHA256:<base64-no-pad>` fingerprint of a public key in SSH wire format. */
    fun sha256Fingerprint(publicKeyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }
}
