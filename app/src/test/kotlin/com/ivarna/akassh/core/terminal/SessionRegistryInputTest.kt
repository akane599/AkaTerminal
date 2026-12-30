package com.ivarna.akassh.core.terminal

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.R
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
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

    /** Another app's provider: [text] once [answer] is open. */
    class ClipProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun getType(u: Uri) = "text/plain"
        override fun insert(u: Uri, v: ContentValues?) = null
        override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
        override fun openFile(u: Uri, mode: String): ParcelFileDescriptor {
            openedOnMain = Looper.myLooper() == Looper.getMainLooper()
            if (!openedOnMain) answer.await()
            val file = File.createTempFile("clip", ".txt").apply {
                deleteOnExit()
                writeText(text)
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        companion object {
            var text = ""
            var answer = CountDownLatch(0)
            var openedOnMain = false
        }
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
        ClipProvider.answer.countDown()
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

    private fun setClipFromProvider(text: String, answer: CountDownLatch = CountDownLatch(0)) {
        Robolectric.buildContentProvider(ClipProvider::class.java).create("clip.example")
        ClipProvider.text = text
        ClipProvider.answer = answer
        ClipProvider.openedOnMain = false
        setClip(
            ClipData(
                ClipDescription("clip", arrayOf("text/plain")),
                ClipData.Item(Uri.parse("content://clip.example/1")),
            ),
        )
    }

    @Test
    fun composedText_reachesTheShellWithItsEnter() {
        assertTrue(registry.sendComposedInput(tab.id, "ls -l"))
        awaitTrue { shell.received == "ls -l<CR>" }
        assertTrue(registry.sendComposedInput(tab.id, "rm x", pressEnter = false))
        awaitTrue { shell.received.endsWith("rm x") }
        Thread.sleep(200)
        assertEquals("ls -l<CR>rm x", shell.received)
    }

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

    @Test
    fun pasteOfAContentUri_readsOffTheMainThreadAndIsLimited() {
        val answer = CountDownLatch(1)
        setClipFromProvider("from a file", answer)
        tab.session.onPasteTextFromClipboard()
        assertFalse(ClipProvider.openedOnMain)
        answer.countDown()
        awaitTrue { shell.received == "from a file" }
        assertFalse("read on the main thread after all", ClipProvider.openedOnMain)

        setClipFromProvider("x".repeat(3 * 1024 * 1024))
        tab.session.onPasteTextFromClipboard()
        awaitTrue { ShadowToast.getLatestToast() != null }
        assertEquals("from a file", shell.received)
    }

    @Test
    fun pasteOfAFile_isDroppedIfTheUserTypedMeanwhile() {
        val answer = CountDownLatch(1)
        setClipFromProvider("from a file", answer)
        tab.session.onPasteTextFromClipboard()
        tab.session.noteUserInput()
        tab.session.write("\r")
        awaitTrue { shell.received == "<CR>" }

        answer.countDown()
        awaitTrue { ShadowToast.getLatestToast() != null }

        assertEquals(ctx.getString(R.string.terminal_paste_overtaken), ShadowToast.getTextOfLatestToast())
        assertEquals("<CR>", shell.received)
    }

    /** What was sent or pasted after the file waits for it, so typing overtakes that as well. */
    @Test
    fun whatWaitsBehindAFile_isDroppedIfTheUserTypedMeanwhile() {
        val answer = CountDownLatch(1)
        setClipFromProvider("from a file", answer)
        tab.session.onPasteTextFromClipboard()
        assertTrue(registry.sendComposedInput(tab.id, "y"))
        setClip(ClipData.newPlainText("clip", "SECOND"))
        tab.session.onPasteTextFromClipboard()
        tab.session.noteUserInput()
        tab.session.write("rm -i *\r")
        awaitTrue { shell.received == "rm -i *<CR>" }

        answer.countDown()
        awaitTrue { ShadowToast.shownToastCount() == 3 }

        assertTrue(ShadowToast.showedToast(ctx.getString(R.string.terminal_send_overtaken)))
        assertEquals("rm -i *<CR>", shell.received)
        // Nothing waits any more: typing does not stop a paste.
        tab.session.onPasteTextFromClipboard()
        tab.session.noteUserInput()
        awaitTrue { shell.received == "rm -i *<CR>SECOND" }
    }

    @Test
    fun whatWaitsBehindAFile_followsItInOrder() {
        val answer = CountDownLatch(1)
        setClipFromProvider("from a file", answer)
        tab.session.onPasteTextFromClipboard()
        assertTrue(registry.sendComposedInput(tab.id, " and more"))
        answer.countDown()
        awaitTrue { shell.received == "from a file and more<CR>" }
    }

    @Test
    fun composeBar_closesWithTheLastTab() {
        registry.openSession(ctx, host("web"))
        registry.setComposeBarOpen(true)
        registry.closeSession(ctx, 1)
        assertTrue(registry.isComposeBarOpen.value)
        registry.closeSession(ctx, 0)
        assertFalse(registry.isComposeBarOpen.value)
        registry.openSession(ctx, host("web"))
    }

    @Test
    fun pasteFromAProviderThatDoesNotAnswer_isGivenUp() {
        setClipFromProvider("late", CountDownLatch(1))
        tab.session.onPasteTextFromClipboard()
        assertTrue(registry.sendComposedInput(tab.id, "next"))
        awaitTrue(timeoutMs = 15_000) { shell.received == "next<CR>" }
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(ShadowToast.getLatestToast())
        ClipProvider.answer.countDown()
        Thread.sleep(200)
        assertEquals("next<CR>", shell.received)
    }
}
