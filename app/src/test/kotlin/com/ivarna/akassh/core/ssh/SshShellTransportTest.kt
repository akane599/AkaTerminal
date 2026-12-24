package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SshShellTransportTest {

    private val connector = FakeConnector()
    private val shell = FakeShell()
    private val listener = RecordingListener()
    private val states = CopyOnWriteArrayList<SshTransportState>()

    private fun transport(profile: HostProfile = host("a")) = SshShellTransport(
        connector, profile, FakeLookup(), FakeInteraction(), SshConnectOptions(), { states += it }, Dispatchers.IO,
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
        var failure: Throwable? = null
        val writer = thread { failure = runCatching { transport.write(byteArrayOf(1), 0, 1) }.exceptionOrNull() }
        transport.start(80, 24, listener)
        connector.gate.completeExceptionally(IOException("Connection refused"))

        writer.join()
        assertTrue(failure is IOException)
        listener.awaitClosed()
        assertEquals(listOf(-1 to "Connection refused"), listener.closed)
        assertEquals(SshTransportState.Disconnected("Connection refused"), states.last())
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
        val connected = CountDownLatch(1)
        var onConnect: () -> Unit = {}

        @Volatile
        var isClosed = false
        private val writes = ByteArrayOutputStream()

        @Volatile
        private var exit = ShellExit(0, "Ended")

        fun exit(exit: ShellExit) {
            this.exit = exit
            pipe.close()
        }

        fun written(): String = writes.toString()

        override val input: InputStream get() = pipe.source
        override val output get() = writes

        override fun connect(size: TerminalSize, timeoutMs: Int) {
            sizes += size
            onConnect()
            connected.countDown()
        }

        override fun resize(size: TerminalSize) {
            sizes += size
        }

        override fun awaitExit(): ShellExit = exit

        override fun close() {
            isClosed = true
            pipe.close()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
