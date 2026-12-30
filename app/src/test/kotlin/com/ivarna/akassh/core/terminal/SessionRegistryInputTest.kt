package com.ivarna.akassh.core.terminal

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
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
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit

/** What composed and pasted text looks like when it reaches the remote shell. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SessionRegistryInputTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val shell = RecordingShell()
    private lateinit var registry: SessionRegistry

    private class RecordingShell : ShellChannel {
        private val sink = PipedOutputStream()
        private val written = ByteArrayOutputStream()
        val received: String get() = written.toString("UTF-8").replace("\r", "<CR>")
        override val input = PipedInputStream(sink)
        override val output get() = written
        override fun connect(size: TerminalSize, timeoutMs: Int) = Unit
        override fun resize(size: TerminalSize) = Unit
        override fun awaitExit() = ShellExit(0, "Done")
        override fun close() = sink.close()
    }

    private object Connector : SshConnector {
        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease = FakeLease(profile)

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
    fun setUp() {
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
            scope = CoroutineScope(Dispatchers.IO),
            createSsh = { profile, onState ->
                SshShellTransport(
                    Connector, profile, vault, FakeInteraction(), SshConnectOptions(), onState, Dispatchers.IO,
                ) { shell }
            },
            createMosh = { _, _ -> error("Never used") },
            startTunnels = { _, _ -> },
            onCountChanged = {},
        )
        registry.openSession(ctx, host("web"))
        tab.session.updateSize(80, 24)
        awaitTrue { tab.connectionState == SessionConnectionState.CONNECTED }
    }

    @After
    fun tearDown() {
        registry.closeAll(ctx)
    }

    private val tab: ManagedSession get() = registry.sessions.value.single()

    private fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out, the shell got: ${shell.received.take(200)}" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
    }

    private fun setClip(clip: ClipData) = ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)

    @Test
    fun twoSendsInARow_keepTheirOwnEnter() {
        assertTrue(registry.sendComposedInput(tab.id, "cmd1"))
        assertTrue(registry.sendComposedInput(tab.id, "cmd2"))
        Thread.sleep(20)
        assertTrue(registry.sendComposedInput(tab.id, "cmd3"))
        Thread.sleep(400)
        assertEquals("cmd1<CR>cmd2<CR>cmd3<CR>", shell.received)
    }

    @Test
    fun pasteDuringASend_waits() {
        setClip(ClipData.newPlainText("clip", "PASTED"))
        assertTrue(registry.sendComposedInput(tab.id, "cmd1"))
        tab.session.onPasteTextFromClipboard()
        Thread.sleep(400)
        assertEquals("cmd1<CR>PASTED", shell.received)
    }
}
