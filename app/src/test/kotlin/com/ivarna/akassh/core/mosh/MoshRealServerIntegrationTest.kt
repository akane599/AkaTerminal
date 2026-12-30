package com.ivarna.akassh.core.mosh

import com.ivarna.akassh.RealServerTestGate
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Before
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Talks to the machine's mosh-server; skips locally when absent, fails in CI. */
class MoshRealServerIntegrationTest {

    private val listener = RecordingListener()
    private var serverPid = 0L
    private var transport: MoshSspTransport? = null
    private lateinit var session: MoshSessionParams

    @Before
    fun startServer() {
        checkMoshServerPrerequisite(
            File(MOSH_SERVER).canExecute(),
            "Missing executable $MOSH_SERVER",
        )
        val process = ProcessBuilder(
            MOSH_SERVER, "new", "-i", "127.0.0.1", "-c", "256", "-l", "LANG=C.UTF-8", "--", "/bin/sh",
        ).redirectErrorStream(true).also { it.environment()["PS1"] = "$ " }.start()
        process.outputStream.close()
        // Ends when the server detaches from its terminal.
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        serverPid = Regex("""detached, pid = (\d+)""").find(output)?.groupValues?.get(1)?.toLong() ?: 0
        session = checkNotNull(MoshBootstrapper.parseMoshConnect(output)) { output }
    }

    @After
    fun stopServer() {
        transport?.close()
        if (isServerRunning()) ProcessBuilder("kill", "$serverPid").start().waitFor()
    }

    private fun connect(port: Int = session.udpPort) = MoshSspTransport("127.0.0.1", port, session.keyBase64).also {
        transport = it
        it.start(80, 24, listener)
    }

    private fun MoshSspTransport.type(text: String) = text.encodeToByteArray().let { write(it, 0, it.size) }

    /** By its command line, which is empty once it exited. (android.jar has no ProcessHandle.) */
    private fun isServerRunning(): Boolean = try {
        serverPid > 0 && File("/proc/$serverPid/cmdline").readText().contains("mosh-server")
    } catch (_: IOException) {
        false
    }

    @Test(timeout = TIMEOUT_MS)
    fun session_runsCommandsFollowsTheSizeAndEndsTheServer() {
        val transport = connect()
        transport.type("echo AKASSH_MOSH_LIVE_OK\n")
        // Twice: the typed command, and what it prints.
        await { listener.output.split("AKASSH_MOSH_LIVE_OK").size > 2 }
        await { transport.statusFlow.value.state == MoshConnectionState.CONNECTED }

        transport.resize(101, 37)
        transport.type("clear; stty size\n")
        await { listener.output.contains("37 101") }

        assertTrue(isServerRunning())
        transport.close()
        listener.awaitClosed()
        assertEquals(0, listener.closed.single().first)
        await { !isServerRunning() }
    }

    @Test(timeout = TIMEOUT_MS)
    fun remoteExit_endsTheSession() {
        val transport = connect()
        transport.type("exit\n")
        listener.awaitClosed()
        assertEquals(0, listener.closed.single().first)
        await { !isServerRunning() }
    }

    @Test(timeout = TIMEOUT_MS)
    fun returnFromTheBackground_catchesUpFromAnotherPort() {
        val transport = connect()
        transport.type("echo RE''ADY; sleep 2; echo LA''TER\n")
        await { listener.output.contains("READY") }
        transport.setPowerState(MoshPowerState.BACKGROUND_ECO)
        transport.onNetworkChanged()
        Thread.sleep(4_000)

        transport.setPowerState(MoshPowerState.FOREGROUND)
        await { transport.statusFlow.value.state == MoshConnectionState.CONNECTED }
        transport.type("echo AG''AIN\n")
        await { listener.output.contains("LATER") && listener.output.contains("AGAIN") }
    }

