package com.ivarna.akassh.core.mosh

import com.termux.terminal.TerminalTransport
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

internal const val TEST_KEY = "AAECAwQFBgcICQoLDA0ODw"

/** Waits until [condition] holds. The caller's test timeout is the limit. */
internal fun await(condition: () -> Boolean) {
    while (!condition()) Thread.sleep(2)
}

internal class RecordingListener : TerminalTransport.Listener {
    private val bytes = ByteArrayOutputStream()
    private val isClosed = CountDownLatch(1)
    val closed = CopyOnWriteArrayList<Pair<Int, String?>>()

    val output: String get() = synchronized(bytes) { bytes.toString("UTF-8") }

    override fun onOutput(data: ByteArray, offset: Int, length: Int) =
        synchronized(bytes) { bytes.write(data, offset, length) }

    override fun onClosed(exitCode: Int, reason: String?) {
        closed += exitCode to reason
        isClosed.countDown()
    }

    fun awaitClosed() = isClosed.await()
}

/** The server's end of the protocol, without its logic: it records packets and sends what a test tells it to. */
internal class FakeMoshServer : Closeable {
    class Received(val instruction: TransportInstruction, val packet: MoshPacket, val from: SocketAddress) {
        val actions: List<UserAction> = MoshProtobuf.decodeUserMessage(instruction.diff ?: ByteArray(0))
    }

    private val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
    private val crypto = MoshCrypto(MoshCrypto.parseBase64Key(TEST_KEY))
    private val assembly = FragmentAssembly()
    private val fragmenter = Fragmenter()
    private var nextSeq = 0L

    val port: Int get() = socket.localPort
    val received = CopyOnWriteArrayList<Received>()

    init {
        thread(isDaemon = true) {
            val datagram = DatagramPacket(ByteArray(2048), 2048)
            try {
                while (true) {
                    datagram.length = 2048
                    socket.receive(datagram)
                    val packet = crypto.decrypt(datagram.data, datagram.length)
                    assembly.add(packet.payload)?.let { received += Received(it, packet, datagram.socketAddress) }
                }
            } catch (_: SocketException) {
                // Closed.
            }
        }
    }

    fun transport(
        power: MoshPowerState = MoshPowerState.FOREGROUND,
        startupCommand: String = "",
        timings: MoshTimings = MoshTimings(),
    ) = MoshSspTransport(
        { MoshBootstrapResult("127.0.0.1", port, TEST_KEY) }, startupCommand, power, timings,
    )

    /** Waits for the client's first packet. */
    fun awaitFirst(): Received {
        await { received.isNotEmpty() }
        return received.first()
    }

    fun send(
        old: Long,
        new: Long,
        vararg actions: HostAction,
        ack: Long = received.last().instruction.newNum,
        version: Int = 2,
    ) = send(
        TransportInstruction(
            version, old, new, ack, 0,
            if (actions.isEmpty()) null else MoshProtobuf.encodeHostMessage(actions.toList()),
        ),
    )

    fun send(instruction: TransportInstruction) = fragmenter.fragment(instruction).forEach { fragment ->
        val packet = MoshPacket(nextSeq++, Direction.TO_CLIENT, 1, MoshPacket.NO_TIMESTAMP, fragment.encode())
        sendRaw(crypto.encrypt(packet))
    }

    fun sendRaw(datagram: ByteArray) = socket.send(DatagramPacket(datagram, datagram.size, received.last().from))

    override fun close() = socket.close()
}

internal fun screen(text: String) = HostAction.HostBytes(text.encodeToByteArray())
