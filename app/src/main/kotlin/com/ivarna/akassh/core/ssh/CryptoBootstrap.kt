package com.ivarna.akassh.core.ssh

import com.jcraft.jsch.Cipher
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Signature
import com.jcraft.jsch.XDH
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.MessageDigest
import java.security.Security
import java.util.Base64

/** Makes the algorithms modern SSH servers expect available to JSch. */
object CryptoBootstrap {

    const val CHACHA20_POLY1305 = "chacha20-poly1305@openssh.com"

    /**
     * Registers the full BouncyCastle provider; cheap when it already is.
     *
     * Appended last, never first: ahead of Android's Conscrypt it would take over TLS. Android's own
     * "BC" is a cut-down copy that blocks the name, so that one is replaced.
     */
    @Synchronized
    fun ensureInitialized() {
        val current = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (current is BouncyCastleProvider) return
        val full = BouncyCastleProvider()
        if (current != null) Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.addProvider(full)
    }

    /**
     * The algorithms out of the modern set that this runtime can't actually run, empty when all is
     * well. JSch silently stops offering such algorithms, which shows up only as a failed
     * negotiation with a strict server.
     */
    fun unavailableAlgorithms(): List<String> {
        ensureInitialized()
        return MODERN_ALGORITHMS.filter { (_, probe) ->
            // LinkageError: a class that was stripped from the release build.
            try {
                probe()
                false
            } catch (_: Exception) {
                true
            } catch (_: LinkageError) {
                true
            }
        }.map { it.first }
    }

    /** OpenSSH's `SHA256:<base64-no-pad>` fingerprint of a public key in SSH wire format. */
    fun sha256Fingerprint(keyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private val MODERN_ALGORITHMS: List<Pair<String, () -> Unit>> = listOf(
        "ssh-ed25519" to { probeSignature("ssh-ed25519") },
        "rsa-sha2-512" to { probeSignature("rsa-sha2-512") },
        "rsa-sha2-256" to { probeSignature("rsa-sha2-256") },
        "curve25519-sha256" to {
            val exchange = newInstance("xdh", XDH::class.java)
            exchange.init("X25519", 32)
            check(exchange.q.size == 32)
        },
        CHACHA20_POLY1305 to {
            val cipher = newInstance(CHACHA20_POLY1305, Cipher::class.java)
            cipher.init(Cipher.ENCRYPT_MODE, ByteArray(cipher.blockSize), ByteArray(cipher.ivSize))
        },
    )

    private fun probeSignature(algorithm: String) = newInstance(algorithm, Signature::class.java).init()

    /** An instance of the class JSch is configured to use for [configKey]. */
    private fun <T> newInstance(configKey: String, type: Class<T>): T =
        Class.forName(JSch.getConfig(configKey)).asSubclass(type).getDeclaredConstructor().newInstance()
}
