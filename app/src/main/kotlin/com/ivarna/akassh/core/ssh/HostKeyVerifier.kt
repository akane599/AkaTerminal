package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.KnownHostsStore
import com.ivarna.akassh.core.vault.canonicalHostKeyId
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.util.Base64

/** What came of checking a server's host key. */
enum class TrustOutcome(val isAllowed: Boolean) {
    /** Matches a stored key; nobody was asked. */
    TRUSTED(true),
    NEW_ACCEPTED(true),
    NEW_REJECTED(false),
    CHANGED_ACCEPTED(true),
    CHANGED_REJECTED(false),
}

/** Trust on first use: checks server host keys against [store] and asks the user about the rest. */
class HostKeyVerifier(
    private val store: KnownHostsStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * Checks the key presented by [hostname]:[port], which must be the real target, also when the
     * connection runs through a local tunnel to a jump host.
     *
     * An accepted key is saved before this returns, and a failing save fails the check.
     */
    suspend fun verify(
        hostname: String,
        port: Int,
        algorithm: String,
        keyBlob: ByteArray,
        interaction: SshInteraction,
    ): TrustOutcome {
        val hostKeyId = canonicalHostKeyId(hostname, port)
        val keyType = keyTypeOf(algorithm)
        val keyBase64 = Base64.getEncoder().encodeToString(keyBlob)
        val stored = store.findAnyForHost(hostKeyId)
        if (stored.any { it.keyBase64 == keyBase64 }) return TrustOutcome.TRUSTED

        val fingerprint = CryptoBootstrap.sha256Fingerprint(keyBlob)
        // The key this one replaces; a stored key of another type is only what the warning shows.
        val replaced = stored.filter { keyTypeOf(it.algorithm) == keyType }
        val previous = replaced.firstOrNull() ?: stored.firstOrNull()
        val prompt = if (previous == null) {
            HostKeyPrompt.NewHost(hostKeyId, keyType, fingerprint)
        } else {
            HostKeyPrompt.ChangedHost(hostKeyId, keyType, previous.fingerprintSha256, fingerprint)
        }
        if (!interaction.confirmHostKey(prompt)) {
            return if (previous == null) TrustOutcome.NEW_REJECTED else TrustOutcome.CHANGED_REJECTED
        }

        store.save(KnownHostEntry(hostKeyId, keyType, fingerprint, keyBase64, trustedAt = now()))
        // Saving replaces the entry with the same algorithm name. An RSA key stored under one of its
        // signature names would survive that, and the old key would stay trusted.
        replaced.map { it.algorithm }.filter { it != keyType }.distinct().forEach { store.remove(hostKeyId, it) }
        return if (previous == null) TrustOutcome.NEW_ACCEPTED else TrustOutcome.CHANGED_ACCEPTED
    }

    /** The stored keys of [hostname]:[port] in JSch's form. */
    internal fun knownKeys(hostname: String, port: Int): List<HostKey> {
        val hostKeyId = canonicalHostKeyId(hostname, port)
        return store.findAnyForHost(hostKeyId).mapNotNull { entry ->
            try {
                HostKey(hostKeyId, Base64.getDecoder().decode(entry.keyBase64))
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IndexOutOfBoundsException) {
                null
            } catch (_: JSchException) {
                null
            }
        }
    }

    private companion object {
        /** `rsa-sha2-*` name signatures made with an `ssh-rsa` key, not a key type of their own. */
        fun keyTypeOf(algorithm: String): String =
            if (algorithm == "rsa-sha2-256" || algorithm == "rsa-sha2-512") "ssh-rsa" else algorithm
    }
}

/**
 * Lets JSch check one connection's host key through [verifier]. Bound to the real target, so what
 * JSch believes it is connected to (a loopback tunnel, for a jumped host) never matters.
 *
 * Meant for `StrictHostKeyChecking=yes`: asking the user and saving happen inside [check], on the
 * connecting thread, which must not be the main thread.
 */
internal class TofuHostKeyRepository(
    private val verifier: HostKeyVerifier,
    private val hostname: String,
    private val port: Int,
    private val interaction: SshInteraction,
) : HostKeyRepository {

    override fun check(host: String?, key: ByteArray): Int {
        val outcome = runBlocking {
            verifier.verify(hostname, port, keyTypeFromBlob(key), key, interaction)
        }
        return when (outcome) {
            TrustOutcome.TRUSTED, TrustOutcome.NEW_ACCEPTED, TrustOutcome.CHANGED_ACCEPTED -> HostKeyRepository.OK
            TrustOutcome.NEW_REJECTED -> HostKeyRepository.NOT_INCLUDED
            TrustOutcome.CHANGED_REJECTED -> HostKeyRepository.CHANGED
        }
    }

    /**
     * JSch asks the server for the types listed here first, so a host with several keys keeps
     * presenting the one that is already trusted.
     */
    override fun getHostKey(host: String?, type: String?): Array<HostKey> =
        verifier.knownKeys(hostname, port).filter { type == null || it.type == type }.toTypedArray()

    override fun getHostKey(): Array<HostKey> = getHostKey(null, null)

    override fun getKnownHostsRepositoryID(): String = "AkaSSH vault"

    // Changes go through HostKeyVerifier only.
    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit

    override fun remove(host: String?, type: String?) = Unit

    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
}

/** The type name an SSH public key blob starts with. */
internal fun keyTypeFromBlob(keyBlob: ByteArray): String {
    val length = if (keyBlob.size >= Int.SIZE_BYTES) ByteBuffer.wrap(keyBlob).getInt() else -1
    require(length in 1..keyBlob.size - Int.SIZE_BYTES) { "Malformed host key" }
    return String(keyBlob, Int.SIZE_BYTES, length, Charsets.US_ASCII)
}
