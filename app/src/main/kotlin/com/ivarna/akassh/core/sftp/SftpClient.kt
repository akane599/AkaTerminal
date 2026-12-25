package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** @property isDirectory false for a symlink, whatever it points to */
internal data class SftpAttributes(
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val permissionsString: String,
)

internal data class SftpItem(val name: String, val attributes: SftpAttributes)

/**
 * The SFTP operations [SftpSession] is built on. Paths are literal, without wildcards.
 *
 * All of them block, throw [IOException] on failure ([FileNotFoundException] if there is no such
 * file) and must not overlap, streams included. Only [close] may be called at any time.
 */
internal interface SftpChannelApi : Closeable {
    /** The directory the session started in, as an absolute path. */
    fun pwd(): String

    /** Everything in [path], `.` and `..` included, with the attributes of symlinks themselves. */
    fun list(path: String): List<SftpItem>

    /** Follows symlinks. */
    fun stat(path: String): SftpAttributes

    /** Doesn't follow a symlink at [path]. */
    fun lstat(path: String): SftpAttributes

    fun openRead(path: String): InputStream

    /** Creates or truncates the file. Closing the stream can fail too, and then so has the upload. */
    fun openWrite(path: String): OutputStream

    fun mkdir(path: String)

    /** May replace an existing [newPath]. */
    fun rename(oldPath: String, newPath: String)

    /** Removes a file, or a symlink itself. */
    fun rm(path: String)

    /** Only removes an empty directory. */
    fun rmdir(path: String)
}

/** Browses hosts over the SSH connection that their terminals and tunnels use too. */
class SftpRepository internal constructor(
    private val connector: SshConnector,
    private val ioDispatcher: CoroutineDispatcher,
    private val openChannel: (SshSessionLease, SshConnectOptions) -> SftpChannelApi,
) {
    constructor(connector: SshConnector) : this(
        connector,
        Dispatchers.IO,
        { lease, options -> JschSftpChannel(lease, options.connectTimeoutMs) },
    )

    suspend fun open(
        host: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
    ): SftpSession {
        val lease = connector.acquire(host, lookup, interaction, options)
        var session: SftpSession? = null
        try {
            // Stored from inside: a cancellation at the last moment would drop a returned session.
            withContext(ioDispatcher) { session = SftpSession(lease, openChannel(lease, options), ioDispatcher) }
            return checkNotNull(session)
        } catch (e: Throwable) {
            session?.close() ?: lease.close()
            throw e
        }
    }
}

/**
 * An SFTP session on [host]. Operations run one after the other, so a transfer that shouldn't hold up
 * the browsing needs a session of its own, which shares the connection.
 *
 * Paths may be relative to [pwd]. Failures are [IOException]s; cancelling a transfer takes effect with
 * the next chunk. Closing the session leaves everything else on the connection running.
 */
