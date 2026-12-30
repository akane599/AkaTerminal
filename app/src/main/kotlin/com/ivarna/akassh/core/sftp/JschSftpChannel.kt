package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.ssh.SshSessionLease
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * SFTP over JSch. Doesn't close [lease].
 *
 * JSch matches replies to requests by their order alone. Once something goes wrong halfway, the next
 * operation would read the replies of the last one (or wait forever for one that has come already),
 * so the channel is replaced then.
 */
internal class JschSftpChannel(
    private val lease: SshSessionLease,
    private val connectTimeoutMs: Int,
) : SftpChannelApi {

    @Volatile private var channel: ChannelSftp? = null
    @Volatile private var isClosed = false

    internal val activeChannel: ChannelSftp? get() = channel

    init {
        connected()
    }

    override fun pwd(): String = call(".") { it.pwd() }

    override fun list(path: String): List<SftpItem> =
        call(path) { sftp -> sftp.ls(literal(path)).map { SftpItem(it.filename, it.attrs.toAttributes()) } }

    override fun stat(path: String): SftpAttributes = call(path) { it.stat(literal(path)).toAttributes() }

    override fun lstat(path: String): SftpAttributes = call(path) { it.lstat(literal(path)).toAttributes() }

    // Doesn't know wildcards.
    override fun realpath(path: String): String = call(path) { it.realpath(path) }

    override fun openRead(path: String): InputStream = GuardedInput(call(path) { it.get(literal(path)) })

    override fun openWrite(path: String): OutputStream = GuardedOutput(call(path) { it.put(literal(path)) })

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

    override fun close() {
        isClosed = true
        discard()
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
            opened.connect(connectTimeoutMs)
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

    private inline fun <T> call(path: String, operation: (ChannelSftp) -> T): T {
        val sftp = connected()
        try {
            return operation(sftp)
        } catch (e: SftpException) {
            throw handleSftpException(path, e)
        }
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

    private inner class GuardedInput(private val stream: InputStream) : InputStream() {
        private val guard = StreamGuard(::discard)

        override fun read(): Int = guard.run { stream.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = guard.run { stream.read(b, off, len) }

        override fun close() = guard.close { stream.close() }
    }

    private inner class GuardedOutput(private val stream: OutputStream) : OutputStream() {
        private val guard = StreamGuard(::discard)

        override fun write(b: Int) = guard.run { stream.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = guard.run { stream.write(b, off, len) }

        override fun close() = guard.close { stream.close() }
    }

    internal companion object {
        /** JSch takes paths for patterns: without this, deleting a file named `*` would empty its directory. */
        fun literal(path: String): String = path.replace(WILDCARDS) { "\\" + it.value }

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
