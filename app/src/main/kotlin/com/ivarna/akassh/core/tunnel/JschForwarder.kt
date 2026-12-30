package com.ivarna.akassh.core.tunnel

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.PortForwardRule
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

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
        // JSch would register "*" under one name and look it up under another.
        val bindAddress = if (rule.bindAddress.trim() == "*") ALL_INTERFACES else rule.bindAddress.trim()
        return when (rule.direction) {
            ForwardDirection.LOCAL -> {
                requirePort(rule.remotePort, "target")
                // JSch takes a blank address for all interfaces, which nobody should get by accident.
                val address = bindAddress.ifEmpty { LOOPBACK }
                val port = lease.setPortForwardingL(address, rule.localPort, rule.remoteHost, rule.remotePort)
                OpenForward(port) { lease.delPortForwardingL(address, port) }
            }

            ForwardDirection.REMOTE -> {
                // With 0 the server would pick a port, which JSch doesn't pass on.
                requirePort(rule.remotePort, "remote")
                requirePort(rule.localPort, "target")
                val address = bindAddress.ifEmpty { null }
                lease.setPortForwardingR(address, rule.remotePort, rule.localHost, rule.localPort)
                OpenForward(rule.remotePort) { lease.delPortForwardingR(address, rule.remotePort) }
            }

            ForwardDirection.DYNAMIC -> {
                val opener = directTcpOpenerFor(lease, options.connectTimeoutMs)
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
internal fun directTcpOpenerFor(lease: SshSessionLease, connectTimeoutMs: Int) = DirectTcpOpener { host, port ->
    val stream = lease.openDirectTcpIp(host, port, connectTimeoutMs)
    object : DirectTcpStream {
        override val inputStream: InputStream get() = stream.inputStream
        override val outputStream: OutputStream get() = stream.outputStream
        override fun close() = stream.close()
    }
}
