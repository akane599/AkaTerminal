package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.ssh.SshChannelRefusedException
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.connectOrRefused
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * SFTP over JSch. Doesn't close [lease].
 *
 * JSch matches replies to requests by their order alone. Once something goes wrong halfway, the next
 * operation would read the replies of the last one (or wait forever for one that has come already),
 * so the channel is replaced then.
 *
 * JSch also sends on a channel it has closed already, and sshd ends the whole connection over that. So
 * every call into JSch holds [inUse], and none starts once the channel is closed.
 */
internal class JschSftpChannel(
    private val lease: SshSessionLease,
    private val connectTimeoutMs: Int,
    private val closeWaitMs: Long = CLOSE_WAIT_MS,
) : SftpChannelApi {

    @Volatile private var channel: ChannelSftp? = null
    @Volatile private var isClosed = false
    private val inUse = ReentrantLock()

    internal val activeChannel: ChannelSftp? get() = channel

    init {
        connected()
    }

    override fun pwd(): String = call(".") { it.pwd() }

    override fun list(path: String): List<SftpItem> =
        call(path) { sftp ->
            val items = ArrayList<SftpItem>()
            // A large directory takes many requests, more than [close] waits for.
            sftp.ls(literal(path)) {
                items += SftpItem(it.filename, it.attrs.toAttributes())
                if (isClosed) ChannelSftp.LsEntrySelector.BREAK else ChannelSftp.LsEntrySelector.CONTINUE
            }
            ensureOpen()
            items
        }

    override fun stat(path: String): SftpAttributes = call(path) { it.stat(literal(path)).toAttributes() }

    override fun lstat(path: String): SftpAttributes = call(path) { it.lstat(literal(path)).toAttributes() }

    // Doesn't know wildcards.
    override fun realpath(path: String): String = call(path) { it.realpath(path) }

    override fun openRead(path: String): InputStream = call(path) { GuardedInput(it, it.get(literal(path))) }

    override fun openWrite(path: String): OutputStream = call(path) { GuardedOutput(it, it.put(literal(path))) }

    // Doesn't know wildcards.
    override fun mkdir(path: String) = call(path) { it.mkdir(path) }

    override fun rename(oldPath: String, newPath: String) =
        call(oldPath) { it.rename(literal(oldPath), literal(newPath)) }

    override fun chmod(path: String, mode: Int) = call(path) { it.chmod(mode, literal(path)) }

    override fun chown(path: String, uid: Int, gid: Int) = call(path) {
        // The group first: a file that was given away is no longer ours to change.
        it.chgrp(gid, literal(path))
        it.chown(uid, literal(path))
    }

    override fun rm(path: String) = call(path) { it.rm(literal(path)) }

    override fun rmdir(path: String) = call(path) { it.rmdir(literal(path)) }

    /** Blocks for a moment while another thread is in a call. */
    override fun close() {
        isClosed = true
        // A call that takes longer waits for the server, and has sent what it had to. Only the disconnect
        // ends it, on a dead connection.
        val isIdle = inUse.tryLock(closeWaitMs, TimeUnit.MILLISECONDS)
        try {
            discard()
        } finally {
            if (isIdle) inUse.unlock()
        }
    }

    private fun connected(): ChannelSftp {
        if (isClosed) throw IOException("The SFTP session is closed")
        channel?.takeIf { it.isConnected }?.let { existing ->
            if (isClosed) throw IOException("The SFTP session is closed")
            return existing
        }
        val opened = lease.openChannel("sftp") as? ChannelSftp
            ?: throw IOException("Couldn't open an SFTP channel")
        if (isClosed) {
            opened.disconnect()
            throw IOException("The SFTP session is closed")
        }
        try {
            opened.connectOrRefused(connectTimeoutMs)
        } catch (e: SshChannelRefusedException) {
            opened.disconnect()
            throw e
        } catch (e: JSchException) {
            opened.disconnect()
            throw IOException("Couldn't start SFTP: ${e.message}", e)
        }
        channel = opened
        // [close] either saw the channel, or is seen here.
        if (isClosed) {
            discard()
            throw IOException("The SFTP session is closed")
        }
        return opened
    }

    private fun discard() {
        val current = channel
        channel = null
        current?.disconnect()
    }

    private inline fun <T> call(path: String, operation: (ChannelSftp) -> T): T = inUse.withLock {
        val sftp = connected()
        try {
            operation(sftp)
        } catch (e: SftpException) {
            throw handleSftpException(path, e)
        }
    }

    private fun ensureOpen() {
        if (isClosed) throw IOException("The SFTP session is closed")
    }

    /** For the streams of [sftp], which end with it. */
    private inline fun <T> streaming(sftp: ChannelSftp, operation: () -> T): T = inUse.withLock {
        ensureOpen()
        if (!sftp.isConnected) throw IOException("The SFTP channel was closed")
        operation()
    }

    internal fun handleSftpException(path: String, e: SftpException): IOException {
        // A cause means that it wasn't the server that said no.
        if (e.cause != null) discard()
        return when (e.id) {
            ChannelSftp.SSH_FX_NO_SUCH_FILE -> FileNotFoundException("$path: No such file or directory")
            ChannelSftp.SSH_FX_PERMISSION_DENIED -> IOException("$path: Permission denied", e)
            else -> IOException("$path: ${e.message}", e)
        }
    }

    /** Runs the operations of one stream. After a failure the channel is out of step, and the stream over. */
    internal class StreamGuard(private val onFailure: () -> Unit) {
        private var isOver = false

        inline fun <T> run(operation: () -> T): T {
            if (isOver) throw IOException("The stream is closed")
            try {
                return operation()
            } catch (e: Exception) {
                isOver = true
                onFailure()
                throw e as? IOException ?: IOException(e.toString(), e)
            }
        }

        inline fun close(operation: () -> Unit) {
            if (isOver) return
            run(operation)
            isOver = true
        }
    }

    private inner class GuardedInput(private val sftp: ChannelSftp, private val stream: InputStream) : InputStream() {
        private val guard = StreamGuard(::discard)

        override fun read(): Int = guard.run { streaming(sftp) { stream.read() } }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            guard.run { streaming(sftp) { stream.read(b, off, len) } }

        override fun close() = guard.close { streaming(sftp) { stream.close() } }
    }

    private inner class GuardedOutput(private val sftp: ChannelSftp, private val stream: OutputStream) : OutputStream() {
        private val guard = StreamGuard(::discard)

        override fun write(b: Int) = guard.run { streaming(sftp) { stream.write(b) } }

        // Packet by packet: on a slow connection, [close] may not wait for more than the one being sent.
        override fun write(b: ByteArray, off: Int, len: Int) = guard.run {
            for (start in off until off + len step PACKET_BYTES) {
                streaming(sftp) { stream.write(b, start, minOf(PACKET_BYTES, off + len - start)) }
            }
        }

        override fun close() = guard.close { streaming(sftp) { stream.close() } }
    }

    internal companion object {
        /** JSch takes paths for patterns: without this, deleting a file named `*` would empty its directory. */
        fun literal(path: String): String = path.replace(WILDCARDS) { "\\" + it.value }

        private const val CLOSE_WAIT_MS = 1_000L

        /** Less than JSch puts into one packet, which is 32 KiB with its headers. */
        private const val PACKET_BYTES = 32_000

        /** 07777 */
        const val MODE_BITS = 0xfff

        val WILDCARDS = Regex("""[\\*?]""")

        fun SftpATTRS.toAttributes() = SftpAttributes(
            isDirectory = isDir,
            isSymlink = isLink,
            sizeBytes = size,
            // An unsigned number in an int.
            modifiedEpochSec = mTime.toLong() and 0xffffffffL,
            permissionsString = permissionsString,
            mode = (permissions and MODE_BITS).takeIf { flags and SftpATTRS.SSH_FILEXFER_ATTR_PERMISSIONS != 0 },
            uid = uId.takeIf { flags and SftpATTRS.SSH_FILEXFER_ATTR_UIDGID != 0 },
            gid = gId.takeIf { flags and SftpATTRS.SSH_FILEXFER_ATTR_UIDGID != 0 },
        )
    }
}
