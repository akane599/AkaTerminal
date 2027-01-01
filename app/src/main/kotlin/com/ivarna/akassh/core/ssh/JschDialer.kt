package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.canonicalHostKeyId
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.JSchHostKeyException
import com.jcraft.jsch.JSchSessionDisconnectException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.ServerSocketFactory
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The user dismissed a password, passphrase or keyboard-interactive prompt. */
class SshAuthCancelledException : JSchException("Authentication was cancelled")

/**
 * True if the user or the server said no to a login, so that another attempt would only ask or be refused again.
 * False for a lost connection or a locked vault, which can be better the next time.
 */
internal fun isLoginRefused(error: Throwable): Boolean = when (error) {
    is SshAuthCancelledException, is JSchHostKeyException -> true
    is JSchSessionDisconnectException ->
        error.reasonCode == NO_MORE_AUTH_METHODS ||
            // OpenSSH hangs up like this after its MaxAuthTries, with the reason code of a protocol error.
            "authentication failures" in error.description.orEmpty()
    // JSch has no public type for its own verdict, only this text.
    is JSchException -> error.message.orEmpty().let { it.startsWith("Auth fail") || it.startsWith("Auth cancel") }
    else -> false
}

/** SSH_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE, RFC 4253 section 11.1. */
private const val NO_MORE_AUTH_METHODS = 14

/** [error] for the user. Its message may be the server's own words, from before its host key was checked. */
internal fun readableMessage(error: Throwable, maxChars: Int = 256): String =
    sanitizeServerPromptText(error.message, maxChars).trim().ifEmpty { error.javaClass.simpleName }

/** Connects and authenticates with JSch. */
internal class JschDialer(private val verifier: HostKeyVerifier) : SshDialer {

    override suspend fun dial(
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions,
        via: SshSessionLease?,
    ): SshLink {
        val expectedClientPort = AtomicInteger(0)
        val sockets = TrackingSocketFactory(
            connectTimeoutMs = options.connectTimeoutMs,
            onBeforeConnect = if (via != null) {
                { socket, address ->
                    socket.bind(InetSocketAddress(address, 0))
                    expectedClientPort.set(socket.localPort)
                }
            } else {
                null
            },
            onConnectFailed = if (via != null) {
                { expectedClientPort.set(0) }
            } else {
                null
            },
        )
        var opened: Session? = null
        try {
            return withContext(Dispatchers.IO) {
                CryptoBootstrap.ensureInitialized()
                val jsch = JSch()
                try {
                    if (profile.authMethod == AuthMethod.KEY) addKey(jsch, profile, lookup, interaction)
                    withRoute(profile, options, via, expectedClientPort) { host, port ->
                        val session = jsch.getSession(profile.username, host, port)
                        opened = session
                        val prompts = AuthPrompts(profile, interaction)
                        configure(session, profile, options, sockets, prompts, interaction)
                        connect(session, profile, sockets, prompts, options)
                        JschLink(
                            session = session,
                            sockets = sockets,
                            // The tunnel's loopback end says nothing about a jumped host. Its name is
                            // the only address known here; the jump host is what resolved it.
                            remoteAddress = if (via == null) sockets.remoteAddress ?: host else connectName(profile),
                        )
                    }
                } finally {
                    // Only needed to log in: this wipes the decrypted private key.
                    jsch.removeAllIdentity()
                }
            }
        } catch (e: Throwable) {
            // Also when cancelled just after connecting, with the result already lost.
            withContext(NonCancellable + Dispatchers.IO) {
                sockets.abort()
                opened?.disconnect()
            }
            throw e
        }
    }

    /** Runs [connect] with the address to dial: the host itself, or a tunnel to it through [via]. */
    private suspend fun withRoute(
        profile: HostProfile,
        options: SshConnectOptions,
        via: SshSessionLease?,
        expectedClientPort: AtomicInteger,
        connect: suspend (host: String, port: Int) -> SshLink,
    ): SshLink {
        if (via == null) return connect(connectName(profile), profile.port)
        val tunnelPort = AtomicInteger(0)
        val listenerClosed = AtomicBoolean(false)
        val stopListening = {
            if (listenerClosed.compareAndSet(false, true)) {
                val port = tunnelPort.get()
                if (port > 0) runCatching { via.delPortForwardingL(LOOPBACK, port) }
            }
        }
        val serverSockets = ServerSocketFactory { port, _, bindAddr ->
            OneShotServerSocket(
                port = port,
                bindAddr = bindAddr ?: InetAddress.getByName(LOOPBACK),
                expectedClientPort = expectedClientPort::get,
                onAccepted = stopListening,
            )
        }
        val boundPort = via.setPortForwardingL(
            LOOPBACK, 0, connectName(profile), profile.port, serverSockets, options.connectTimeoutMs,
        )
        tunnelPort.set(boundPort)
        try {
            return connect(LOOPBACK, boundPort)
        } finally {
            // Invalidate the expected client port before closing the fallback listener.
            expectedClientPort.set(0)
            // Fallback teardown if dialing failed before the single expected client connected.
            stopListening()
        }
    }