    /** Checks the whole screen: a diff applied to the wrong state would leave remains of older ones. */
    @Test(timeout = 60_000)
    fun packetLoss_leavesTheRightScreen() {
        val terminal = ScreenListener()
        LossyProxy(session.udpPort, lossPercent = 30, seed = LOSS_SEED).use { proxy ->
            val lossy = MoshSspTransport("127.0.0.1", proxy.port, session.keyBase64)
            transport = lossy
            lossy.start(80, 24, terminal)
            for (round in 1..8) {
                val first = round * 1_000
                lossy.type("clear; seq $first ${first + 40}; echo RO''UND_$round\n")
                val expected = (first + 19..first + 40).map { "$it" } + "ROUND_$round" + "$"
                await { terminal.lines() == expected }
            }
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun refreshMergedWithOtherResizes_doesNotDisableLaterOnes() = withSizeReport { mosh, proxy, terminal ->
        proxy.isUpstreamOpen = false
        mosh.refreshSize(80, 24)
        mosh.resize(80, 12)
        mosh.resize(80, 24)
        Thread.sleep(500)
        proxy.isUpstreamOpen = true
        Thread.sleep(3_000)

        val signals = terminal.signals()
        mosh.refreshSize(80, 24)
        await { terminal.signals() > signals }
        await { terminal.lines().first().startsWith("S=24x80 ") }
    }

    /** A session whose remote program keeps printing its size and how many SIGWINCH it got: `S=24x80 W=0`. */
    private fun withSizeReport(test: (MoshSspTransport, LossyProxy, ScreenListener) -> Unit) {
        val terminal = ScreenListener()
        LossyProxy(session.udpPort, lossPercent = 0, seed = LOSS_SEED).use { proxy ->
            val mosh = MoshSspTransport("127.0.0.1", proxy.port, session.keyBase64)
            transport = mosh
            mosh.start(80, 24, terminal)
            // Without job control, so that the signal reaches the shell and not only what it runs.
            mosh.type(
                "set +m; n=0; trap 'n=\$((n+1))' WINCH; while :; do " +
                    "printf '\\033[H\\033[2JS=%s W=%s' \"\$(stty size | tr ' ' x)\" \$n; sleep 0.2; done\n",
            )
            await { terminal.lines().first().startsWith("S=24x80 W=") }
            Thread.sleep(500)
            test(mosh, proxy, terminal)
        }
    }

    private fun ScreenListener.signals(): Int = lines().first().substringAfter("W=", "").toIntOrNull() ?: 0

    private class ScreenListener : TerminalTransport.Listener {
        private val output = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) = Unit
            override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
            override fun onCopyTextToClipboard(text: String?) = Unit
            override fun onPasteTextFromClipboard() = Unit
            override fun onBell() = Unit
            override fun onColorsChanged() = Unit
        }
        private val emulator = TerminalEmulator(output, 80, 24, 100, null)

        @Synchronized
        fun lines(): List<String> = (0 until 24).map { emulator.screen.getSelectedText(0, it, 80, it).trim() }

        @Synchronized
        override fun onOutput(data: ByteArray, offset: Int, length: Int) =
            emulator.append(data.copyOfRange(offset, offset + length), length)

        override fun onClosed(exitCode: Int, reason: String?) = Unit
    }

    /** Forwards datagrams between one client and the server, and drops some of them in both directions. */
    private class LossyProxy(serverPort: Int, private val lossPercent: Int, seed: Int) : Closeable {
        private val loopback = InetAddress.getLoopbackAddress()
        private val front = DatagramSocket(0, loopback)
        private val back = DatagramSocket(0, loopback)
        @Volatile private var client: SocketAddress? = null

        /** Whether what the client sends gets through. */
        @Volatile var isUpstreamOpen = true

        val port: Int get() = front.localPort

        init {
            forward(front, seed) { datagram ->
                client = datagram.socketAddress
                if (isUpstreamOpen) back.send(DatagramPacket(datagram.data, datagram.length, loopback, serverPort))
            }
            forward(back, seed + 1) { datagram ->
                client?.let { front.send(DatagramPacket(datagram.data, datagram.length, it)) }
            }
        }

        private fun forward(from: DatagramSocket, seed: Int, send: (DatagramPacket) -> Unit) {
            val random = Random(seed)
            thread(isDaemon = true) {
                val datagram = DatagramPacket(ByteArray(2048), 2048)
                try {
                    while (true) {
                        datagram.length = 2048
                        from.receive(datagram)
                        if (random.nextInt(100) >= lossPercent) send(datagram)
                    }
                } catch (_: SocketException) {
                    // Closed.
                }
            }
        }

        override fun close() {
            front.close()
            back.close()
        }
    }

    internal companion object {
        const val MOSH_SERVER = "/usr/bin/mosh-server"
        const val REQUIRE_REAL_SERVER_PROP = RealServerTestGate.REQUIRE_REAL_SERVER_PROP
        const val TIMEOUT_MS = 20_000L
        const val LOSS_SEED = 1

        internal fun checkMoshServerPrerequisite(
            available: Boolean,
            message: String,
            ciEnv: String? = System.getenv("CI"),
            requireProp: String? = System.getProperty(REQUIRE_REAL_SERVER_PROP),
        ) = RealServerTestGate.require(available, message, ciEnv, requireProp)
    }
}

class MoshRealServerGateTest {

    @Test
    fun missingServer_failsInCi() {
        assertThrows(AssertionError::class.java) {
            MoshRealServerIntegrationTest.checkMoshServerPrerequisite(
                available = false,
                message = "mosh-server missing",
                ciEnv = "true",
                requireProp = null,
            )
        }
    }

    @Test
    fun missingServer_failsWhenExplicitlyRequired() {
        assertThrows(AssertionError::class.java) {
            MoshRealServerIntegrationTest.checkMoshServerPrerequisite(
                available = false,
                message = "mosh-server missing",
                ciEnv = null,
                requireProp = "true",
            )
        }
    }

    @Test
    fun missingServer_skipsLocallyWhenNotInCi() {
        assertThrows(AssumptionViolatedException::class.java) {
            MoshRealServerIntegrationTest.checkMoshServerPrerequisite(
                available = false,
                message = "mosh-server missing",
                ciEnv = null,
                requireProp = null,
            )
        }
    }
}
