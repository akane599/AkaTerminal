package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ServerSocketFactory
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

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
 * @property connectTimeoutMs for the TCP connect and the key exchange, up to the host key check.
 * @property loginTimeoutMs how long each answer of the server may take once its host key was accepted. As
 *   sshd's LoginGraceTime: a second factor such as a push to a phone holds the answer until it is approved.
 * @property isolated connect separately, jump hosts included, instead of sharing the host's connection.
 *   JSch has one reader per connection: a forward whose client stops reading holds up everything on it.
 */
data class SshConnectOptions(
    val foregroundKeepAliveSeconds: Int = 45,
    val backgroundKeepAliveSeconds: Int = 0,
    val connectTimeoutMs: Int = 15_000,
    val loginTimeoutMs: Int = 120_000,
    val isInBackground: Boolean = false,
    val isolated: Boolean = false,
) {
    fun effectiveKeepAliveSeconds(hostOverrideSeconds: Int?): Int {
        if (isInBackground) return backgroundKeepAliveSeconds.coerceAtLeast(0)
        return (hostOverrideSeconds ?: foregroundKeepAliveSeconds).coerceAtLeast(0)
    }
}

/** Bidirectional stream opened over an SSH `direct-tcpip` channel. */
interface SshDirectStream : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
}

/**
 * Reference-counted lease on an established SSH connection.
 *
 * Multiple consumers (shells, SFTP) targeting the same [HostProfile] share one multiplexed TCP/SSH
 * connection, unless they ask for an [isolated][SshConnectOptions.isolated] one. Closing a lease decrements the refcount; when the last
 * lease closes, the underlying session (and any ProxyJump parent leases) disconnect cleanly.
 *
 * All channel and port-forwarding operations fail closed with [java.io.IOException] once [close] has
 * been called, preventing use-after-release on shared pooled connections.
 */
interface SshSessionLease : Closeable {
    val hostProfile: HostProfile

    /** Resolved peer IP address used by the underlying TCP socket (crucial for Mosh UDP). */
    val resolvedRemoteAddress: String

    val isConnected: Boolean

    /** Others may use the same connection, so a channel its server refused may open on one of its own. */
    val isShared: Boolean get() = false

    /** Adjusts SSH keepalive interval dynamically when app moves between foreground/background. */
    fun setKeepAliveSeconds(seconds: Int)

    /** Opens a new JSch channel (`"exec"`, `"shell"`, `"sftp"`, `"direct-tcpip"`) on this live lease. */
    fun openChannel(type: String): Channel

    /** Opens a `direct-tcpip` TCP stream from the SSH server to [host]:[port] on this live lease. */
    fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream

    /** Registers a local TCP port forward (`-L`) on this live lease and returns the bound port. */
    fun setPortForwardingL(
        bindAddress: String,
        lport: Int,
        host: String,
        rport: Int,
        serverSocketFactory: ServerSocketFactory? = null,
        connectTimeoutMs: Int = 0,
    ): Int

    /** Removes a local TCP port forward (`-L`) on this live lease. */
    fun delPortForwardingL(bindAddress: String, lport: Int)

    /**
     * Registers a remote TCP port forward (`-R`) on this live lease, clearing JSch's stray
     * thread-interrupt flag before returning.
     */
    fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int)

    /** Removes a remote TCP port forward (`-R`) on this live lease. */
    fun delPortForwardingR(bindAddress: String?, rport: Int)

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
