package com.ivarna.akassh.ui.screens

import android.app.Application
import android.content.ComponentName
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLease
import com.ivarna.akassh.core.ssh.ShellChannel
import com.ivarna.akassh.core.ssh.ShellExit
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.SshShellTransport
import com.ivarna.akassh.core.ssh.TerminalSize
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.terminal.ManagedSession
import com.ivarna.akassh.core.terminal.SessionConnectionState
import com.ivarna.akassh.core.terminal.SessionRegistry
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.ui.theme.AkaSshTheme
import com.termux.view.TerminalView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.robolectric.Shadows
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** The real [TerminalScreen] and [SessionRegistry], with shells that record what they are sent. */
abstract class TerminalScreenHarness {

    protected val compose = createAndroidComposeRule<ComponentActivity>()
    protected val app: Application get() = ApplicationProvider.getApplicationContext()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(
        object : ExternalResource() {
            override fun before() {
                Shadows.shadowOf(app.packageManager)
                    .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
                Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            }
        },
    ).around(compose)

    @get:Rule
    val temp = TemporaryFolder()

    /** Prints nothing, and ends as a lost connection once [drop] is called. */
    internal class Shell : ShellChannel {
        private val dropped = CountDownLatch(1)
        private val written = ByteArrayOutputStream()

        /** What the remote side got so far, with a readable carriage return. */
        val received: String get() = written.toString("UTF-8").replace("\r", "<CR>")

        fun drop() = dropped.countDown()

        override val input = object : InputStream() {
            override fun read(): Int {
                dropped.await()
                return -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int = read()
        }
        override val output get() = written
        override fun connect(size: TerminalSize, timeoutMs: Int) = Unit
        override fun resize(size: TerminalSize) = Unit
        override fun awaitExit() = ShellExit(-1, "The connection was lost")
        override fun close() = dropped.countDown()
    }

    internal val shells = CopyOnWriteArrayList<Shell>()

    /** Connecting waits for it. */
    @Volatile
    protected var connectGate = CountDownLatch(0)

    @Volatile
    protected var connectFails = false

    protected lateinit var registry: SessionRegistry

    /** Whether the terminal is on screen, or another screen or the app lock instead of it. */
    protected var shown by mutableStateOf(true)

    private val connector = object : SshConnector {
        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease {
            connectGate.await()
            if (connectFails) throw IOException("refused")
            return FakeLease(profile)
        }

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = error("Never used")
    }

    @Before
    fun setUpRegistry() {
        val plain = object : VaultCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(ciphertext: ByteArray) = ciphertext
        }
        val vault = VaultRepository(File(temp.root, "vault.enc"), plain, ioDispatcher = Dispatchers.Unconfined)
        runBlocking {
            vault.unlock()
            vault.upsertHost(host("web"))
        }
        registry = SessionRegistry(
            vault = vault,
            scope = CoroutineScope(Dispatchers.Unconfined),
            createSsh = { profile, onState ->
                SshShellTransport(
                    connector, profile, vault, FakeInteraction(), SshConnectOptions(), onState, Dispatchers.IO,
                ) { Shell().also { shells += it } }
            },
            createMosh = { _, power -> MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power) },
            startTunnels = { _, _ -> },
            onCountChanged = {},
        )
    }

    @After
    fun closeSessions() {
        connectGate.countDown()
        compose.runOnUiThread { registry.closeAll(app) }
    }

    /** Opens a tab and shows the screen. */
    protected fun open() {
        registry.openSession(app, host("web"))
        compose.setContent {
            AkaSshTheme { if (shown) TerminalScreen(registry, false, {}, {}, {}, {}, {}, {}) }
        }
    }

    protected fun openConnected() {
        open()
        pumpUntil { tab.connectionState == SessionConnectionState.CONNECTED }
    }

    protected val tab: ManagedSession get() = registry.sessions.value.single()

    /** Runs the main thread until [condition] holds. */
    protected fun pumpUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out" }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            Thread.sleep(5)
        }
        compose.waitForIdle()
    }

    protected val focusedView: View? get() = compose.activity.window.decorView.findFocus()

    protected val terminal: TerminalView get() = checkNotNull(find(compose.activity.window.decorView))

    private fun find(view: View): TerminalView? = view as? TerminalView
        ?: (view as? ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) }
        }
}