    private suspend fun addKey(jsch: JSch, profile: HostProfile, lookup: HostLookup, interaction: SshInteraction) {
        val keyId = profile.keyId ?: throw JSchException("No SSH key is selected for ${profile.displayTitle}")
        val key = lookup.findKey(keyId) ?: throw JSchException(
            if (lookup.isUnlocked) {
                "The SSH key of ${profile.displayTitle} no longer exists"
            } else {
                "Unlock the vault to use this SSH key"
            },
        )
        val privateKey = key.privateKeyPem.encodeToByteArray()
        val publicKey = key.publicKeyOpenSsh.takeIf { it.isNotBlank() }?.encodeToByteArray()
        var passphrase: ByteArray? = null
        try {
            val parsed = KeyPair.load(jsch, privateKey, publicKey)
            val isEncrypted = parsed.isEncrypted
            parsed.dispose()
            if (isEncrypted) {
                val text = key.passphrase
                    ?: interaction.promptPassphrase(key.name)
                    ?: throw SshAuthCancelledException()
                passphrase = text.encodeToByteArray()
            }
            jsch.addIdentity(key.name, privateKey, publicKey, passphrase)
        } finally {
            privateKey.fill(0)
            passphrase?.fill(0)
        }
    }

    internal fun configure(
        session: Session,
        profile: HostProfile,
        options: SshConnectOptions,
        sockets: TrackingSocketFactory,
        prompts: AuthPrompts,
        interaction: SshInteraction,
    ) {
        session.setSocketFactory(sockets)
        session.setDaemonThread(true)
        // The real target, never the tunnel's 127.0.0.1:<port>.
        session.hostKeyAlias = canonicalHostKeyId(profile.hostname, profile.port)
        // JSch reads the login with the connect timeout and sets its own again once logged in.
        session.hostKeyRepository = TofuHostKeyRepository(verifier, profile.hostname, profile.port, interaction) {
            sockets.setReadTimeout(options.loginTimeoutMs)
        }
        // The repository asks the user; JSch then only has to obey.
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig(
            "PreferredAuthentications",
            when (profile.authMethod) {
                // The others after the key: servers may want a second factor, or not know the key yet.
                AuthMethod.KEY -> "publickey,keyboard-interactive,password"
                AuthMethod.PASSWORD -> "password,keyboard-interactive"
                AuthMethod.ASK_EVERY_TIME -> "keyboard-interactive,password"
            },
        )
        // Not in JSch's default offer, but all that some hardened servers accept.
        for (direction in listOf("cipher.c2s", "cipher.s2c")) {
            session.setConfig(direction, "${session.getConfig(direction)},${CryptoBootstrap.CHACHA20_POLY1305}")
        }
        session.userInfo = prompts
        session.serverAliveCountMax = KEEP_ALIVE_MAX_MISSED
        session.serverAliveInterval = keepAliveMillis(options.effectiveKeepAliveSeconds(profile.keepAliveSeconds))
    }

