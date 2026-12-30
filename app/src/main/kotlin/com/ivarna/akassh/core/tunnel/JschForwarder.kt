package com.ivarna.akassh.core.tunnel

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.PortForwardValidation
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
        PortForwardValidation.validateRule(rule)
        val bindAddress = PortForwardValidation.normalizeBindAddress(rule.bindAddress, rule.direction)
        return when (rule.direction) {
            ForwardDirection.LOCAL -> {
                // normalizeBindAddress defaults blank local binds to 127.0.0.1.
                val address = requireNotNull(bindAddress)
                val remoteHost = PortForwardValidation.normalizeTargetHost(rule.remoteHost)
                val port = lease.setPortForwardingL(address, rule.localPort, remoteHost, rule.remotePort)
                OpenForward(port) { lease.delPortForwardingL(address, port) }
            }

            ForwardDirection.REMOTE -> {
                val localHost = PortForwardValidation.normalizeTargetHost(rule.localHost)
                lease.setPortForwardingR(bindAddress, rule.remotePort, localHost, rule.localPort)
                OpenForward(rule.remotePort) { lease.delPortForwardingR(bindAddress, rule.remotePort) }
            }

            ForwardDirection.DYNAMIC -> {
                val address = requireNotNull(bindAddress)
                val opener = directTcpOpenerFor(lease, options.connectTimeoutMs)
                val server = Socks5Server(address, rule.localPort, opener)
                OpenForward(server.boundPort, server::close)
            }
        }
    }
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
