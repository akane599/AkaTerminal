package com.ivarna.akassh.core.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import com.ivarna.akassh.BuildConfig
import com.ivarna.akassh.R
import com.ivarna.akassh.core.mosh.MoshConnectionState
import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.mosh.MoshStatus
import com.ivarna.akassh.core.ssh.SshShellTransport
import com.ivarna.akassh.core.ssh.SshTransportState
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.VaultAccessGate
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.VaultState
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "SessionRegistry"

enum class SessionConnectionState {
    CONNECTING,
    CONNECTED,

    /** Mosh only: waiting for the server's first answer after a pause or on a new network. */
    SYNCING,

    /** Final for this connection; [SessionRegistry.reconnectSession] makes a new one. */
    DISCONNECTED,
}

/** What a transport last reported about its connection. */
internal data class SessionStatus(
    val state: SessionConnectionState,
    val note: String? = null,
    val needsAttention: Boolean = false,
    val rttMs: Int? = null,
    val isRetryable: Boolean = true,
)

internal fun SshTransportState.toSessionStatus(): SessionStatus = when (this) {
    SshTransportState.Connecting -> SessionStatus(SessionConnectionState.CONNECTING, "Connecting…")
    SshTransportState.Connected -> SessionStatus(SessionConnectionState.CONNECTED)
    is SshTransportState.Disconnected ->
        SessionStatus(SessionConnectionState.DISCONNECTED, reason, needsAttention = true, isRetryable = isRetryable)
}

internal fun MoshStatus.toSessionStatus(): SessionStatus {
    val silence = if (lastHeardElapsedMs > 0) " (${lastHeardElapsedMs / 1000}s)" else ""
    val (sessionState, note) = when (state) {
        MoshConnectionState.CONNECTING -> SessionConnectionState.CONNECTING to (errorReason ?: "Connecting…")
        MoshConnectionState.CONNECTED -> SessionConnectionState.CONNECTED to
            (errorReason ?: "No answer".takeIf { silence.isNotEmpty() })?.plus(silence)
        MoshConnectionState.SYNCING -> SessionConnectionState.SYNCING to (errorReason ?: "Syncing…") + silence
        MoshConnectionState.DISCONNECTED -> SessionConnectionState.DISCONNECTED to (errorReason ?: "Disconnected")
    }
    return SessionStatus(sessionState, note, needsAttention, rttMs)
}

/**
 * The unsent text of one tab's compose bar, on the main thread only. It can hold a secret: it stays in
 * memory and goes with its tab. Not a data class, so that toString() can't show it.
 */
class ComposeDraft {
    var text: String = ""

    /** What was last cleared or sent, to be brought back; null when there is nothing to restore. */
    var undo: String? = null
}

/**
 * A terminal tab.
 *
 * @property id stays the same when the tab reconnects, unlike [session]
 * @property statusNote a short text on the connection for the user, null when all is well
 * @property needsAttention the user should be told: the server is silent, or the session was cut off
 * @property cleanExit the remote shell ended with status 0, so there is nothing to reconnect
 * @property composeDraft stays the same when the tab reconnects
 */
data class ManagedSession(
    val id: String,
    val session: TerminalSession,
    val hostProfile: HostProfile,
    val title: String,
    val protocol: ConnectionProtocol,
    val connectionState: SessionConnectionState,
    val statusNote: String? = null,
    val needsAttention: Boolean = false,
    val rttMs: Int? = null,
    val cleanExit: Boolean = false,
    val composeDraft: ComposeDraft = ComposeDraft(),
    internal val sshTransport: SshShellTransport? = null,
    internal val moshTransport: MoshSspTransport? = null,
    internal val statusJob: Job? = null,
    internal val startAutoTunnels: Boolean = false,
    /** Whether this tab was opened for a host saved in the vault (not an ephemeral quick connect). */
    internal val isSavedHost: Boolean = false,
    /** Automatic reconnects since the tab was last connected. */
    internal val autoReconnects: Int = 0,
    /** The user is back and waiting, but the terminal has yet to process the end of the session. */
    internal val reconnectWhenFinished: Boolean = false,
    /** False after a refused login, see [SshTransportState.Disconnected]. */
    internal val isRetryable: Boolean = true,
    /** Pastes of one tab must not mix, nor wait for those of another. */
    internal val pasteDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    /** Held for a whole paste: where one suspends, the dispatcher alone would let the next one in. */
    internal val pasteMutex: Mutex = Mutex(),
    /** Pastes that are waiting for another app to deliver the copied file. */
    internal val pendingFiles: AtomicInteger = AtomicInteger(),
) {
    internal val isDisconnected: Boolean get() = connectionState == SessionConnectionState.DISCONNECTED

    internal fun with(status: SessionStatus): ManagedSession = copy(
        connectionState = status.state,
        statusNote = status.note,
        needsAttention = status.needsAttention,
        rttMs = status.rttMs,
        isRetryable = status.isRetryable,
        autoReconnects = if (status.state == SessionConnectionState.CONNECTED) 0 else autoReconnects,
        sshTransport = if (status.state == SessionConnectionState.DISCONNECTED) null else sshTransport,
        moshTransport = if (status.state == SessionConnectionState.DISCONNECTED) null else moshTransport,
    )
}

