package com.ivarna.akassh.core.terminal

import com.ivarna.akassh.core.mosh.MoshConnectionState
import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.mosh.MoshStatus
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.SshShellTransport
import com.ivarna.akassh.core.ssh.SshTransportState
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.utils.FakePrefsContext
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultRepository
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The test plays the transports: they are never started, as no terminal is ever laid out. */
class SessionRegistryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = FakePrefsContext()
    private val web = host("web", name = "Web server")
    private val rule = PortForwardRule(
        "auto", "auto", "web", ForwardDirection.DYNAMIC, localPort = 1080, autoStartWithSession = true,
    )

    /** What each SSH transport reports its states to, oldest first. */
    private val sshStates = mutableListOf<(SshTransportState) -> Unit>()
    private val sshProfiles = mutableListOf<HostProfile>()
    private val moshPowerStates = mutableListOf<MoshPowerState>()
    private val startedTunnels = mutableListOf<String>()
    private val startedTunnelHosts = mutableListOf<HostProfile>()
    private var countChanges = 0
    private var disconnects = 0

    /** The live sessions at each count change. */
    private val liveCounts = mutableListOf<Int>()
    private val copied = mutableListOf<String>()
    private var appForeground = true

    private lateinit var vault: VaultRepository
    private lateinit var registry: SessionRegistry

    @Before
    fun setUp() {
        val plain = object : VaultCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(ciphertext: ByteArray) = ciphertext
        }
        vault = VaultRepository(File(temp.root, "vault.enc"), plain, ioDispatcher = Dispatchers.Unconfined)
        runBlocking {
            vault.unlock()
            vault.upsertHost(web)
            vault.upsertTunnel(rule)
            vault.upsertTunnel(rule.copy(id = "manual", autoStartWithSession = false))
            vault.upsertTunnel(rule.copy(id = "other", hostId = "db"))
        }
        registry = SessionRegistry(
            vault = vault,
            scope = CoroutineScope(Dispatchers.Unconfined),
            createSsh = { profile, onState ->
                sshStates += onState
                sshProfiles += profile
                SshShellTransport(NoConnector, profile, vault, FakeInteraction())
            },
            createMosh = { _, power ->
                moshPowerStates += power
                MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power)
            },
            startTunnels = { host, rules ->
                startedTunnelHosts += host
                startedTunnels += rules.map { it.id }
            },
            onCountChanged = {
                countChanges++
                liveCounts += registry.liveSessionCount
            },
            onDisconnected = { disconnects++ },
            copyText = { _, text -> copied += text },
            isAppForeground = { appForeground },
        )
    }

    private object NoConnector : SshConnector {
        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease = error("Never started")

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = error("Never started")
    }

    private fun open(profile: HostProfile = web): String =
        (registry.openSession(ctx, profile) as OpenSessionResult.Opened).sessionId

    private fun tab(id: String): ManagedSession = registry.sessions.value.single { it.id == id }

    private val ids: List<String> get() = registry.sessions.value.map { it.id }

    /** Has the main thread process the end of the session, as its message queue doesn't run here. */
    private fun finish(session: TerminalSession, exitStatus: Int) {
        TerminalSession::class.java
            .getDeclaredMethod("handleMessage", Int::class.java, Int::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(session, 4, exitStatus, "")
        assertFalse(session.isRunning)
        assertEquals(exitStatus, session.exitStatus)
    }

    private fun disconnect(id: String, exitStatus: Int, reason: String = "Gone") {
        sshStates.last()(SshTransportState.Disconnected(reason))
        finish(tab(id).session, exitStatus)
    }

    @Test
    fun `the active tab after closing one`() {
        fun after(active: Int, closed: Int, sizeAfter: Int) =
            SessionRegistry.activeIndexAfterClose(active, closed, sizeAfter)

        assertEquals("last one closed", -1, after(active = 0, closed = 0, sizeAfter = 0))
        assertEquals("none active", -1, after(active = -1, closed = 0, sizeAfter = 2))
        assertEquals("active first closed", 0, after(active = 0, closed = 0, sizeAfter = 2))
        assertEquals("active middle closed", 1, after(active = 1, closed = 1, sizeAfter = 2))
        assertEquals("active last closed", 1, after(active = 2, closed = 2, sizeAfter = 2))
        assertEquals("lower closed", 1, after(active = 2, closed = 0, sizeAfter = 2))
        assertEquals("higher closed", 0, after(active = 0, closed = 2, sizeAfter = 2))
    }

    @Test
    fun `opening adds a connecting tab and switches to it`() {
        val first = open()
        val second = open()

        assertEquals(listOf(first, second), ids)
        assertEquals(second, registry.activeSession?.id)
        assertEquals("Web server", tab(first).title)
        assertEquals(SessionConnectionState.CONNECTING, tab(first).connectionState)
        assertEquals(2, countChanges)
    }

    @Test
    fun `there is a limit to the tabs`() {
        repeat(SessionRegistry.MAX_TABS) { open() }

        assertEquals(OpenSessionResult.MaxTabs, registry.openSession(ctx, web))

        assertEquals(12, registry.sessionCount)
        assertEquals(12, sshStates.size)
        registry.closeSession(ctx, 0)
        open()
    }

    @Test
    fun `a locked vault opens nothing`() {
        vault.lock()
        assertEquals(OpenSessionResult.VaultLocked, registry.openSession(ctx, web))
        assertEquals(0, registry.sessionCount)
        assertEquals(0, countChanges)
    }

    @Test
    fun `closing tabs keeps the right one active`() {
        val (a, b, c) = List(3) { open() }
        registry.switchSession(1)
        registry.switchSession(7)
        assertEquals(b, registry.activeSession?.id)

        val closed = tab(a).session
        registry.closeSession(ctx, 0)
        assertEquals(b, registry.activeSession?.id)
        finish(closed, 0)
        assertEquals(listOf(b, c), ids)

        registry.closeSession(ctx, 0)
        assertEquals(c, registry.activeSession?.id)
        registry.closeSession(ctx, 0)
        assertNull(registry.activeSession)
        assertEquals(-1, registry.activeIndex.value)
        assertEquals(6, countChanges)
    }

    @Test
    fun `closing the others, or all`() {
        val kept = List(3) { open() }[1]
        registry.closeOtherSessions(ctx, 1)
        assertEquals(listOf(kept), ids)
        assertEquals(kept, registry.activeSession?.id)

        registry.closeAll(ctx)
        assertEquals(0, registry.sessionCount)
        assertEquals(-1, registry.activeIndex.value)
    }

    @Test
    fun `an SSH tab follows its transport`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        assertEquals(SessionConnectionState.CONNECTED, tab(id).connectionState)
        assertNull(tab(id).statusNote)
        assertFalse(tab(id).needsAttention)

        disconnect(id, exitStatus = -1, reason = "Connection reset")

        assertEquals(SessionConnectionState.DISCONNECTED, tab(id).connectionState)
        assertEquals("Connection reset", tab(id).statusNote)
        assertTrue(tab(id).needsAttention)
        assertFalse(tab(id).cleanExit)
        assertEquals(1, disconnects)
    }

    @Test
    fun `a session that ended isn't live any more, though its tab stays`() {
        val (a, b) = List(2) { open() }
        sshStates[0](SshTransportState.Connected)
        assertEquals(2, registry.liveSessionCount)

        // Noticed by the transport first, or only by the terminal.
        sshStates[0](SshTransportState.Disconnected("Gone"))
        assertEquals(1, registry.liveSessionCount)
        finish(tab(b).session, 0)

        assertEquals(0, registry.liveSessionCount)
        assertEquals(2, registry.sessionCount)
        assertEquals(listOf(1, 2, 1, 0), liveCounts)
        // The terminal's own news of an end that is known already.
        finish(tab(a).session, -1)
        assertEquals(listOf(1, 2, 1, 0), liveCounts)

        registry.reconnectSession(ctx, a)
        assertEquals(1, registry.liveSessionCount)
        assertEquals(1, liveCounts.last())
    }

    private class FakeTerminalHost : TerminalHost {
        var shown: TerminalSession? = null
        override fun show(session: TerminalSession) { shown = session }
        override fun onScreenUpdated() = Unit
    }

    @Test
    fun `only the tab in view may write to the clipboard`() {
        val (a, b) = List(2) { open() }
        registry.attachHost(FakeTerminalHost())
        tab(a).session.onCopyTextToClipboard("from the background")
        tab(b).session.onCopyTextToClipboard("in view")
        assertEquals(listOf("in view"), copied)

        registry.switchSession(0)
        tab(a).session.onCopyTextToClipboard("now in view")
        val closed = tab(b).session
        registry.closeSession(ctx, 1)
        closed.onCopyTextToClipboard("closed")
        assertEquals(listOf("in view", "now in view"), copied)
    }

    @Test
    fun `OSC 52 clipboard writes require attached view, unlocked vault, and foreground app`() {
        val id = open()
        // 1. Detached view (e.g., user switched to Hosts/Settings) -> blocked.
        tab(id).session.onCopyTextToClipboard("while detached")
        assertEquals(emptyList<String>(), copied)

        // 2. Attached + unlocked + foreground -> allowed.
        val host = FakeTerminalHost()
        registry.attachHost(host)
        tab(id).session.onCopyTextToClipboard("visible and unlocked")
        assertEquals(listOf("visible and unlocked"), copied)

        // 3. Attached + vault locked (e.g., VaultLockScreen) -> blocked.
        vault.lock()
        tab(id).session.onCopyTextToClipboard("while locked")
        assertEquals(listOf("visible and unlocked"), copied)

        // 4. Unlocked again, but app backgrounded / covered -> blocked.
        runBlocking { vault.unlock() }
        appForeground = false
        tab(id).session.onCopyTextToClipboard("while backgrounded")
        assertEquals(listOf("visible and unlocked"), copied)

        // 5. Foreground again, then view detached -> blocked.
        appForeground = true
        registry.detachView()
        tab(id).session.onCopyTextToClipboard("after detach")
        assertEquals(listOf("visible and unlocked"), copied)

        // 6. Re-attached while unlocked and foreground -> allowed again.
        registry.attachHost(host)
        tab(id).session.onCopyTextToClipboard("visible again")
        assertEquals(listOf("visible and unlocked", "visible again"), copied)
    }

    @Test
    fun `release builds suppress terminal-emulator logs and debug builds redact raw OSC 52 payloads`() {
        val logged = mutableListOf<Triple<Int, String?, String?>>()
        fun makeRegistry(isDebug: Boolean): Pair<SessionRegistry, TerminalSessionClient> {
            val reg = SessionRegistry(
                vault = vault,
                scope = CoroutineScope(Dispatchers.Unconfined),
                createSsh = { profile, _ -> SshShellTransport(NoConnector, profile, vault, FakeInteraction()) },
                createMosh = { _, power -> MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power) },
                startTunnels = { _, _ -> },
                onCountChanged = {},
                isAppForeground = { true },
                isDebug = isDebug,
                writeLog = { priority, tag, message, _ -> logged += Triple(priority, tag, message) },
            )
            val id = (reg.openSession(ctx, web) as OpenSessionResult.Opened).sessionId
            val session = reg.sessions.value.single { it.id == id }.session
            val clientField = TerminalSession::class.java.getDeclaredField("mClient").apply { isAccessible = true }
            return reg to (clientField.get(session) as TerminalSessionClient)
        }

        val sink = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) = Unit
            override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
            override fun onCopyTextToClipboard(text: String?) = Unit
            override fun onPasteTextFromClipboard() = Unit
            override fun onBell() = Unit
            override fun onColorsChanged() = Unit
        }
        val malformedOsc52 = "\u001b]52;c;RAW_SECRET_PAYLOAD_NOT_BASE64!!!\u0007".toByteArray(Charsets.UTF_8)

        // Release mode: all terminal-emulator log levels + malformed OSC 52 must be dropped.
        val (_, releaseClient) = makeRegistry(isDebug = false)
        releaseClient.logVerbose("Tag", "v")
        releaseClient.logDebug("Tag", "d")
        releaseClient.logInfo("Tag", "i")
        releaseClient.logWarn("Tag", "w")
        releaseClient.logError("Tag", "e")
        releaseClient.logStackTraceWithMessage("Tag", "boom", RuntimeException("x"))
        releaseClient.logStackTrace("Tag", RuntimeException("y"))
        val releaseEmulator = TerminalEmulator(sink, 80, 24, 100, releaseClient)
        releaseEmulator.append(malformedOsc52, malformedOsc52.size)
        assertEquals(emptyList<Triple<Int, String?, String?>>(), logged)

        // Debug mode: normal logs pass through, but raw malformed OSC 52 payloads are redacted.
        val (_, debugClient) = makeRegistry(isDebug = true)
        debugClient.logWarn("Tag", "harmless warning")
        val debugEmulator = TerminalEmulator(sink, 80, 24, 100, debugClient)
        debugEmulator.append(malformedOsc52, malformedOsc52.size)
        assertTrue(logged.any { it.third == "harmless warning" })
        assertTrue(
            "Expected redacted OSC 52 error log in debug build: $logged",
            logged.any { it.third == "OSC Manipulate selection, invalid string (redacted)" },
        )
        assertTrue(
            "Raw OSC 52 payload must never be logged even in debug builds: $logged",
            logged.none { it.third?.contains("RAW_SECRET_PAYLOAD_NOT_BASE64") == true },
        )
    }

    @Test
    fun `connecting starts the host's automatic tunnels and records the time`() {
        open()
        assertEquals(emptyList<String>(), startedTunnels)
        assertEquals(0L, vault.findHost("web")?.lastConnectedAt)

        sshStates.last()(SshTransportState.Connected)

        assertEquals(listOf("auto"), startedTunnels)
        assertTrue(checkNotNull(vault.findHost("web")).lastConnectedAt > 0)

        registry.openSession(ctx, web, startAutoTunnels = false)
        sshStates.last()(SshTransportState.Connected)
        assertEquals(listOf("auto"), startedTunnels)
    }

    @Test
    fun `an end that only the terminal noticed is shown too`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        finish(tab(id).session, -1)

        assertEquals(SessionConnectionState.DISCONNECTED, tab(id).connectionState)
        assertEquals("The connection was lost", tab(id).statusNote)
        // Closing its transport reports another end, which isn't news.
        sshStates.last()(SshTransportState.Disconnected("Closed"))
        assertEquals("The connection was lost", tab(id).statusNote)
        assertEquals(1, disconnects)
    }

    @Test
    fun `reconnecting replaces the session in place, with the host as it is now`() {
        val (a, b) = List(2) { open() }
        val old = tab(a).session
        runBlocking { vault.upsertHost(web.copy(name = "Renamed")) }

        registry.reconnectSession(ctx, a)

        assertEquals(listOf(a, b), ids)
        assertEquals(b, registry.activeSession?.id)
        assertNotSame(old, tab(a).session)
        assertEquals("Renamed", tab(a).title)
        assertEquals(SessionConnectionState.CONNECTING, tab(a).connectionState)

        // Whatever the old connection still has to say is not about the new one.
        sshStates.first()(SshTransportState.Disconnected("Closed"))
        finish(old, 0)
        assertEquals(SessionConnectionState.CONNECTING, tab(a).connectionState)
        assertFalse(tab(a).cleanExit)
    }

    @Test
    fun `reconnecting needs the vault`() {
        val id = open()
        val session = tab(id).session
        vault.lock()
        registry.reconnectSession(ctx, id)
        assertEquals(session, tab(id).session)
        assertEquals("Unlock the vault to reconnect", tab(id).statusNote)
    }

    @Test
    fun `a dropped session reconnects when the app returns`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        sshStates.last()(SshTransportState.Disconnected("Gone"))
        finish(tab(id).session, -1)
        registry.onForegroundReturn(ctx)

        assertEquals(2, sshProfiles.size)
        assertEquals(SessionConnectionState.CONNECTING, tab(id).connectionState)
        // Still at it, so there's nothing to do.
        registry.onForegroundReturn(ctx)
        assertEquals(2, sshProfiles.size)
    }

    @Test
    fun `a session whose end is still being processed reconnects right after`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        sshStates.last()(SshTransportState.Disconnected("Gone"))
        // The terminal doesn't know yet, so it could still be a clean exit.
        registry.onForegroundReturn(ctx)
        assertEquals(1, sshProfiles.size)

        finish(tab(id).session, -1)

        assertEquals(2, sshProfiles.size)
        assertEquals(SessionConnectionState.CONNECTING, tab(id).connectionState)
    }

    @Test
    fun `a session that turns out to have exited isn't reconnected right after`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        sshStates.last()(SshTransportState.Disconnected("Exited"))
        registry.onForegroundReturn(ctx)

        finish(tab(id).session, 0)

        assertEquals(1, sshProfiles.size)
        assertTrue(tab(id).cleanExit)
    }

    @Test
    fun `a clean exit is not reconnected`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        disconnect(id, exitStatus = 0, reason = "Exited with status 0")
        assertTrue(tab(id).cleanExit)
        assertFalse(tab(id).needsAttention)

        registry.onForegroundReturn(ctx)

        assertEquals(1, sshProfiles.size)
        assertEquals(SessionConnectionState.DISCONNECTED, tab(id).connectionState)
    }

    @Test
    fun `a normal non-zero shell exit is not reconnected automatically`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)
        disconnect(id, exitStatus = 130, reason = "Exited with status 130")
        assertFalse(tab(id).cleanExit)

        registry.onForegroundReturn(ctx)

        assertEquals(1, sshProfiles.size)
        assertEquals(SessionConnectionState.DISCONNECTED, tab(id).connectionState)
    }

    @Test
    fun `nothing reconnects by itself when that is turned off or the vault is locked`() {
        disconnect(open(), exitStatus = -1)
        BatteryPreferences.setAutoReconnectForeground(ctx, false)
        registry.onForegroundReturn(ctx)

        BatteryPreferences.setAutoReconnectForeground(ctx, true)
        vault.lock()
        registry.onForegroundReturn(ctx)
        assertEquals(1, sshProfiles.size)

        runBlocking { vault.unlock() }
        registry.onForegroundReturn(ctx)
        assertEquals(2, sshProfiles.size)
    }

    @Test
    fun `automatic reconnects give up after a few failures, until one works or the user asks`() {
        val id = open()
        fun returnOften() = repeat(10) {
            if (!tab(id).session.isRunning) registry.onForegroundReturn(ctx)
            if (tab(id).session.isRunning) disconnect(id, exitStatus = -1)
        }
        returnOften()
        assertEquals(1 + SessionRegistry.MAX_AUTO_RECONNECTS, sshProfiles.size)

        registry.reconnectSession(ctx, id)
        sshStates.last()(SshTransportState.Connected)
        returnOften()
        assertEquals(2 + 2 * SessionRegistry.MAX_AUTO_RECONNECTS, sshProfiles.size)
    }

    @Test
    fun `a refused login is only tried again when the user asks`() {
        val id = open()
        sshStates.last()(SshTransportState.Disconnected("Auth cancel", isRetryable = false))
        // On the way back before the terminal has processed the end, and after it.
        registry.onForegroundReturn(ctx)
        finish(tab(id).session, -1)
        repeat(3) { registry.onForegroundReturn(ctx) }
        assertEquals(1, sshProfiles.size)

        registry.reconnectSession(ctx, id)
        assertEquals(2, sshProfiles.size)
        disconnect(id, exitStatus = -1, reason = "timeout")
        registry.onForegroundReturn(ctx)
        assertEquals("a lost connection is", 3, sshProfiles.size)
    }

    @Test
    fun `Mosh sessions get the current power state and are not reconnected`() {
        registry.applyMoshPowerState(MoshPowerState.BACKGROUND_ECO)
        val id = open(web.copy(protocol = ConnectionProtocol.MOSH))
        assertEquals(listOf(MoshPowerState.BACKGROUND_ECO), moshPowerStates)
        assertEquals(ConnectionProtocol.MOSH, tab(id).protocol)
        registry.applyMoshPowerState(MoshPowerState.FOREGROUND)
        registry.onNetworkChanged()

        finish(tab(id).session, -1)
        registry.onForegroundReturn(ctx)

        assertEquals(SessionConnectionState.DISCONNECTED, tab(id).connectionState)
        assertEquals(1, moshPowerStates.size)
        registry.closeAll(ctx)
    }

    @Test
    fun `Mosh status texts`() {
        fun text(state: MoshConnectionState, silentMs: Long = 0, error: String? = null) =
            MoshStatus(state, silentMs, rttMs = 42, errorReason = error).toSessionStatus()

        assertEquals(
            SessionStatus(SessionConnectionState.CONNECTED, rttMs = 42),
            text(MoshConnectionState.CONNECTED),
        )
        assertEquals(
            SessionStatus(SessionConnectionState.CONNECTED, "No answer (8s)", needsAttention = true, rttMs = 42),
            text(MoshConnectionState.CONNECTED, silentMs = 8_400),
        )
        assertEquals("Syncing…", text(MoshConnectionState.SYNCING).note)
        assertEquals("Syncing… (8s)", text(MoshConnectionState.SYNCING, silentMs = 8_000).note)
        assertEquals("No route (8s)", text(MoshConnectionState.SYNCING, silentMs = 8_000, error = "No route").note)
        assertEquals("Connecting…", text(MoshConnectionState.CONNECTING).note)
        assertEquals(
            SessionStatus(SessionConnectionState.DISCONNECTED, "Killed", needsAttention = true, rttMs = 42),
            text(MoshConnectionState.DISCONNECTED, error = "Killed"),
        )
    }

    @Test
    fun `deleted saved host does not retain secrets or reconnect with deleted password`() {
        val secretHost = host("secret", name = "Secret host").copy(
            authMethod = AuthMethod.PASSWORD,
            password = "deleted-plaintext-password",
            startupCommand = "export API_TOKEN=secret123",
        )
        val secretRule = PortForwardRule(
            "secret-auto", "secret-auto", "secret", ForwardDirection.DYNAMIC, localPort = 1081, autoStartWithSession = true,
        )
        runBlocking {
            vault.upsertHost(secretHost)
            vault.upsertTunnel(secretRule)
        }

        val id = open(secretHost)
        // ManagedSession metadata must never retain plaintext secrets.
        assertNull(tab(id).hostProfile.password)
        assertEquals("", tab(id).hostProfile.startupCommand)

        // First connect still resolves the live vault profile for auto-start tunnels.
        sshStates.last()(SshTransportState.Connected)
        assertEquals(listOf("secret-auto"), startedTunnels)
        assertEquals("deleted-plaintext-password", startedTunnelHosts.last().password)

        // Locking the vault must scrub any pending credentials even on unstarted tabs.
        val unstartedId = open(secretHost)
        vault.lock()
        assertNull(tab(unstartedId).hostProfile.password)
        assertEquals("", tab(unstartedId).hostProfile.startupCommand)
        val retainedProfiles = collectHostProfiles(tab(unstartedId).sshTransport)
        assertTrue(
            "Unstarted transport must not retain plaintext secrets after vault lock: $retainedProfiles",
            retainedProfiles.all { it.password == null && it.startupCommand.isEmpty() },
        )

        runBlocking { vault.unlock() }
        disconnect(id, exitStatus = -1, reason = "Lost")
        assertNull("Disconnected SSH tab must drop sshTransport reference", tab(id).sshTransport)

        // Delete the host from the vault: neither manual reconnect nor foreground auto-reconnect may dial it.
        runBlocking { vault.deleteHost(secretHost.id) }
        assertNull(vault.findHost(secretHost.id))

        val dialsBeforeDelete = sshProfiles.size
        registry.reconnectSession(ctx, id)
        assertEquals(dialsBeforeDelete, sshProfiles.size)
        assertEquals("Host was deleted", tab(id).statusNote)
        assertTrue(tab(id).needsAttention)

        registry.onForegroundReturn(ctx)
        assertEquals(dialsBeforeDelete, sshProfiles.size)
    }

    @Test
    fun `quick connect tab strips secrets and reconnects without cached password`() {
        val quick = host("quick-ephemeral", name = "Quick").copy(
            authMethod = AuthMethod.PASSWORD,
            password = "ephemeral-password",
            startupCommand = "export QUICK_SECRET=1",
        )
        val id = open(quick)
        assertNull(tab(id).hostProfile.password)
        assertEquals("", tab(id).hostProfile.startupCommand)
        assertEquals("ephemeral-password", sshProfiles.last().password)

        disconnect(id, exitStatus = -1, reason = "Lost")
        assertNull(tab(id).sshTransport)

        registry.reconnectSession(ctx, id)
        assertEquals(2, sshProfiles.size)
        assertNull(sshProfiles.last().password)
        assertEquals("", sshProfiles.last().startupCommand)
    }

    @Test
    fun `disconnected mosh tab clears moshTransport reference`() {
        val id = open(web.copy(protocol = ConnectionProtocol.MOSH))
        assertTrue(tab(id).moshTransport != null)

        finish(tab(id).session, 0)
        assertEquals(SessionConnectionState.DISCONNECTED, tab(id).connectionState)
        assertNull("Disconnected Mosh tab must drop moshTransport reference", tab(id).moshTransport)
    }

    @Test
    fun `covered vault blocks open, reconnect, auto-reconnect, onFinished reconnect, and auto-start tunnels`() {
        var covered = false
        val coveredSshStates = mutableListOf<(SshTransportState) -> Unit>()
        val coveredSshProfiles = mutableListOf<HostProfile>()
        val coveredTunnels = mutableListOf<String>()
        val coveredRegistry = SessionRegistry(
            vault = vault,
            scope = CoroutineScope(Dispatchers.Unconfined),
            createSsh = { profile, onState ->
                coveredSshStates += onState
                coveredSshProfiles += profile
                SshShellTransport(NoConnector, profile, vault, FakeInteraction())
            },
            createMosh = { _, power -> MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power) },
            startTunnels = { _, rules -> coveredTunnels += rules.map { it.id } },
            onCountChanged = {},
            vaultAccessGate = { !covered && vault.state.value is com.ivarna.akassh.core.vault.VaultState.Unlocked },
            isAppForeground = { true },
        )

        val secretHost = web.copy(
            authMethod = AuthMethod.PASSWORD,
            password = "vault-secret-password",
            startupCommand = "uname -a",
        )
        runBlocking { vault.upsertHost(secretHost) }

        val droppedId = (coveredRegistry.openSession(ctx, secretHost) as OpenSessionResult.Opened).sessionId
        val connectingId = (coveredRegistry.openSession(ctx, secretHost) as OpenSessionResult.Opened).sessionId
        val pendingFinishId = (coveredRegistry.openSession(ctx, secretHost) as OpenSessionResult.Opened).sessionId
        assertEquals(3, coveredSshProfiles.size)

        // Mark pendingFinishId as reconnectWhenFinished while uncovered, then cover before finish arrives.
        coveredSshStates[2](SshTransportState.Connected)
        coveredSshStates[2](SshTransportState.Disconnected("Gone"))
        coveredRegistry.onForegroundReturn(ctx)
        assertEquals(3, coveredSshProfiles.size)

        // Drop droppedId completely.
        coveredSshStates[0](SshTransportState.Connected)
        coveredSshStates[0](SshTransportState.Disconnected("Lost"))
        finish(coveredRegistry.sessions.value.single { it.id == droppedId }.session, -1)
        coveredTunnels.clear()

        // Cover the unlocked vault behind VaultLockScreen.
        covered = true

        // 1. openSession rejected while covered.
        assertEquals(OpenSessionResult.VaultLocked, coveredRegistry.openSession(ctx, secretHost))

        // 2. Manual reconnectSession blocked while covered.
        coveredRegistry.reconnectSession(ctx, droppedId)
        assertEquals(3, coveredSshProfiles.size)
        assertEquals(
            "Unlock the vault to reconnect",
            coveredRegistry.sessions.value.single { it.id == droppedId }.statusNote,
        )

        // 3. Foreground auto-reconnect blocked while covered.
        coveredRegistry.onForegroundReturn(ctx)
        assertEquals(3, coveredSshProfiles.size)

        // 4. Deferred onFinished reconnect blocked while covered.
        finish(coveredRegistry.sessions.value.single { it.id == pendingFinishId }.session, -1)
        assertEquals(3, coveredSshProfiles.size)

        // 5. Completing connection while covered must NOT start autoStartWithSession tunnels.
        coveredSshStates[1](SshTransportState.Connected)
        assertEquals(emptyList<String>(), coveredTunnels)

        // Once uncovered (user authenticated), foreground return reconnects the dropped sessions.
        covered = false
        coveredRegistry.onForegroundReturn(ctx)
        assertEquals(5, coveredSshProfiles.size)
    }

    @Test
    fun `sendComposedInput rejects empty, unknown, and disconnected tabs and delivers bracketed paste`() {
        val id = open()
        sshStates.last()(SshTransportState.Connected)

        assertFalse(registry.sendComposedInput(id, "", pressEnter = true, enterDelayMs = 0L))
        assertFalse(registry.sendComposedInput("missing-id", "ls", pressEnter = true, enterDelayMs = 0L))
        assertTrue(registry.sendComposedInput(id, "ls", pressEnter = true, enterDelayMs = 0L))

        disconnect(id, exitStatus = 0)
        assertFalse(registry.sendComposedInput(id, "ls", pressEnter = true, enterDelayMs = 0L))

        val written = mutableListOf<String>()
        val lock = Any()
        val transport = object : com.termux.terminal.TerminalTransport {
            override fun start(columns: Int, rows: Int, listener: com.termux.terminal.TerminalTransport.Listener) {}
            override fun write(data: ByteArray, offset: Int, length: Int) {
                synchronized(lock) { written += String(data, offset, length, Charsets.UTF_8) }
            }
            override fun resize(columns: Int, rows: Int) {}
            override fun close() {}
        }
        val client = object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {}
            override fun onTitleChanged(changedSession: TerminalSession) {}
            override fun onSessionFinished(finishedSession: TerminalSession) {}
            override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
            override fun onPasteTextFromClipboard(session: TerminalSession?) {}
            override fun onBell(session: TerminalSession) {}
            override fun onColorsChanged(session: TerminalSession) {}
            override fun onTerminalCursorStateChange(state: Boolean) {}
            override fun getTerminalCursorStyle(): Int? = null
            override fun logError(tag: String?, message: String?) {}
            override fun logWarn(tag: String?, message: String?) {}
            override fun logInfo(tag: String?, message: String?) {}
            override fun logDebug(tag: String?, message: String?) {}
            override fun logVerbose(tag: String?, message: String?) {}
            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
            override fun logStackTrace(tag: String?, e: Exception?) {}
        }
        val session = TerminalSession(transport, 100, client)
        try {
            session.updateSize(80, 24)
            // Enable bracketed paste mode on the emulator.
            val enableBp = "\u001b[?2004h".toByteArray(Charsets.UTF_8)
            session.emulator.append(enableBp, enableBp.size)

            fun awaitOutput(expected: String) {
                val deadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < deadline) {
                    val joined = synchronized(lock) { written.joinToString("") }
                    if (joined == expected) return
                    Thread.sleep(10)
                }
                assertEquals(expected, synchronized(lock) { written.joinToString("") })
            }

            // Insert without Enter: bracketed, newline → CR, ESC stripped, no trailing CR.
            runBlocking {
                SessionRegistry.deliverComposedInput(
                    session = session,
                    text = "line1\n\u001bline2",
                    pressEnter = false,
                    enterDelayMs = 0L,
                )
            }
            awaitOutput("\u001b[200~line1\rline2\u001b[201~")

            synchronized(lock) { written.clear() }
            // Send with Enter: bracketed paste followed by separate CR.
            runBlocking {
                SessionRegistry.deliverComposedInput(
                    session = session,
                    text = "echo hi",
                    pressEnter = true,
                    enterDelayMs = 0L,
                )
            }
            awaitOutput("\u001b[200~echo hi\u001b[201~\r")
        } finally {
            session.finishIfRunning()
        }
    }

    private fun collectHostProfiles(root: Any?): List<HostProfile> {
        if (root == null) return emptyList()
        val found = mutableListOf<HostProfile>()
        val visited = java.util.IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (visited.put(current, true) != null) continue
            if (current is HostProfile) {
                found += current
                continue
            }
            val name = current.javaClass.name
            if (!name.startsWith("com.ivarna.akassh.")) continue
            var cls: Class<*>? = current.javaClass
            while (cls != null && cls.name.startsWith("com.ivarna.akassh.")) {
                for (field in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    field.isAccessible = true
                    field.get(current)?.let(queue::add)
                }
                cls = cls.superclass
            }
        }
        return found
    }
}
