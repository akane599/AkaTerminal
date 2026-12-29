package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.jcraft.jsch.Session
import java.io.Closeable

/** Prompts surfaced to UI during TOFU host key verification. */
sealed interface HostKeyPrompt {
    val hostKeyId: String
    val algorithm: String

    data class NewHost(
        override val hostKeyId: String,
        override val algorithm: String,
        val fingerprintSha256: String,
    ) : HostKeyPrompt

    data class ChangedHost(
        override val hostKeyId: String,
        override val algorithm: String,
        val oldFingerprintSha256: String,
        val newFingerprintSha256: String,
    ) : HostKeyPrompt
}

data class KeyboardInteractiveField(
    val prompt: String,
    val echo: Boolean,
)

/** Interactive prompts surfaced to UI during SSH authentication. */
interface SshInteraction {
    /** Return true to trust (and persist) the host key; false to abort connection. */
    suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean

    /** Return password or null if cancelled. */
    suspend fun promptPassword(hostLabel: String, username: String): String?

    /** Return private key passphrase or null if cancelled. */
    suspend fun promptPassphrase(keyName: String): String?

    /** Return answers matching [fields] size, or null if cancelled. */
    suspend fun promptKeyboardInteractive(
        name: String,
        instruction: String,
        fields: List<KeyboardInteractiveField>,
    ): List<String>?

    /**
     * Return answers matching [fields] size, or null if cancelled, carrying the app-trusted
     * [hostLabel] and [username] of the server that sent the challenge.
     */
    suspend fun promptKeyboardInteractive(
        hostLabel: String,
        username: String,
        name: String,
        instruction: String,
        fields: List<KeyboardInteractiveField>,
    ): List<String>? = promptKeyboardInteractive(name, instruction, fields)
}

/**
 * Tunable connection options reflecting current battery/foreground policy.
 *
 * @property isolated connect separately, jump hosts included, instead of sharing the host's connection.
 *   JSch has one reader per connection: a forward whose client stops reading holds up everything on it.
 */
data class SshConnectOptions(
    val foregroundKeepAliveSeconds: Int = 45,
    val backgroundKeepAliveSeconds: Int = 0,
    val connectTimeoutMs: Int = 15_000,
    val isInBackground: Boolean = false,
    val isolated: Boolean = false,
) {
    fun effectiveKeepAliveSeconds(hostOverrideSeconds: Int?): Int {
        if (isInBackground) return backgroundKeepAliveSeconds.coerceAtLeast(0)
        return (hostOverrideSeconds ?: foregroundKeepAliveSeconds).coerceAtLeast(0)
    }
}

/**
 * Reference-counted lease on an established JSch [Session].
 *
 * Multiple consumers (shells, SFTP) targeting the same [HostProfile] share one multiplexed TCP/SSH
 * connection, unless they ask for an [isolated][SshConnectOptions.isolated] one. Closing a lease decrements the refcount; when the last
 * lease closes, the underlying session (and any ProxyJump parent leases) disconnect cleanly.
 */
interface SshSessionLease : Closeable {
    val session: Session
    val hostProfile: HostProfile

    /** Resolved peer IP address used by the underlying TCP socket (crucial for Mosh UDP). */
    val resolvedRemoteAddress: String

    val isConnected: Boolean

    /** Adjusts SSH keepalive interval dynamically when app moves between foreground/background. */
    fun setKeepAliveSeconds(seconds: Int)

    override fun close()
}

data class SshExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val resolvedRemoteAddress: String,
)

/** Core SSH connector contract consumed by shells, Mosh bootstrapper, SFTP and tunnels. */
interface SshConnector {
    /** Acquire a multiplexed lease on a connected SSH session (following any ProxyJump chain). */
    suspend fun acquire(
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
    ): SshSessionLease

    /** Run a single remote command via an exec channel (used by Mosh bootstrap) and release the lease. */
    suspend fun execCommand(
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        command: String,
        timeoutMs: Long = 15_000L,
        options: SshConnectOptions = SshConnectOptions(),
    ): SshExecResult
}