sealed interface OpenSessionResult {
    data class Opened(val sessionId: String) : OpenSessionResult
    data object MaxTabs : OpenSessionResult
    data object VaultLocked : OpenSessionResult
}

/**
 * The open terminal tabs, and the terminal view that shows the active one.
 *
 * Everything public belongs on the main thread, apart from reading the flows. A tab connects once it is
 * shown for the first time, as the remote terminal needs a size.
 *
 * @param createSsh the callback gets the transport's states, on any thread
 * @param startTunnels starts the rules of a host in the background; called on any thread
 * @param onCountChanged called on any thread when tabs open, reconnect, end or close
 * @param onDisconnected called on any thread when a session ends by itself
 * @param copyText puts text on the clipboard
 */
@MainThread
class SessionRegistry internal constructor(
    private val vault: VaultRepository,
    private val scope: CoroutineScope,
    private val createSsh: (HostProfile, (SshTransportState) -> Unit) -> SshShellTransport,
    private val createMosh: (HostProfile, MoshPowerState) -> MoshSspTransport,
    private val startTunnels: (HostProfile, List<PortForwardRule>) -> Unit,
    private val onCountChanged: (Context) -> Unit,
    private val onDisconnected: () -> Unit = {},
    private val copyText: (Context, String) -> Unit = ::copyToClipboard,
    private val vaultAccessGate: VaultAccessGate = VaultAccessGate { vault.state.value is VaultState.Unlocked },
    private val isAppForeground: () -> Boolean = { false },
    private val onSessionStarted: () -> Unit = {},
    private val isDebug: Boolean = BuildConfig.DEBUG,
    private val writeLog: (Int, String?, String?, Throwable?) -> Unit = ::logToAndroid,
) {
    // Transports report from their own threads, so every change is one atomic update that finds its tab
    // by session. That also keeps late news of a replaced connection away from its successor.
    private val _sessions = MutableStateFlow<List<ManagedSession>>(emptyList())
    val sessions: StateFlow<List<ManagedSession>> = _sessions.asStateFlow()

    private val _activeIndex = MutableStateFlow(NO_SESSION)

    /** -1 without tabs. Changes separately from [sessions], so it may be out of range for a moment. */
    val activeIndex: StateFlow<Int> = _activeIndex.asStateFlow()

    private val _isComposeBarOpen = MutableStateFlow(false)

    /** Kept here, like the drafts, as the terminal screen goes away for other screens and the app lock. */
    val isComposeBarOpen: StateFlow<Boolean> = _isComposeBarOpen.asStateFlow()

    val activeSession: ManagedSession? get() = sessions.value.getOrNull(activeIndex.value)

    /** All tabs, also those that ended and only show what was there. */
    val sessionCount: Int get() = sessions.value.size

    /** The tabs with a connection to keep alive. */
    val liveSessionCount: Int get() = sessions.value.count { !it.isDisconnected }

    private var attachedHost: TerminalHost? = null
    @Volatile private var appContext: Context? = null
    private var moshPowerState = MoshPowerState.FOREGROUND

    private val client = Client()

    init {
        scope.launch {
            vault.state.collect { state ->
                when (state) {
                    is VaultState.Unlocked -> scrubDeletedSavedHostCredentials(state.data.hosts)
                    is VaultState.Locked, is VaultState.Error -> onVaultLocked()
                }
            }
        }
    }

    /** Scrubs any pending plaintext credentials retained by unstarted transports. Thread-safe. */
    fun onVaultLocked() {
        for (managed in sessions.value) {
            managed.sshTransport?.scrubCredentials()
            managed.moshTransport?.scrubCredentials()
        }
    }

    private fun scrubDeletedSavedHostCredentials(savedHosts: List<HostProfile>) {
        val savedIds = savedHosts.mapTo(HashSet(savedHosts.size)) { it.id }
        for (managed in sessions.value) {
            if (managed.isSavedHost && managed.hostProfile.id !in savedIds) {
                managed.sshTransport?.scrubCredentials()
                managed.moshTransport?.scrubCredentials()
            }
        }
    }

    /** Opens a tab and switches to it. */
    fun openSession(ctx: Context, profile: HostProfile, startAutoTunnels: Boolean = true): OpenSessionResult {
        if (sessionCount >= MAX_TABS) return OpenSessionResult.MaxTabs
        // Also for hosts that aren't saved: their host keys are checked against the vault.
        if (!isVaultAccessible()) return OpenSessionResult.VaultLocked
        appContext = ctx.applicationContext

        val isSavedHost = vault.findHost(profile.id) != null
        val opened = create(UUID.randomUUID().toString(), profile, startAutoTunnels, isSavedHost)
        _sessions.update { it + opened }
        opened.statusJob?.start()
        activate(sessionCount - 1)
        onSessionStarted()
        onCountChanged(ctx)
        return OpenSessionResult.Opened(opened.id)
    }

    /**
     * Gives the tab a new connection, with the host's current settings if it is saved. While the vault
     * is locked it only says so on the tab.
     */
    fun reconnectSession(ctx: Context, sessionId: String) {
        val old = sessions.value.firstOrNull { it.id == sessionId } ?: return
        if (!isVaultAccessible()) {
            change(old.session) { it.copy(statusNote = "Unlock the vault to reconnect") }
            return
        }
        if (old.isSavedHost && vault.findHost(old.hostProfile.id) == null) {
            change(old.session) { it.copy(statusNote = "Host was deleted", needsAttention = true) }
            return
        }
        reconnect(ctx, old, autoReconnects = 0)
    }

    fun switchSession(index: Int) {
        if (index in sessions.value.indices) activate(index)
    }

    fun setComposeBarOpen(isOpen: Boolean) {
        _isComposeBarOpen.value = isOpen
    }

    fun closeSession(ctx: Context, index: Int) {
        val closed = sessions.value.getOrNull(index) ?: return
        _sessions.update { all -> all.filterNot { it.id == closed.id } }
        if (sessionCount == 0) setComposeBarOpen(false)
        release(closed)
        activate(activeIndexAfterClose(activeIndex.value, index, sessionCount))
        onCountChanged(ctx)
    }

    fun closeOtherSessions(ctx: Context, keepIndex: Int) {
        val kept = sessions.value.getOrNull(keepIndex) ?: return
        val closed = _sessions.getAndUpdate { all -> all.filter { it.id == kept.id } }.filter { it.id != kept.id }
        closed.forEach(::release)
        activate(0)
        onCountChanged(ctx)
    }

    fun closeAll(ctx: Context, notify: Boolean = true) {
        val closed = _sessions.getAndUpdate { emptyList() }
        setComposeBarOpen(false)
        activate(NO_SESSION)
        closed.forEach(::release)
        if (notify) onCountChanged(ctx)
    }

    /** Shows the active session in [view], now and whenever it changes, until [detachView]. */
    fun attachView(view: TerminalView) = attachHost(AndroidTerminalHost(view))

    internal fun attachHost(host: TerminalHost) {
        attachedHost = host
        showActiveSession()
    }

    fun detachView() {
        attachedHost = null
    }

    /**
     * Sends locally composed text to [sessionId] through the tab's serialized paste dispatcher
     * (bracketed paste when enabled by the remote program; ESC and C1 controls stripped).
     * When [pressEnter] is true, follows with a carriage return after [enterDelayMs] so remote
     * bracketed-paste consumers finish the paste before handling Enter.
     *
     * Returns false if nothing was sent, also while the tab is still connecting: text for a connection
     * that then fails would be lost.
     */
    fun sendComposedInput(
        sessionId: String,
        text: String,
        pressEnter: Boolean = true,
        enterDelayMs: Long = COMPOSE_ENTER_DELAY_MS,
    ): Boolean {
        if (text.isEmpty()) return false
        val managed = sessions.value.firstOrNull { it.id == sessionId } ?: return false
        if (managed.isDisconnected || managed.connectionState == SessionConnectionState.CONNECTING) return false
        launchPaste(managed, R.string.terminal_send_overtaken) {
            deliverComposedInput(managed.session, text, pressEnter, enterDelayMs)
        }
        return true
    }

    /**
     * Runs [paste] once everything pasted or composed for the tab before it is through. If that includes a file that
     * another app has yet to deliver and the terminal gets other input meanwhile, it shows [ifOvertaken] instead.
     */
    private fun launchPaste(managed: ManagedSession, @StringRes ifOvertaken: Int, paste: suspend () -> Unit): Job {
        val inputBefore = managed.session.userInputCount
        val waitsForFile = managed.pendingFiles.get() > 0
        return scope.launch(managed.pasteDispatcher) {
            try {
                managed.pasteMutex.withLock {
                    if (waitsForFile && managed.session.userInputCount != inputBefore) {
                        appContext?.let { toast(it, ifOvertaken) }
                    } else {
                        paste()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                Log.w(TAG, "Couldn't paste", e)
            }
        }
    }

    /** The text behind a clip's [uri], or null if its app refuses, sends too much or takes too long. */
    private suspend fun readClip(ctx: Context, uri: Uri): String? {
        val cancellation = CancellationSignal()
        // Not a child: it blocks in the other app, so after the timeout it can only be left behind.
        val reading = scope.async(Dispatchers.IO) {
            try {
                readText(ctx.contentResolver, uri, cancellation)
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't read the clip", e)
                null
            } catch (e: RuntimeException) {
                Log.w(TAG, "Couldn't read the clip", e)
                null
            }
        }
        return try {
            withTimeoutOrNull(CLIP_TIMEOUT_MS) { reading.await() }
        } finally {
            if (!reading.isCompleted) cancellation.cancel()
        }
    }

    /** Applies to open and future Mosh sessions. */
    fun applyMoshPowerState(state: MoshPowerState) {
        moshPowerState = state
        forEachLiveMosh { it.setPowerState(state) }
    }

    fun onNetworkChanged() = forEachLiveMosh { it.onNetworkChanged() }

    /**
     * Reconnects the SSH sessions that didn't end cleanly, if the user wants that: each one once per
     * call, and no more after [MAX_AUTO_RECONNECTS] failures in a row. Mosh sessions recover by themselves.
     */
    fun onForegroundReturn(ctx: Context) {
        if (!BatteryPreferences.isAutoReconnectForeground(ctx) || !isVaultAccessible()) return
        for (managed in sessions.value) {
            if (managed.isSavedHost && vault.findHost(managed.hostProfile.id) == null) continue
            if (managed.session.isRunning) {
                // Until the terminal has processed the end too, a clean exit isn't known to be one.
                if (managed.isDisconnected || managed.sshTransport?.isConnectionLost == true) {
                    change(managed.session) { it.copy(reconnectWhenFinished = true) }
                }
            } else if (isAutoReconnectable(managed)) {
                reconnect(ctx, managed, autoReconnects = managed.autoReconnects + 1)
            }
        }
    }

    /** For a session that the terminal knows has ended. */
    private fun isAutoReconnectable(managed: ManagedSession): Boolean =
        managed.protocol == ConnectionProtocol.SSH &&
            managed.isDisconnected &&
            // Only real drops (negative exit status) reconnect automatically: a shell that ended
            // with status 1 or 130 (e.g. Ctrl-C then exit) was closed by the user.
            managed.session.exitStatus < 0 &&
            // Else a dismissed prompt or a refused host key would come back on every return to the app.
            managed.isRetryable &&
            managed.autoReconnects < MAX_AUTO_RECONNECTS &&
            (!managed.isSavedHost || vault.findHost(managed.hostProfile.id) != null)

    private fun reconnect(ctx: Context, old: ManagedSession, autoReconnects: Int) {
        appContext = ctx.applicationContext
        val profile = if (old.isSavedHost) {
            vault.findHost(old.hostProfile.id) ?: run {
                change(old.session) { it.copy(statusNote = "Host was deleted", needsAttention = true) }
                return
            }
        } else {
            old.hostProfile.withoutSecrets()
        }
        val fresh = create(old.id, profile, old.startAutoTunnels, old.isSavedHost)
            .copy(autoReconnects = autoReconnects, composeDraft = old.composeDraft)
        _sessions.update { all -> all.map { if (it.id == old.id) fresh else it } }
        release(old)
        fresh.statusJob?.start()
        if (activeSession?.id == old.id) attachedHost?.replace(fresh.session)
        // A tab that isn't shown connects as well, with the size it had.
        val emulator = old.session.emulator
        if (emulator != null && fresh.session.emulator == null) {
            fresh.session.updateSize(emulator.mColumns, emulator.mRows)
        }
        onSessionStarted()
        onCountChanged(ctx)
    }

    /** The status job is returned unstarted: what it reports is lost until the tab is listed. */
    private fun create(
        id: String,
        profile: HostProfile,
        startAutoTunnels: Boolean,
        isSavedHost: Boolean,
    ): ManagedSession {
        val redactedProfile = profile.withoutSecrets()
        val unconnected = { session: TerminalSession ->
            ManagedSession(
                id = id,
                session = session,
                hostProfile = redactedProfile,
                title = redactedProfile.displayTitle,
                protocol = redactedProfile.protocol,
                connectionState = SessionConnectionState.CONNECTING,
                statusNote = "Connecting…",
                startAutoTunnels = startAutoTunnels,
                isSavedHost = isSavedHost,
            )
        }
        return when (profile.protocol) {
            ConnectionProtocol.SSH -> {
                lateinit var session: TerminalSession
                // Only called once the session has started the transport.
                val transport = createSsh(profile) { onStatus(session, it.toSessionStatus()) }
                session = TerminalSession(transport, TRANSCRIPT_ROWS, client)
                unconnected(session).copy(sshTransport = transport)
            }
            ConnectionProtocol.MOSH -> {
                val transport = createMosh(profile, moshPowerState)
                val session = TerminalSession(transport, TRANSCRIPT_ROWS, client)
                val statusJob = scope.launch(start = CoroutineStart.LAZY) {
                    transport.statusFlow.collect { onStatus(session, it.toSessionStatus()) }
                }
                unconnected(session).copy(moshTransport = transport, statusJob = statusJob)
            }
        }
    }

    private fun onStatus(session: TerminalSession, status: SessionStatus) {
        val before = change(session) { if (it.isDisconnected) it else it.with(status) } ?: return
        when {
            before.isDisconnected -> Unit
            status.state == SessionConnectionState.DISCONNECTED -> onEnded()
            before.connectionState == SessionConnectionState.CONNECTING &&
                status.state != SessionConnectionState.CONNECTING -> onFirstConnected(before)
        }
    }

    private fun onFirstConnected(managed: ManagedSession) {
        if (!isVaultAccessible()) return
        val profile = vault.findHost(managed.hostProfile.id) ?: return
        scope.launch {
            try {
                vault.markHostConnected(profile.id, System.currentTimeMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't save the time of the connection", e)
            }
        }
        // Only now: earlier, a password prompt that is dismissed would come right back for the tunnel.
        if (managed.protocol != ConnectionProtocol.SSH || !managed.startAutoTunnels) return
        val rules = (vault.state.value as? VaultState.Unlocked)?.data?.tunnels.orEmpty()
            .filter { it.hostId == profile.id && it.autoStartWithSession }
        if (rules.isNotEmpty()) startTunnels(profile, rules)
    }

    private fun onFinished(session: TerminalSession) {
        val isClean = session.exitStatus == 0
        val before = change(session) {
            it.copy(
                connectionState = SessionConnectionState.DISCONNECTED,
                // The transport usually got here first, and knows best.
                statusNote = if (it.isDisconnected) it.statusNote else endReason(it, isClean),
                needsAttention = !isClean,
                cleanExit = isClean,
                sshTransport = null,
                moshTransport = null,
                statusJob = null,
            )
        } ?: return
        before.statusJob?.cancel()
        if (!before.isDisconnected) onEnded()
        if (before.reconnectWhenFinished && isVaultAccessible()) {
            val ended = sessions.value.firstOrNull { it.session === session } ?: return
            val ctx = appContext ?: return
            if (isAutoReconnectable(ended)) reconnect(ctx, ended, autoReconnects = ended.autoReconnects + 1)
        }
    }

    /** A session is over, though its tab stays: nothing has to be kept alive for it any more. */
    private fun onEnded() {
        appContext?.let(onCountChanged)
        onDisconnected()
    }

    private fun endReason(managed: ManagedSession, isClean: Boolean): String =
        managed.moshTransport?.statusFlow?.value?.errorReason
            ?: if (isClean) "Session ended" else "The connection was lost"

    /** Returns what [transform] was applied to, or null if the session isn't in a tab any more. */
    private fun change(session: TerminalSession, transform: (ManagedSession) -> ManagedSession): ManagedSession? =
        _sessions.getAndUpdate { all -> all.map { if (it.session === session) transform(it) else it } }
            .firstOrNull { it.session === session }

    /** For sessions that aren't listed any more. Closes the transport too, started or not. */
    private fun release(managed: ManagedSession) {
        managed.statusJob?.cancel()
        managed.session.finishIfRunning()
    }

    private fun activate(index: Int) {
        _activeIndex.value = index
        showActiveSession()
    }

    private fun showActiveSession() {
        val host = attachedHost ?: return
        val session = activeSession?.session ?: return
        host.show(session)
    }

    private inline fun forEachLiveMosh(action: (MoshSspTransport) -> Unit) {
        sessions.value.filterNot { it.isDisconnected }.mapNotNull { it.moshTransport }.forEach(action)
    }

    private fun isVaultAccessible(): Boolean = vaultAccessGate.isVaultAccessible()

    /** One for all sessions. Called on the main thread. */
    private inner class Client : TerminalSessionClient {

        override fun onTextChanged(changedSession: TerminalSession) {
            if (changedSession === activeSession?.session) attachedHost?.onScreenUpdated()
        }

        override fun onSessionFinished(finishedSession: TerminalSession) = onFinished(finishedSession)

        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            // Servers can ask for it as well (OSC 52): only from the active tab while a terminal
            // view is attached in an unlocked foreground app (never behind VaultLockScreen or hidden).
            if (session !== activeSession?.session) return
            if (attachedHost == null || !isVaultAccessible() || !isAppForeground()) return
            appContext?.let { copyText(it, text) }
        }

        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val ctx = appContext ?: return
            val managed = sessions.value.firstOrNull { it.session === session } ?: return
            val text: String?
            val file: Uri?
            try {
                val item = clipboard(ctx)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return
                file = item.uri?.takeIf { item.text == null && it.scheme in FILE_SCHEMES }
                // Without a file to read, coerceToText only returns what the clip itself holds.
                text = if (file == null) item.coerceToText(ctx)?.toString() else null
            } catch (e: RuntimeException) {
                Log.w(TAG, "Couldn't read the clipboard", e)
                return
            }
            if (file != null) {
                val inputBefore = session.userInputCount
                launchPaste(managed, R.string.terminal_paste_overtaken) {
                    val read = readClip(ctx, file)
                    when {
                        read == null -> toast(ctx, R.string.terminal_paste_failed)
                        // It would land behind what was meant to follow it, perhaps in another program.
                        session.userInputCount != inputBefore -> toast(ctx, R.string.terminal_paste_overtaken)
                        read.isNotEmpty() -> session.emulator?.paste(read)
                    }
                }.also { job ->
                    managed.pendingFiles.incrementAndGet()
                    job.invokeOnCompletion { managed.pendingFiles.decrementAndGet() }
                }
            } else if (!text.isNullOrEmpty()) {
                launchPaste(managed, R.string.terminal_paste_overtaken) { session.emulator?.paste(text) }
            }
        }

        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun getTerminalCursorStyle(): Int = TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE

        override fun logError(tag: String?, message: String?) = log(Log.ERROR, tag, message)
        override fun logWarn(tag: String?, message: String?) = log(Log.WARN, tag, message)
        override fun logInfo(tag: String?, message: String?) = log(Log.INFO, tag, message)
        override fun logDebug(tag: String?, message: String?) = log(Log.DEBUG, tag, message)
        override fun logVerbose(tag: String?, message: String?) = log(Log.VERBOSE, tag, message)

        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
            if (!isDebug) return
            writeLog(Log.ERROR, tag, sanitizeEmulatorLog(message), e)
        }

        override fun logStackTrace(tag: String?, e: Exception?) = logStackTraceWithMessage(tag, "Stacktrace", e)

        private fun log(priority: Int, tag: String?, message: String?) {
            if (!isDebug) return
            writeLog(priority, tag, sanitizeEmulatorLog(message), null)
        }
    }

    companion object {
        const val MAX_TABS = 12
        const val TRANSCRIPT_ROWS = 4000
        internal const val MAX_AUTO_RECONNECTS = 3
        internal const val COMPOSE_ENTER_DELAY_MS = 35L

        /** For clips that have to be read from the app that set them. */
        internal const val MAX_CLIP_CHARS = 1024 * 1024
        internal const val CLIP_TIMEOUT_MS = 5_000L

        internal suspend fun deliverComposedInput(
            session: TerminalSession,
            text: String,
            pressEnter: Boolean,
            enterDelayMs: Long = COMPOSE_ENTER_DELAY_MS,
        ) {
            val emulator = session.emulator ?: return
            emulator.paste(text)
            if (pressEnter) {
                if (enterDelayMs > 0L) delay(enterDelayMs)
                session.write("\r")
            }
        }
        private const val NO_SESSION = -1
        /**
         * The active tab after tab [closed] was removed, leaving [sizeAfter]: the active tab stays active,
         * and if it was the closed one, the tab that took its place does, or the new last one.
         */
        internal fun activeIndexAfterClose(active: Int, closed: Int, sizeAfter: Int): Int = when {
            sizeAfter <= 0 || active < 0 -> NO_SESSION
            active == closed -> minOf(closed, sizeAfter - 1)
            active > closed -> active - 1
            else -> active
        }
    }
}

