package com.ivarna.akassh.core.vault

import kotlinx.serialization.Serializable

/**
 * Frozen data contracts for the encrypted AkaSSH vault.
 *
 * Shared across `core/vault`, `core/ssh`, `core/mosh`, `core/tunnel`, `core/sftp` and `ui/`.
 */
@Serializable
data class VaultData(
    val version: Int = CURRENT_VERSION,
    val hosts: List<HostProfile> = emptyList(),
    val keys: List<SshKeyRecord> = emptyList(),
    val tunnels: List<PortForwardRule> = emptyList(),
    val knownHosts: List<KnownHostEntry> = emptyList(),
) {
    /** Keeps the contents out of logs. */
    override fun toString(): String =
        "VaultData(version=$version, hosts=${hosts.size}, keys=${keys.size}, tunnels=${tunnels.size}, " +
            "knownHosts=${knownHosts.size})"

    companion object {
        const val CURRENT_VERSION = 1
    }
}

@Serializable
enum class ConnectionProtocol {
    SSH,
    MOSH,
}

@Serializable
enum class AuthMethod {
    KEY,
    PASSWORD,
    ASK_EVERY_TIME,
}

@Serializable
enum class KeyAlgorithm {
    ED25519,
    RSA,
    ECDSA,
}

@Serializable
enum class ForwardDirection {
    /** -L: listen on device `bindAddress:localPort`, forward to `remoteHost:remotePort` via SSH server. */
    LOCAL,

    /** -R: listen on remote SSH server `bindAddress:remotePort`, forward to `localHost:localPort` on device. */
    REMOTE,

    /** -D: listen SOCKS5 proxy on device `bindAddress:localPort`, route dynamically via SSH server. */
    DYNAMIC,
}

@Serializable
data class HostProfile(
    val id: String,
    val name: String,
    val hostname: String,
    val port: Int = 22,
    val username: String,
    val protocol: ConnectionProtocol = ConnectionProtocol.SSH,
    val authMethod: AuthMethod = AuthMethod.KEY,
    val keyId: String? = null,
    val password: String? = null,
    val jumpHostId: String? = null,
    val startupCommand: String = "",
    val moshServerCommand: String = "mosh-server",
    val moshPortRange: String = "",
    /** Per-host override in seconds; null falls back to global BatteryPreferences. */
    val keepAliveSeconds: Int? = null,
    val pinned: Boolean = false,
    val lastConnectedAt: Long = 0L,
) {
    val displayTitle: String
        get() = name.ifBlank { "$username@$hostname" }

    val endpointLabel: String
        get() = if (port == 22) "$username@$hostname" else "$username@$hostname:$port"

    /** Copy without plaintext secrets ([password] and [startupCommand]) for long-lived metadata. */
    fun withoutSecrets(): HostProfile =
        if (password == null && startupCommand.isEmpty()) this else copy(password = null, startupCommand = "")

    /** Without [password], and without [startupCommand], which can hold secrets too. */
    override fun toString(): String =
        "HostProfile(id=$id, name=$name, endpoint=$endpointLabel, protocol=$protocol, authMethod=$authMethod, " +
            "keyId=$keyId, hasPassword=${password != null}, jumpHostId=$jumpHostId)"
}

@Serializable
data class SshKeyRecord(
    val id: String,
    val name: String,
    val algorithm: KeyAlgorithm,
    val publicKeyOpenSsh: String,
    val privateKeyPem: String,
    val passphrase: String? = null,
    val fingerprintSha256: String,
    val createdAt: Long = 0L,
) {
    /** Without [privateKeyPem] and [passphrase]. */
    override fun toString(): String =
        "SshKeyRecord(id=$id, name=$name, algorithm=$algorithm, fingerprintSha256=$fingerprintSha256, " +
            "hasPassphrase=${passphrase != null})"
}

@Serializable
data class PortForwardRule(
    val id: String,
    val name: String,
    val hostId: String,
    val direction: ForwardDirection,
    /**
     * Interface to bind the listening socket on:
     * - LOCAL / DYNAMIC: local bind address (default `127.0.0.1`).
     * - REMOTE: remote bind address on the SSH server (default `127.0.0.1`; `0.0.0.0` or `""` for server default).
     */
    val bindAddress: String = "127.0.0.1",
    /** Local port (listening port for LOCAL/DYNAMIC, target port on device for REMOTE). */
    val localPort: Int,
    /** Target host on the device side for REMOTE (-R) forwards. */
    val localHost: String = "127.0.0.1",
    /** Target host on the remote network for LOCAL (-L) forwards. */
    val remoteHost: String = "127.0.0.1",
    /** Target port on the remote network for LOCAL (-L), or listening port on the SSH server for REMOTE (-R). */
    val remotePort: Int = 0,
    /** Start automatically whenever an interactive SSH session opens for [hostId]. */
    val autoStartWithSession: Boolean = false,
) {
    val summary: String
        get() = when (direction) {
            ForwardDirection.LOCAL -> "L $bindAddress:$localPort -> $remoteHost:$remotePort"
            ForwardDirection.REMOTE -> "R $bindAddress:$remotePort -> $localHost:$localPort"
            ForwardDirection.DYNAMIC -> "D $bindAddress:$localPort (SOCKS5)"
        }
}

@Serializable
data class KnownHostEntry(
    /** Canonical key identifier produced by [canonicalHostKeyId], e.g. `example.com:22`. */
    val hostKeyId: String,
    /** OpenSSH key algorithm name, e.g. `ssh-ed25519`, `rsa-sha2-512`, `ecdsa-sha2-nistp256`. */
    val algorithm: String,
    /** SHA-256 fingerprint formatted as `SHA256:<base64-no-pad>`. */
    val fingerprintSha256: String,
    /** Base64-encoded SSH wire public key blob (matching JSch HostKey). */
    val keyBase64: String,
    val trustedAt: Long = 0L,
)

/** Canonical `host:port` identifier used across TOFU host key verification and storage. */
fun canonicalHostKeyId(hostname: String, port: Int): String {
    val clean = hostname.trim().lowercase()
    val formatted = if (clean.contains(':') && !clean.startsWith('[')) "[$clean]" else clean
    return "$formatted:$port"
}

/** Narrow read/write seam for TOFU host key storage (implemented by VaultRepository). */
interface KnownHostsStore {
    fun findAll(): List<KnownHostEntry>
    fun find(hostKeyId: String, algorithm: String): KnownHostEntry?
    fun findAnyForHost(hostKeyId: String): List<KnownHostEntry>
    suspend fun save(entry: KnownHostEntry)
    suspend fun replaceForHost(entry: KnownHostEntry)
    suspend fun remove(hostKeyId: String, algorithm: String? = null)
}

/** Narrow read-only seam for resolving host profiles (ProxyJump) and SSH keys. */
interface HostLookup {
    /** While false nothing is found, which says nothing about whether it exists. */
    val isUnlocked: Boolean get() = true

    fun findHost(hostId: String): HostProfile?
    fun findKey(keyId: String): SshKeyRecord?
}
