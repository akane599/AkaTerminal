package com.ivarna.akassh.core.tunnel

import com.ivarna.akassh.core.ssh.BytePipe
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.PortForwardRule
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.SocketTimeoutException

/** @property boundPort the listening port: on this device, or on the server for a remote forward */
internal class OpenForward(val boundPort: Int, private val onClose: () -> Unit) : Closeable {
    override fun close() = onClose()
}

/** Sets a rule's forwarding up on a connected session. Everything here does network I/O. */
internal fun interface TunnelForwarder {
    fun open(lease: SshSessionLease, rule: PortForwardRule, options: SshConnectOptions): OpenForward
}

internal object JschForwarder : TunnelForwarder {

    override fun open(lease: SshSessionLease, rule: PortForwardRule, options: SshConnectOptions): OpenForward {
        val session = lease.session
        // JSch would register "*" under one name and look it up under another.
        val bindAddress = if (rule.bindAddress.trim() == "*") ALL_INTERFACES else rule.bindAddress.trim()
        return when (rule.direction) {
            ForwardDirection.LOCAL -> {
                requirePort(rule.remotePort, "target")
                // JSch takes a blank address for all interfaces, which nobody should get by accident.
                val address = bindAddress.ifEmpty { LOOPBACK }
                val port = session.setPortForwardingL(address, rule.localPort, rule.remoteHost, rule.remotePort)
                OpenForward(port) { session.delPortForwardingL(address, port) }
            }

            ForwardDirection.REMOTE -> {
                // With 0 the server would pick a port, which JSch doesn't pass on.
                requirePort(rule.remotePort, "remote")
                requirePort(rule.localPort, "target")
                val address = bindAddress.ifEmpty { null }
                try {
                    session.setPortForwardingR(address, rule.remotePort, rule.localHost, rule.localPort)
                } finally {
                    // JSch interrupts the waiting thread when the reply arrives, and this one goes back to a pool.
                    Thread.interrupted()
                }
                OpenForward(rule.remotePort) { session.delPortForwardingR(address, rule.remotePort) }
            }

            ForwardDirection.DYNAMIC -> {
                val opener = directTcpOpenerFor(session, options.connectTimeoutMs)
                val server = Socks5Server(bindAddress.ifEmpty { LOOPBACK }, rule.localPort, opener)
                OpenForward(server.boundPort, server::close)
            }
        }
    }

    private fun requirePort(port: Int, name: String) =
        require(port in 1..65535) { "The $name port has to be between 1 and 65535" }

    private const val LOOPBACK = "127.0.0.1"
    private const val ALL_INTERFACES = "0.0.0.0"
}

/** Opens connections from the SSH server, which also resolves the names. */
internal fun directTcpOpenerFor(session: Session, connectTimeoutMs: Int) = DirectTcpOpener { host, port ->
    JschDirectTcpStream(session, host, port, connectTimeoutMs)
}

private class JschDirectTcpStream(
    session: Session,
    host: String,
    port: Int,
    connectTimeoutMs: Int,
) : DirectTcpStream {

    private val pipe = BytePipe(PIPE_BYTES)
    private val channel: ChannelDirectTCPIP

    override val inputStream: InputStream get() = pipe.source
    override val outputStream: OutputStream

    init {
        channel = try {
            session.openChannel("direct-tcpip") as? ChannelDirectTCPIP
        } catch (e: JSchException) {
            throw IOException(e.message, e)
        } ?: throw IOException("The SSH connection is closed")
        channel.setHost(host)
        channel.setPort(port)
        channel.setOutputStream(pipe.sink)
        val failure = try {
            channel.connect(connectTimeoutMs)
            null
        } catch (e: JSchException) {
            e
        }
        // connect() keeps some of its errors to itself. Closed without an error is fine, though: a
        // short answer can be complete by now, and is waiting in the pipe.
        if (failure != null || !(channel.isConnected || channel.isClosed)) {
            val wasRefused = channel.exitStatus >= 0
            close()
            // For a refused channel, the exit status holds the server's reason.
            throw if (wasRefused) {
                ConnectException("The SSH server couldn't connect to $host:$port").apply { initCause(failure) }
            } else {
                SocketTimeoutException("No answer from the SSH server for $host:$port").apply { initCause(failure) }
            }
        }
        // Only now: its packets have the size that was agreed on while connecting.
        outputStream = channel.outputStream
    }

    override fun close() {
        // First, as JSch's reader may be blocked on a full pipe, and with it the whole session.
        pipe.close()
        channel.disconnect()
    }

    private companion object {
        const val PIPE_BYTES = 32 * 1024
    }
}