internal interface TerminalHost {
    fun show(session: TerminalSession)

    /** Like [show], but for a new connection of the tab in view, which the user may not be waiting for. */
    fun replace(session: TerminalSession) = show(session)
    fun onScreenUpdated()
}

private class AndroidTerminalHost(private val view: TerminalView) : TerminalHost {
    override fun show(session: TerminalSession) {
        attach(session)
        view.requestFocus()
    }

    override fun replace(session: TerminalSession) {
        attach(session)
        // Never from another field: what is being typed there would go to the new shell.
        if (view.rootView.findFocus() == null) view.requestFocus()
    }

    private fun attach(session: TerminalSession) {
        try {
            view.attachSession(session)
            view.onScreenUpdated()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't show the session", e)
        }
        // Without the focus the view gets neither touches nor the keyboard.
        view.isFocusable = true
        view.isFocusableInTouchMode = true
    }

    override fun onScreenUpdated() {
        view.onScreenUpdated()
    }
}

private const val OSC52_INVALID_LOG_PREFIX = "OSC Manipulate selection, invalid string"

private fun sanitizeEmulatorLog(message: String?): String {
    val text = message.orEmpty()
    return if (text.startsWith(OSC52_INVALID_LOG_PREFIX)) {
        "$OSC52_INVALID_LOG_PREFIX (redacted)"
    } else {
        text
    }
}