    /** [Session.connect], but a cancellation also interrupts the socket and any open prompt. */
    private suspend fun connect(
        session: Session,
        profile: HostProfile,
        sockets: TrackingSocketFactory,
        prompts: AuthPrompts,
        options: SshConnectOptions,
    ) = coroutineScope {
        var isConnected = false
        val watcher = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!isConnected) sockets.abort()
            }
        }
        try {
            runInterruptible(Dispatchers.IO) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (profile.authMethod == AuthMethod.PASSWORD && !profile.password.isNullOrEmpty()) {
                    applySessionPassword(session, profile.password.encodeToByteArray())
                }
                try {
                    session.connect(options.connectTimeoutMs)
                } finally {
                    // Drop any retained password reference if Session.connect() threw before its own finally bzero.
                    session.setPassword(ByteArray(0))
                }
            }
            isConnected = true
        } catch (e: JSchException) {
            throw when {
                prompts.isCancelled -> SshAuthCancelledException().apply { initCause(e) }
                // JSch says "Auth fail" also when the connection broke during the login. If the stored password was
                // refused before that, it stays a refusal: a reconnect would send that password once more.
                sockets.isBroken && !prompts.isStoredPasswordRefused && e.message.orEmpty().startsWith("Auth fail") ->
                    IOException("The connection was lost while logging in", e)
                else -> e
            }
        } finally {
            watcher.cancel()
        }
    }

    internal companion object {
        const val LOOPBACK = "127.0.0.1"

        /** As OpenSSH: a connection is lost after three unanswered keepalives. */
        const val KEEP_ALIVE_MAX_MISSED = 3

        /** Copies [passwordBytes] into [session] and always zeroes the caller's transient buffer. */
        internal fun applySessionPassword(session: Session, passwordBytes: ByteArray) {
            try {
                session.setPassword(passwordBytes)
            } finally {
                passwordBytes.fill(0)
            }
        }

        /** The host name without the brackets an IPv6 address may be written in. */
        fun connectName(profile: HostProfile): String =
            profile.hostname.trim().removePrefix("[").removeSuffix("]")
    }
}