class SftpSession internal constructor(
    private val lease: SshSessionLease,
    private val channel: SftpChannelApi,
    private val ioDispatcher: CoroutineDispatcher,
) : Closeable {

    private val isClosed = AtomicBoolean()
    private val mutex = Mutex()

    val host: HostProfile get() = lease.hostProfile

    val isConnected: Boolean get() = !isClosed.get() && lease.isConnected

    suspend fun pwd(): String = onChannel { channel.pwd() }

    suspend fun list(
        path: String,
        showHidden: Boolean = false,
        sortBy: SftpSort = SftpSort.NAME,
    ): List<RemoteFileEntry> = onChannel {
        val dir = resolve(path)
        channel.list(dir)
            .filter { isChild(it.name) && (showHidden || !it.name.startsWith('.')) }
            .map { item ->
                currentCoroutineContext().ensureActive()
                toEntry(dir, item)
            }
            .sortedWith(comparator(sortBy))
    }

    /** [onProgress] is called on a background thread. [output] is flushed but not closed. */
    suspend fun download(
        remotePath: String,
        output: OutputStream,
        onProgress: (TransferProgress) -> Unit = {},
    ) = onChannel {
        val path = resolve(remotePath)
        val attributes = requireFile(path)
        channel.openRead(path).use { copy(it, output, attributes.sizeBytes, onProgress) }
        output.flush()
    }

    /**
     * Replaces an existing file. A transfer that fails or is cancelled leaves what was written until then.
     *
     * [onProgress] is called on a background thread. [input] is not closed.
     */
    suspend fun upload(
        input: InputStream,
        remotePath: String,
        totalBytes: Long = -1L,
        onProgress: (TransferProgress) -> Unit = {},
    ) = onChannel {
        channel.openWrite(resolve(remotePath)).use { copy(input, it, totalBytes, onProgress) }
    }

    suspend fun mkdir(path: String) = onChannel { channel.mkdir(resolve(path)) }

    /** Fails if [newPath] exists. */
    suspend fun rename(oldPath: String, newPath: String) = onChannel {
        val from = resolve(oldPath)
        val to = resolve(newPath)
        if (from == to) return@onChannel
        // Many servers would replace it without a word.
        val isTaken = try {
            channel.lstat(to)
            true
        } catch (_: FileNotFoundException) {
            false
        }
        if (isTaken) throw IOException("$to already exists")
        channel.rename(from, to)
    }

    /** Symlinks are removed themselves, never what they point to. */
    suspend fun delete(path: String, recursive: Boolean = false) = onChannel {
        if (path.isBlank()) throw IOException("No path to delete")
        val target = resolve(path)
        // The home directory or one above it: rather a mistake than a wish.
        if (target == "/" || "${SftpPaths.normalize(channel.pwd())}/".startsWith("$target/")) {
            throw IOException("Refusing to delete $target")
        }
        deleteEntry(target, recursive)
    }

    /** The start of a file as text, decoding at most [maxBytes]. */
    suspend fun readTextPreview(remotePath: String, maxBytes: Int = 512 * 1024): String = onChannel {
        require(maxBytes >= 0) { "maxBytes is negative" }
        val path = resolve(remotePath)
        requireFile(path)
        val bytes = ByteArrayOutputStream()
        channel.openRead(path).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (bytes.size() < maxBytes) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - bytes.size()))
                if (count < 0) break
                bytes.write(buffer, 0, count)
            }
        }
        val content = bytes.toByteArray()
        val end = if (content.size == maxBytes) completeUtf8Length(content) else content.size
        content.decodeToString(0, end)
    }

    /** Returns at once, also on the main thread; a running operation fails. */
    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        CoroutineScope(ioDispatcher).launch {
            try {
                runCatching { channel.close() }
            } finally {
                lease.close()
            }
        }
    }

    private suspend fun <T> onChannel(block: suspend () -> T): T = withContext(ioDispatcher) {
        mutex.withLock {
            if (isClosed.get()) throw IOException("The SFTP session is closed")
            block()
        }
    }

    /** Absolute and without a trailing slash, which would make the server follow a symlink. */
    private fun resolve(path: String): String =
        if (path.startsWith('/')) SftpPaths.normalize(path) else SftpPaths.join(channel.pwd(), path)

    private fun requireFile(path: String): SftpAttributes =
        channel.stat(path).also { if (it.isDirectory) throw IOException("$path is a directory") }

    private fun toEntry(dir: String, item: SftpItem): RemoteFileEntry {
        val path = SftpPaths.join(dir, item.name)
        val own = item.attributes
        val target = if (own.isSymlink) {
            try {
                channel.stat(path)
            } catch (_: IOException) {
                own // Broken, or not ours to see.
            }
        } else {
            own
        }
        return RemoteFileEntry(
            name = item.name,
            path = path,
            isDirectory = target.isDirectory,
            isSymlink = own.isSymlink,
            sizeBytes = target.sizeBytes,
            modifiedEpochSec = target.modifiedEpochSec,
            permissionsString = own.permissionsString,
        )
    }

    private suspend fun deleteEntry(path: String, recursive: Boolean) {
        currentCoroutineContext().ensureActive()
        // Asked again for every directory, as the listing it was found in may be outdated by now.
        val attributes = channel.lstat(path)
        if (attributes.isSymlink || !attributes.isDirectory) {
            channel.rm(path)
            return
        }
        if (recursive) {
            for (child in channel.list(path)) {
                currentCoroutineContext().ensureActive()
                if (!isChild(child.name)) continue
                val childPath = SftpPaths.join(path, child.name)
                if (child.attributes.isDirectory && !child.attributes.isSymlink) {
                    deleteEntry(childPath, recursive = true)
                } else {
                    channel.rm(childPath)
                }
            }
        }
        channel.rmdir(path)
    }

    private suspend fun copy(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        onProgress: (TransferProgress) -> Unit,
    ) {
        val buffer = ByteArray(BUFFER_BYTES)
        var transferred = 0L
        onProgress(TransferProgress(0, totalBytes))
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            output.write(buffer, 0, count)
            transferred += count
            onProgress(TransferProgress(transferred, totalBytes))
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024

        /** Names with a slash are not valid, and could lead out of the directory (here or on this device). */
        fun isChild(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name

        fun comparator(sortBy: SftpSort): Comparator<RemoteFileEntry> {
            val byName = compareBy<RemoteFileEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.name }
            val directoriesFirst = compareByDescending<RemoteFileEntry> { it.isDirectory }
            return when (sortBy) {
                SftpSort.NAME -> directoriesFirst
                SftpSort.SIZE -> directoriesFirst.thenByDescending { if (it.isDirectory) 0L else it.sizeBytes }
                SftpSort.MODIFIED -> directoriesFirst.thenByDescending { it.modifiedEpochSec }
            }.then(byName)
        }

        /** The length without a character that was cut off at the end of [bytes]. */
        fun completeUtf8Length(bytes: ByteArray): Int {
            for (length in 1..minOf(3, bytes.size)) {
                val byte = bytes[bytes.size - length].toInt() and 0xff
                if (byte and 0xc0 == 0x80) continue // Not the first byte of its character.
                val needed = when {
                    byte >= 0xf0 -> 4
                    byte >= 0xe0 -> 3
                    byte >= 0xc0 -> 2
                    else -> 1
                }
                return if (needed > length) bytes.size - length else bytes.size
            }
            return bytes.size
        }
    }
}