private fun logToAndroid(priority: Int, tag: String?, message: String?, error: Throwable?) {
    if (error != null) {
        Log.e(tag, message, error)
    } else {
        Log.println(priority, tag, message.orEmpty())
    }
}

private fun clipboard(ctx: Context): ClipboardManager? = ctx.getSystemService(ClipboardManager::class.java)

/** Clips with one of these are read from the app that set them, or from a file. */
private val FILE_SCHEMES = setOf(
    ContentResolver.SCHEME_CONTENT,
    ContentResolver.SCHEME_ANDROID_RESOURCE,
    ContentResolver.SCHEME_FILE,
)

/** Null for more than [SessionRegistry.MAX_CLIP_CHARS]. Blocks for as long as the app behind [uri] does. */
private fun readText(resolver: ContentResolver, uri: Uri, cancellation: CancellationSignal): String? {
    val file = resolver.openTypedAssetFileDescriptor(uri, "text/*", null, cancellation) ?: return null
    file.createInputStream().use { stream ->
        // Ends a read that is waiting for more.
        cancellation.setOnCancelListener { runCatching { stream.close() } }
        val reader = stream.reader()
        val text = StringBuilder()
        val buffer = CharArray(8 * 1024)
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) return text.toString()
            if (text.length + count > SessionRegistry.MAX_CLIP_CHARS) return null
            text.append(buffer, 0, count)
        }
    }
}

/** From any thread. */
private fun toast(ctx: Context, @StringRes text: Int) {
    Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
}

private fun copyToClipboard(ctx: Context, text: String) {
    try {
        clipboard(ctx)?.setPrimaryClip(ClipData.newPlainText("terminal", text)) ?: return
        // Android 13 and later confirm it themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(ctx, R.string.terminal_copied, Toast.LENGTH_SHORT).show()
        }
    } catch (e: RuntimeException) {
        // E.g. larger than a Binder transaction.
        Log.w(TAG, "Couldn't copy to the clipboard", e)
    }
}