private fun keepAliveMillis(seconds: Int): Int =
    (seconds.coerceAtLeast(0) * 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private class JschLink(
    override val session: Session,
    private val sockets: TrackingSocketFactory,
    override val remoteAddress: String,
) : SshLink {

    override val isConnected: Boolean get() = session.isConnected
    override val lastReadAtNanos: Long get() = sockets.lastReadAtNanos
    override val isAwaitingData: Boolean get() = sockets.isAwaitingData

    @Synchronized
    override fun setKeepAliveSeconds(seconds: Int): Boolean {
        val old = session.serverAliveInterval
        val new = keepAliveMillis(seconds)
        try {
            session.serverAliveInterval = new
        } catch (_: JSchException) {
            // The socket is closed already.
            return false
        }
        return new > 0 && (old == 0 || new < old)
    }

    override fun setOnLost(listener: () -> Unit) = sockets.setOnLost(listener)

    override fun probe() = session.sendKeepAliveMsg()

    override fun disconnect() {
        sockets.expectClose()
        session.disconnect()
    }

    override fun abort() {
        // First, as it ends any I/O on the socket: JSch says goodbye to every channel, and would wait
        // behind a write that is stuck.
        sockets.abort()
        session.disconnect()
    }
}

/**
 * Opens the connection's TCP socket, with the kernel's keepalive on: it is all that watches the
 * connection while SSH keepalives are off in the background. Also watches what arrives on it.
 */
internal class TrackingSocketFactory(
    private val connectTimeoutMs: Int,
    private val onBeforeConnect: ((Socket, InetAddress) -> Unit)? = null,
    private val onConnectFailed: (() -> Unit)? = null,
    private val resolveAddresses: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val openSocket: () -> Socket = ::Socket,
    private val nanoTime: () -> Long = System::nanoTime,
) : SocketFactory {

    private var current: Socket? = null
    private var isAborted = false

    /** The address that answered, once connected. */
    @Volatile
    var remoteAddress: String? = null
        private set

    /** See [SshLink.lastReadAtNanos]. */
    @Volatile
    var lastReadAtNanos: Long = System.nanoTime()
        private set

    /** See [SshLink.isAwaitingData]. */
    @Volatile
    var isAwaitingData = false
        private set

    /** The connection ended or failed while it was in use. */
    @Volatile
    var isBroken = false
        private set

    private val isEnded = AtomicBoolean()

    @Volatile
    private var isCloseExpected = false

    // Guarded by this.
    private var onLost: (() -> Unit)? = null
    private var isLost = false

    /** See [SshLink.setOnLost]. */
    fun setOnLost(listener: () -> Unit) {
        val hasEnded = synchronized(this) {
            onLost = listener
            isLost
        }
        if (hasEnded) listener()
    }

    /** The connection is about to be closed on purpose, which [setOnLost]'s listener isn't told. */
    fun expectClose() {
        isCloseExpected = true
    }

    /** JSch closes the input whenever the session ends, whoever ended it. */
    private fun onInputClosed() {
        if (!isEnded.compareAndSet(false, true) || isCloseExpected) return
        val listener = synchronized(this) {
            isLost = true
            onLost
        }
        listener?.invoke()
    }

    override fun createSocket(host: String, port: Int): Socket {
        val addresses = resolveAddresses(host)
        if (addresses.isEmpty()) throw IOException("$host has no address")
        val hasDeadline = connectTimeoutMs > 0
        val deadlineNanos = if (hasDeadline) nanoTime() + connectTimeoutMs * 1_000_000L else 0L
        var failure: IOException? = null
        for (index in addresses.indices) {
            val attemptTimeoutMs = if (hasDeadline) {
                val remainingMs = (deadlineNanos - nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) {
                    val timeout = SocketTimeoutException("Connection to $host:$port timed out")
                    failure?.let(timeout::addSuppressed)
                    throw timeout
                }
                val remainingAddresses = addresses.size - index
                ((remainingMs + remainingAddresses - 1) / remainingAddresses)
                    .coerceIn(1L, remainingMs)
                    .toInt()
            } else {
                0
            }
            val address = addresses[index]
            val socket = track(openSocket())
            try {
                socket.keepAlive = true
                socket.tcpNoDelay = true
                onBeforeConnect?.invoke(socket, address)
                socket.connect(InetSocketAddress(address, port), attemptTimeoutMs)
                remoteAddress = socket.inetAddress.hostAddress
                return socket
            } catch (e: IOException) {
                onConnectFailed?.invoke()
                runCatching { socket.close() }
                failure?.let(e::addSuppressed)
                failure = e
            } catch (e: Throwable) {
                onConnectFailed?.invoke()
                runCatching { socket.close() }
                throw e
            }
        }
        throw failure ?: IOException("$host has no address")
    }

    override fun getInputStream(socket: Socket): InputStream = WatchedInput(socket.getInputStream())

    override fun getOutputStream(socket: Socket): OutputStream = WatchedOutput(socket.getOutputStream())

    /** For reads on the current socket from now on. */
    @Synchronized
    fun setReadTimeout(timeoutMs: Int) {
        try {
            current?.soTimeout = timeoutMs
        } catch (_: SocketException) {
            // Closed: the login fails on its next read.
        }
    }

    /** Closes the socket, which ends any I/O on it, and refuses to open another. */
    @Synchronized
    fun abort() {
        isCloseExpected = true
        isAborted = true
        runCatching { current?.close() }
    }

    @Synchronized
    private fun track(socket: Socket): Socket {
        if (isAborted) throw IOException("The connection attempt was cancelled")
        current = socket
        return socket
    }

    private inner class WatchedInput(stream: InputStream) : FilterInputStream(stream) {

        override fun read(): Int = watch { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = watch { super.read(b, off, len) }

        override fun close() {
            try {
                super.close()
            } finally {
                onInputClosed()
            }
        }

        private inline fun watch(read: () -> Int): Int {
            isAwaitingData = true
            try {
                return read().also { if (it >= 0) lastReadAtNanos = System.nanoTime() else isBroken = true }
            } catch (e: IOException) {
                isBroken = true
                throw e
            } finally {
                isAwaitingData = false
            }
        }
    }

    private inner class WatchedOutput(stream: OutputStream) : FilterOutputStream(stream) {

        // Not super: that writes byte by byte.
        override fun write(b: ByteArray, off: Int, len: Int) = try {
            out.write(b, off, len)
        } catch (e: IOException) {
            isBroken = true
            throw e
        }
    }
}

/**
 * Accepts only the single loopback socket opened by our own [TrackingSocketFactory], then closes
 * the listening socket and triggers [onAccepted] immediately so no other local app can use the
 * ephemeral ProxyJump forward while SSH KEX or interactive prompts wait.
 */
internal class OneShotServerSocket(
    port: Int,
    private val bindAddr: InetAddress,
    private val expectedClientPort: () -> Int,
    private val onAccepted: () -> Unit,
) : ServerSocket(port, 1, bindAddr) {

    private val accepted = AtomicBoolean(false)

    override fun accept(): Socket {
        while (true) {
            if (accepted.get()) {
                runCatching { close() }
                throw IOException("One-shot jump forward already used")
            }
            val client = super.accept()
            val expected = expectedClientPort()
            if (
                expected != 0 &&
                client.inetAddress == bindAddr &&
                client.port == expected &&
                accepted.compareAndSet(false, true)
            ) {
                runCatching { close() }
                onAccepted()
                return client
            }
            runCatching { client.close() }
        }
    }
}

/** Passes JSch's login prompts on to the user. Called on the connecting thread, which waits. */
internal class AuthPrompts(
    private val profile: HostProfile,
    private val interaction: SshInteraction,
) : UserInfo, UIKeyboardInteractive {

    private var typedPassword: String? = null

    /** Once set, nothing is asked any more: JSch would go on to the next login method. */
    @Volatile
    var isCancelled = false
        private set

    /** Whether the server has turned down the password stored with the host: JSch tries that one before it asks. */
    @Volatile
    var isStoredPasswordRefused = false
        private set

    private val hasStoredPassword: Boolean
        get() = profile.authMethod == AuthMethod.PASSWORD && !profile.password.isNullOrEmpty()

    override fun promptPassword(message: String?): Boolean {
        if (hasStoredPassword) isStoredPasswordRefused = true
        typedPassword = ask { interaction.promptPassword(profile.displayTitle, profile.username) }
        return typedPassword != null
    }

    override fun getPassword(): String? = typedPassword.also { typedPassword = null }

    override fun promptKeyboardInteractive(
        destination: String?,
        name: String?,
        instruction: String?,
        prompt: Array<String>,
        echo: BooleanArray,
    ): Array<String>? {
        // A message without questions, which still has to be answered.
        if (prompt.isEmpty()) return emptyArray()
        // Only what JSch would have answered with the stored password. Other questions are a second factor.
        if (hasStoredPassword && prompt.size == 1 && !echo.getOrElse(0) { false } &&
            "password:" in prompt[0].lowercase(Locale.ROOT)
        ) {
            isStoredPasswordRefused = true
        }
        if (prompt.size > MAX_KBI_PROMPTS) {
            isCancelled = true
            return null
        }
        val fields = prompt.mapIndexed { index, text ->
            KeyboardInteractiveField(
                prompt = sanitizeServerPromptText(text, MAX_KBI_LABEL_CHARS),
                echo = echo.getOrElse(index) { false },
            )
        }
        val safeName = sanitizeServerPromptText(name, MAX_KBI_LABEL_CHARS)
        val safeInstruction = sanitizeServerPromptText(instruction, MAX_KBI_INSTRUCTION_CHARS, allowNewlines = true)
        return ask {
            interaction.promptKeyboardInteractive(
                hostLabel = profile.displayTitle,
                username = profile.username,
                name = safeName,
                instruction = safeInstruction,
                fields = fields,
            )
        }?.toTypedArray()
    }

    internal companion object {
        const val MAX_KBI_PROMPTS = 16
        const val MAX_KBI_LABEL_CHARS = 256
        const val MAX_KBI_INSTRUCTION_CHARS = 2048
    }

    private fun <T : Any> ask(question: suspend () -> T?): T? {
        if (isCancelled) return null
        return runBlocking { question() }.also { if (it == null) isCancelled = true }
    }

    // The key was decrypted before connecting.
    override fun promptPassphrase(message: String?): Boolean = false

    override fun getPassphrase(): String? = null

    // Only asked about host keys, which TofuHostKeyRepository decides.
    override fun promptYesNo(message: String?): Boolean = false

    override fun showMessage(message: String?) = Unit
}

/** Bounds server-supplied prompt text and strips control and BiDi override/isolate characters. */
internal fun sanitizeServerPromptText(raw: String?, maxChars: Int, allowNewlines: Boolean = false): String {
    if (raw.isNullOrEmpty() || maxChars <= 0) return ""
    val scanLimit = minOf(raw.length, maxChars * 4)
    val out = StringBuilder(minOf(raw.length, maxChars))
    for (index in 0 until scanLimit) {
        if (out.length >= maxChars) break
        val ch = raw[index]
        if (isDisallowedPromptChar(ch, allowNewlines)) continue
        out.append(ch)
    }
    return out.toString()
}

private fun isDisallowedPromptChar(ch: Char, allowNewlines: Boolean): Boolean {
    val code = ch.code
    if (ch == '\n') return !allowNewlines
    if (ch == '\t') return false
    if (code < 0x20 || code in 0x7F..0x9F) return true
    return code == 0x061C || code == 0x200E || code == 0x200F ||
        code in 0x202A..0x202E || code in 0x2066..0x2069
}
