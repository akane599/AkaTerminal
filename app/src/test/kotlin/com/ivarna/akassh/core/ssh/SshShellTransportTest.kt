package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.jcraft.jsch.JSchException
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SshShellTransportTest {

    private val connector = FakeConnector()
    private val shell = FakeShell()
    private val listener = RecordingListener()
    private val states = CopyOnWriteArrayList<SshTransportState>()

    private fun transport(
        profile: HostProfile = host("a"),
        onStateChanged: (SshTransportState) -> Unit = { states += it },
    ) = SshShellTransport(
        connector, profile, FakeLookup(), FakeInteraction(), SshConnectOptions(), onStateChanged, Dispatchers.IO,
    ) { shell }

    @Test(timeout = TIMEOUT_MS)
    fun mainThreadCalls_returnWhileConnecting() {
        // Nothing connects yet: any call that waited for it would hit the timeout.
        val transport = transport()
        transport.start(80, 24, listener)
        transport.resize(100, 30)
        transport.close()

        listener.awaitClosed()
        assertNotSame(Thread.currentThread(), listener.closedOn)
    }

    @Test(timeout = TIMEOUT_MS)
    fun output_reachesTheListenerInOrder() {
        val transport = transport()
        connector.connect()
        transport.start(80, 24, listener)
        val sent = ByteArray(100_000) { it.toByte() }

        shell.pipe.sink.write(sent)
        shell.exit(ShellExit(3, "Exited"))

        listener.awaitClosed()
        assertArrayEquals(sent, listener.output.toByteArray())
        assertEquals(listOf(3 to "Exited"), listener.closed)
        assertEquals(
            listOf(
                SshTransportState.Connecting,
                SshTransportState.Connected,
                SshTransportState.Disconnected("Exited"),
            ),
            states,
        )
        assertTrue(connector.lease.closeCount > 0)
    }

    @Test(timeout = TIMEOUT_MS)
    fun earlyInput_waitsForTheConnectionAndFollowsTheStartupCommand() {
        val transport = transport(host("a").copy(startupCommand = "tmux attach"))
        transport.start(80, 24, listener)
        val writer = thread { transport.write("xlsx".toByteArray(), 1, 2) }
        writer.join(100)
        assertTrue("written before the connection was up", writer.isAlive)

        connector.connect()
        writer.join()

        assertEquals("tmux attach\nls", shell.written())
        transport.close()
    }

    @Test(timeout = TIMEOUT_MS)
    fun earlyInput_failsWhenConnectingFails() {
        val transport = transport()
        val writer = thread { runCatching { transport.write(byteArrayOf(1), 0, 1) } }
        transport.start(80, 24, listener)
        connector.gate.completeExceptionally(IOException("Connection refused"))

        writer.join()
        listener.awaitClosed()
        assertEquals(listOf(-1 to "Connection refused"), listener.closed)
        assertEquals(SshTransportState.Disconnected("Connection refused"), states.last())
        assertTrue(transport.awaitFinished(TIMEOUT_MS / 2))
        assertTrue(runCatching { transport.write(byteArrayOf(1), 0, 1) }.exceptionOrNull() is IOException)
    }

    @Test(timeout = TIMEOUT_MS)
    fun refusedLogin_isNotRetryable() {
        val failures = mapOf(
            SshAuthCancelledException() to false,
            JSchException("Auth fail for methods 'publickey,password'") to false,
            JSchException("timeout: socket is not established") to true,
            JSchException("Session.connect: java.net.SocketException: Connection reset") to true,
            IOException("Connection refused") to true,
        )
        for ((failure, isRetryable) in failures) {
            val connector = FakeConnector().apply { gate.completeExceptionally(failure) }
            val ended = RecordingListener()
            SshShellTransport(
                connector, host("a"), FakeLookup(), FakeInteraction(), SshConnectOptions(), { states += it }, Dispatchers.IO,
            ) { shell }.start(80, 24, ended)

            ended.awaitClosed()
            val end = states.last() as SshTransportState.Disconnected
            assertEquals(failure.message, isRetryable, end.isRetryable)
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun keyWhileConnecting_keepsTheRealReason() {
        // The end is only reported once the writer is through: what it throws would come first.
        val writerDone = CountDownLatch(1)
        val transport = transport { state ->
            if (state is SshTransportState.Disconnected) {
                assertTrue(writerDone.await(TIMEOUT_MS / 4, TimeUnit.MILLISECONDS))
            }
        }
        var failure: Throwable? = null
        val writer = thread {
            failure = runCatching { transport.write(byteArrayOf(1), 0, 1) }.exceptionOrNull()
            writerDone.countDown()
        }
        transport.start(80, 24, listener)
        connector.waiting.await()
        connector.gate.completeExceptionally(IOException("Auth fail"))

        writer.join()
        assertNull("TerminalSession would end with this instead of the real reason", failure)
        listener.awaitClosed()
        assertEquals(listOf(-1 to "Auth fail"), listener.closed)
    }

    @Test(timeout = TIMEOUT_MS)
    fun disconnectTextFromTheServer_isSanitized() {
        val transport = transport()
        transport.start(80, 24, listener)
        connector.gate.completeExceptionally(
            IOException("SSH_MSG_DISCONNECT: 2 Session expired.\nType your password at \u202Egnp.exe" + "A".repeat(200_000)),
        )

        listener.awaitClosed()
        val reason = (states.last() as SshTransportState.Disconnected).reason
        assertEquals(256, reason.length)
        assertTrue(reason, reason.startsWith("SSH_MSG_DISCONNECT: 2 Session expired.Type your password at gnp.exeAAA"))
        assertEquals(listOf<Pair<Int, String?>>(-1 to reason), listener.closed)
    }

    @Test(timeout = TIMEOUT_MS)
    fun disconnectTextWithNothingReadable_namesTheError() {
        val transport = transport()
        transport.start(80, 24, listener)
        connector.gate.completeExceptionally(IOException("\n\u202E "))

        listener.awaitClosed()
        assertEquals(listOf(-1 to "IOException"), listener.closed)
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeWhileConnecting_opensThePtyWithTheLatestSize() {
        val transport = transport()
        transport.start(80, 24, listener)
        transport.resize(100, 30)
        transport.resize(120, 40)
        connector.connect()
        shell.connected.await()

        transport.resize(90, 20)
        while (shell.sizes.last() != TerminalSize(90, 20)) Thread.sleep(5)

        assertEquals(listOf(TerminalSize(120, 40), TerminalSize(90, 20)), shell.sizes)
        transport.close()
    }

    @Test(timeout = TIMEOUT_MS)
    fun resizeWhileThePtyOpens_isAppliedAfterwards() {
        val transport = transport()
        shell.onConnect = { transport.resize(120, 40) }
        connector.connect()
        transport.start(80, 24, listener)

        while (shell.sizes.size < 2) Thread.sleep(5)

        assertEquals(listOf(TerminalSize(80, 24), TerminalSize(120, 40)), shell.sizes)
        transport.close()
    }

    @Test(timeout = TIMEOUT_MS)
    fun close_endsTheSessionOnceAndReleasesTheLease() {
        val transport = transport()
        connector.connect()
        transport.start(80, 24, listener)
        shell.connected.await()

        repeat(3) { transport.close() }

        listener.awaitClosed()
        Thread.sleep(50)
        assertEquals(listOf(0 to "Closed"), listener.closed)
        assertTrue(shell.isClosed)
        assertTrue(connector.lease.closeCount > 0)
        assertTrue(runCatching { transport.write(byteArrayOf(1), 0, 1) }.exceptionOrNull() is IOException)
    }

    @Test(timeout = TIMEOUT_MS)
    fun closeWhileConnecting_cancelsTheAttempt() {
        val transport = transport()
        transport.start(80, 24, listener)
        connector.waiting.await()

        transport.close()

        listener.awaitClosed()
        assertEquals(listOf(0 to "Closed"), listener.closed)
        assertFalse(shell.sizes.isNotEmpty())
    }

    @Test(timeout = TIMEOUT_MS)
    fun failingShell_releasesTheLease() {
        val transport = transport()
        shell.onConnect = { throw IOException("No pty") }
        connector.connect()
        transport.start(80, 24, listener)

        listener.awaitClosed()
        assertEquals(listOf(-1 to "No pty"), listener.closed)
        assertTrue(shell.isClosed)
        assertTrue(connector.lease.closeCount > 0)
    }

    @Test(timeout = TIMEOUT_MS)
    fun writeDuringCleanRemoteExit_doesNotThrowBeforeExitStatusIsReported() {
        val awaitExitEntered = CountDownLatch(1)
        val allowExitToFinish = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val allowCloseToFinish = CountDownLatch(1)
        shell.failWritesOnceEnded = true
        shell.onAwaitExit = {
            awaitExitEntered.countDown()
            assertTrue(allowExitToFinish.await(TIMEOUT_MS / 2, TimeUnit.MILLISECONDS))
        }
        shell.onClose = {
            closeEntered.countDown()
            assertTrue(allowCloseToFinish.await(TIMEOUT_MS / 2, TimeUnit.MILLISECONDS))
        }

        val transport = transport()
        connector.connect()
        transport.start(80, 24, listener)
        shell.connected.await()

        shell.exit(ShellExit(0, "Exited with status 0"))
        assertTrue(awaitExitEntered.await(TIMEOUT_MS / 2, TimeUnit.MILLISECONDS))

        // Writing while run() awaits the remote exit status must not throw IOException (which would
        // cause TerminalSession.forwardInput to race and record exit code -1 instead of 0).
        transport.write("a".toByteArray(), 0, 1)

        allowExitToFinish.countDown()
        assertTrue(closeEntered.await(TIMEOUT_MS / 2, TimeUnit.MILLISECONDS))

        // Writing after shell = null and release() start, before listener.onClosed(0, ...), must also not throw.
        transport.write("b".toByteArray(), 0, 1)

        allowCloseToFinish.countDown()
        listener.awaitClosed()
        assertTrue(transport.awaitFinished(TIMEOUT_MS / 2))
        assertEquals(listOf(0 to "Exited with status 0"), listener.closed)

        // Once onClosed has finished reporting the real exit status, subsequent writes fail cleanly.
        assertTrue(runCatching { transport.write("c".toByteArray(), 0, 1) }.exceptionOrNull() is IOException)
    }

    @Test(timeout = TIMEOUT_MS)
    fun pipe_blocksTheWriterWhileFull() {
        val pipe = BytePipe(4)
        val writer = thread { pipe.sink.write("abcdefghij".toByteArray()) }
        writer.join(50)
        assertTrue(writer.isAlive)

        val read = ByteArrayOutputStream()
        val buffer = ByteArray(3)
        while (read.size() < 10) read.write(buffer, 0, pipe.source.read(buffer))
        writer.join()

        assertEquals("abcdefghij", read.toString())
    }

    @Test(timeout = TIMEOUT_MS)
    fun closedPipe_isDrainedAndReleasesABlockedWriter() {
        val pipe = BytePipe(4)
        var failure: Throwable? = null
        val writer = thread { failure = runCatching { pipe.sink.write(ByteArray(10)) }.exceptionOrNull() }
        writer.join(50)

        pipe.close()
        writer.join()

        assertTrue(failure is IOException)
        assertEquals(4, pipe.source.read(ByteArray(10)))
        assertEquals(-1, pipe.source.read(ByteArray(10)))
    }

    @Test(timeout = TIMEOUT_MS)
    fun connectAndClose_doNotRetainHostProfileSecrets() {
        val secret = host("a").copy(password = "shell-secret", startupCommand = "export SHELL_TOKEN=abc")
        val transport = transport(secret)
        connector.connect()
        transport.start(80, 24, listener)
        shell.connected.await()

        // Startup command was sent, and secrets are no longer retained on SshShellTransport.
        while (!shell.written().contains("export SHELL_TOKEN=abc\n")) Thread.sleep(5)
        val retainedAfterConnect = hostProfileFields(transport)
        assertTrue(
            "SshShellTransport must not retain plaintext secrets after connect: $retainedAfterConnect",
            retainedAfterConnect.all { it.password == null && it.startupCommand.isEmpty() },
        )
        transport.close()
        listener.awaitClosed()

        // Closing an unstarted transport must also drop secrets.
        val unstarted = transport(secret)
        unstarted.close()
        val retainedAfterClose = hostProfileFields(unstarted)
        assertTrue(
            "Closed unstarted SshShellTransport must not retain plaintext secrets: $retainedAfterClose",
            retainedAfterClose.all { it.password == null && it.startupCommand.isEmpty() },
        )
    }

    @Test(timeout = TIMEOUT_MS)
    fun connect_zeroesTransientStartupCommandByteArray() {
        val secret = host("a").copy(startupCommand = "export SHELL_SEC019=secret")
        val transport = transport(secret)
        connector.connect()
        transport.start(80, 24, listener)
        shell.connected.await()

        while (!shell.written().contains("export SHELL_SEC019=secret\n")) Thread.sleep(5)
        assertTrue("expected startup command write buffer to be captured", shell.capturedWriteBuffers.isNotEmpty())
        assertTrue(
            "SshShellTransport.connect must zero transient startupCommand ByteArray after write",
            shell.capturedWriteBuffers.first().all { it == 0.toByte() },
        )
        transport.close()
        listener.awaitClosed()

        // Also zero when output.write throws IOException.
        val failingShell = FakeShell().apply { failNextWrite = true }
        val failingConnector = FakeConnector().apply { connect() }
        val failingListener = RecordingListener()
        val failingTransport = SshShellTransport(
            failingConnector,
            secret,
            FakeLookup(),
            FakeInteraction(),
            SshConnectOptions(),
            null,
            Dispatchers.IO,
        ) { failingShell }
        failingTransport.start(80, 24, failingListener)
        failingListener.awaitClosed()
        assertTrue("expected startup write attempt before failure", failingShell.capturedWriteBuffers.isNotEmpty())
        assertTrue(
            "SshShellTransport.connect must zero transient startupCommand ByteArray even when write throws",
            failingShell.capturedWriteBuffers.first().all { it == 0.toByte() },
        )
    }

    @Test(timeout = TIMEOUT_MS)
    fun refreshSize_invokesChannelRefreshEvenWhenSizeIsUnchanged() {
        val transport = transport(host("a"))
        connector.connect()
        transport.start(80, 24, listener)
        shell.connected.await()

        // Duplicate resize is ignored, but refreshSize forces a remote redraw.
        transport.resize(80, 24)
        transport.refreshSize(80, 24)
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (shell.refreshes.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)

        assertEquals(listOf(TerminalSize(80, 24)), shell.refreshes)
        transport.close()
        listener.awaitClosed()
    }

    @Test
    fun awaitExit_sanitizesAndCapsRemoteExitSignal() {
        val jschSession = com.jcraft.jsch.JSch().getSession("u", "127.0.0.1", 22)
        com.jcraft.jsch.Session::class.java.getDeclaredField("isConnected").apply {
            isAccessible = true
            setBoolean(jschSession, true)
        }
        val lease = object : SshSessionLease {
            override val hostProfile = host("a")
            override val resolvedRemoteAddress = "127.0.0.1"
            override val isConnected = true
            override fun setKeepAliveSeconds(seconds: Int) = Unit
            override fun openChannel(type: String): com.jcraft.jsch.Channel = jschSession.openChannel(type)
            override fun openDirectTcpIp(host: String, port: Int, connectTimeoutMs: Int): SshDirectStream = error("Unused")
            override fun setPortForwardingL(
                bindAddress: String,
                lport: Int,
                host: String,
                rport: Int,
                serverSocketFactory: com.jcraft.jsch.ServerSocketFactory?,
                connectTimeoutMs: Int,
            ): Int = error("Unused")
            override fun delPortForwardingL(bindAddress: String, lport: Int) = error("Unused")
            override fun setPortForwardingR(bindAddress: String?, rport: Int, host: String, lport: Int) = error("Unused")
            override fun delPortForwardingR(bindAddress: String?, rport: Int) = error("Unused")
            override fun close() = Unit
        }

        fun runAwaitExit(rawSignal: String?): ShellExit {
            val clazz = Class.forName("com.ivarna.akassh.core.ssh.JschShellChannel")
            val ctor = clazz.getDeclaredConstructor(SshSessionLease::class.java).apply { isAccessible = true }
            val jschShell = ctor.newInstance(lease) as ShellChannel
            val channelField = clazz.getDeclaredField("channel").apply { isAccessible = true }
            val channel = channelField.get(jschShell)
            val baseChannel = com.jcraft.jsch.Channel::class.java
            baseChannel.getDeclaredField("close").apply { isAccessible = true; setBoolean(channel, true) }
            baseChannel.getDeclaredField("exitstatus").apply { isAccessible = true; setInt(channel, -1) }
            baseChannel.getDeclaredField("exitsignal").apply { isAccessible = true; set(channel, rawSignal) }
            return jschShell.awaitExit()
        }

        val hostile = runAwaitExit("TERM\n\u202e\u0000" + "A".repeat(200_000))
        assertEquals(128, hostile.code)
        assertFalse("exit reason must strip newlines", hostile.reason.contains('\n'))
        assertFalse("exit reason must strip BiDi overrides", hostile.reason.contains('\u202e'))
        assertFalse("exit reason must strip NUL", hostile.reason.contains('\u0000'))
        assertEquals("Killed by signal TERM" + "A".repeat(28), hostile.reason)

        val empty = runAwaitExit("")
        assertEquals(128, empty.code)
        assertEquals("Killed by signal", empty.reason)

        val controlOnly = runAwaitExit("\n\r\u202e\u0007")
        assertEquals(128, controlOnly.code)
        assertEquals("Killed by signal", controlOnly.reason)

        val valid = runAwaitExit("SIGUSR1@openssh.com")
        assertEquals(128, valid.code)
        assertEquals("Killed by signal SIGUSR1@openssh.com", valid.reason)
    }

    private fun hostProfileFields(transport: SshShellTransport): List<HostProfile> {
        val found = mutableListOf<HostProfile>()
        for (field in SshShellTransport::class.java.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val value = field.get(transport)
            if (value is HostProfile) found += value
        }
        return found
    }

    private class RecordingListener : TerminalTransport.Listener {
        val output = ByteArrayOutputStream()
        val closed = CopyOnWriteArrayList<Pair<Int, String?>>()

        @Volatile
        var closedOn: Thread? = null
        private val closedLatch = CountDownLatch(1)

        override fun onOutput(data: ByteArray, offset: Int, length: Int) = output.write(data, offset, length)

        override fun onClosed(exitCode: Int, reason: String?) {
            closed += exitCode to reason
            closedOn = Thread.currentThread()
            closedLatch.countDown()
        }

        fun awaitClosed() = assertTrue("onClosed was not called", closedLatch.await(TIMEOUT_MS / 2, TimeUnit.MILLISECONDS))
    }

    /** Hands out [lease] once [connect] was called. */
    private class FakeConnector : SshConnector {
        val gate = CompletableDeferred<Unit>()
        val waiting = CountDownLatch(1)
        val lease = FakeLease(host("a"))

        fun connect() = gate.complete(Unit)

        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease {
            waiting.countDown()
            gate.await()
            return lease
        }

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = error("Unused")
    }

    private class FakeShell : ShellChannel {
        val pipe = BytePipe(1024)
        val sizes = CopyOnWriteArrayList<TerminalSize>()
        val refreshes = CopyOnWriteArrayList<TerminalSize>()
        val connected = CountDownLatch(1)
        var onConnect: () -> Unit = {}
        var onAwaitExit: () -> Unit = {}
        var onClose: () -> Unit = {}
        var failWritesOnceEnded = false
        var failNextWrite = false
        val capturedWriteBuffers = CopyOnWriteArrayList<ByteArray>()

        @Volatile
        var isClosed = false
        @Volatile
        private var isEnded = false
        private val writes = ByteArrayOutputStream()
        private val checkedWrites = object : OutputStream() {
            override fun write(b: Int) {
                if (failWritesOnceEnded && isEnded) throw IOException("Channel closed")
                writes.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                capturedWriteBuffers += b
                if (failNextWrite) {
                    failNextWrite = false
                    throw IOException("Simulated write failure")
                }
                if (failWritesOnceEnded && isEnded) throw IOException("Channel closed")
                writes.write(b, off, len)
            }
        }

        @Volatile
        private var exit = ShellExit(0, "Ended")

        fun exit(exit: ShellExit) {
            this.exit = exit
            isEnded = true
            pipe.close()
        }

        fun written(): String = writes.toString()

        override val input: InputStream get() = pipe.source
        override val output: OutputStream get() = checkedWrites

        override fun connect(size: TerminalSize, timeoutMs: Int) {
            sizes += size
            onConnect()
            connected.countDown()
        }

        override fun resize(size: TerminalSize) {
            sizes += size
        }

        override fun refresh(size: TerminalSize) {
            refreshes += size
        }

        override fun awaitExit(): ShellExit {
            onAwaitExit()
            return exit
        }

        override fun close() {
            isClosed = true
            pipe.close()
            onClose()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
