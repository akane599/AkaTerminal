package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.isRetryableIsolated
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * @property isDirectory false for a symlink, whatever it points to
 * @property mode the permission bits, `0xfff` at most, or null if the server didn't say; the same goes
 *   for [uid] and [gid]
 */
internal data class SftpAttributes(
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val permissionsString: String,
    val mode: Int? = null,
    val uid: Int? = null,
    val gid: Int? = null,
)

internal data class SftpItem(val name: String, val attributes: SftpAttributes)

internal data class SftpListing(
    val entries: List<RemoteFileEntry>,
    val unresolvedSymlinkPaths: Set<String>,
)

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

    /** [path] with all symlinks followed. */
    fun realpath(path: String): String

    fun openRead(path: String): InputStream

    /** Creates or truncates the file. Closing the stream can fail too, and then so has the upload. */
    fun openWrite(path: String): OutputStream

    fun mkdir(path: String)

    /** May replace an existing [newPath]. */
    fun rename(oldPath: String, newPath: String)

    fun chmod(path: String, mode: Int)

    fun chown(path: String, uid: Int, gid: Int)

    /** Removes a file, or a symlink itself. */
    fun rm(path: String)

    /** Only removes an empty directory. */
    fun rmdir(path: String)
}

/** Browses hosts over the SSH connection that their terminals and tunnels use too, unless that is full. */
class SftpRepository internal constructor(
    private val connector: SshConnector,
    private val ioDispatcher: CoroutineDispatcher,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    private val openChannel: (SshSessionLease, SshConnectOptions) -> SftpChannelApi,
) {
    constructor(
        connector: SshConnector,
        cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        connector,
        Dispatchers.IO,
        cleanupScope,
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
            withContext(ioDispatcher) {
                session = SftpSession(lease, openChannel(lease, options), ioDispatcher, cleanupScope)
            }
            return checkNotNull(session)
        } catch (e: Throwable) {
            val isRetryable = isRetryableIsolated(e, lease)
            session?.close() ?: lease.close()
            if (!isRetryable) throw e
        }
        return open(host, lookup, interaction, options.copy(isolated = true))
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
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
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
    ): List<RemoteFileEntry> = listWithUnresolved(path, showHidden, sortBy).entries

    /**
     * Lists [path], eagerly resolving at most [maxEagerSymlinkStats] symlinks via `stat()` so
     * symlink-heavy directories (e.g. `/usr/bin`) never stall on N+1 serial RTTs. Remaining symlinks
     * keep their own `lstat`/readdir attributes and are returned in [SftpListing.unresolvedSymlinkPaths]
     * for lazy resolution via [resolveEntry] on demand.
     */
    internal suspend fun listWithUnresolved(
        path: String,
        showHidden: Boolean = false,
        sortBy: SftpSort = SftpSort.NAME,
        maxEagerSymlinkStats: Int = MAX_EAGER_SYMLINK_STATS,
    ): SftpListing = onChannel {
        val dir = resolve(path)
        val unresolved = HashSet<String>()
        var resolvedSymlinks = 0
        val entries = channel.list(dir)
            .filter { isChild(it.name) && (showHidden || !it.name.startsWith('.')) }
            .map { item ->
                currentCoroutineContext().ensureActive()
                val shouldResolve = item.attributes.isSymlink && resolvedSymlinks < maxEagerSymlinkStats
                if (shouldResolve) {
                    resolvedSymlinks++
                } else if (item.attributes.isSymlink) {
                    unresolved += SftpPaths.join(dir, item.name)
                }
                toEntry(dir, item, resolveSymlink = shouldResolve)
            }
            .sortedWith(comparator(sortBy))
        SftpListing(entries, unresolved)
    }

    /** Resolves a symlink entry's target attributes lazily via a single `stat()`. */
    suspend fun resolveEntry(entry: RemoteFileEntry): RemoteFileEntry = onChannel {
        if (!entry.isSymlink) return@onChannel entry
        val target = try {
            channel.stat(entry.path)
        } catch (e: IOException) {
            if (!lease.isConnected) throw e
            return@onChannel entry // Broken, or not ours to see.
        }
        entry.copy(
            isDirectory = target.isDirectory,
            sizeBytes = target.sizeBytes,
            modifiedEpochSec = target.modifiedEpochSec,
        )
    }

    /**
     * Returns the subset of [candidates] that already exist directly inside [path] (hidden files
     * and broken symlinks included), without issuing per-symlink `stat()` calls.
     *
     * Uses `lstat()` per candidate for small batches (up to [EXISTING_NAMES_LSTAT_LIMIT]) and a
     * single raw `list()` for larger batches.
     */
    suspend fun existingNames(path: String, candidates: Collection<String>): Set<String> = onChannel {
        val unique = candidates.filterTo(LinkedHashSet()) { isChild(it) }
        if (unique.isEmpty()) return@onChannel emptySet()
        val dir = resolve(path)
        if (unique.size <= EXISTING_NAMES_LSTAT_LIMIT) {
            val found = HashSet<String>(unique.size)
            for (name in unique) {
                currentCoroutineContext().ensureActive()
                val exists = try {
                    channel.lstat(SftpPaths.join(dir, name))
                    true
                } catch (_: FileNotFoundException) {
                    false
                }
                if (exists) found += name
            }
            found
        } else {
            channel.list(dir)
                .asSequence()
                .map { it.name }
                .filterTo(HashSet()) { isChild(it) && it in unique }
        }
    }

    /** Counts direct children of [path], hidden entries included, without resolving symlinks. */
    suspend fun childCount(path: String): Int = onChannel {
        val dir = resolve(path)
        channel.list(dir).count { isChild(it.name) }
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
     * Replaces an existing file only once all of [input] has arrived next to it: if the transfer fails or
     * is cancelled, the old file is still there. A new file keeps what was written until then, and so
     * does an existing one in a directory that takes no new files.
     *
     * [onProgress] is called on a background thread. [input] is not closed.
     */
    suspend fun upload(
        input: InputStream,
        remotePath: String,
        totalBytes: Long = -1L,
        onProgress: (TransferProgress) -> Unit = {},
    ) = onChannel {
        val path = resolve(remotePath)
        val existing = try {
            requireFile(path)
        } catch (_: FileNotFoundException) {
            null
        }
        // Replacing a symlink itself would leave the file it points to as it was.
        val target = if (existing == null) path else channel.realpath(path)
        val staged = existing?.let { createStaged(target) }
        if (existing == null || staged == null) {
            val output = channel.openWrite(path)
            try {
                output.use { copy(input, it, totalBytes, onProgress) }
            } catch (e: IOException) {
                if (existing == null) throw e
                throw IOException("${e.message ?: e}. $path was overwritten in place and may be incomplete.", e)
            }
            return@onChannel
        }
        try {
            channel.openWrite(staged.file).use { copy(input, it, totalBytes, onProgress) }
            copyAccess(existing, staged.file)
            currentCoroutineContext().ensureActive()
            replace(target, staged.file)
        } catch (e: Throwable) {
            if (!isClosed.get()) runCatching { channel.rm(staged.file) }
            throw e
        } finally {
            if (!isClosed.get()) runCatching { channel.rmdir(staged.dir) }
        }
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
            // A server that ignores case finds the file itself there, but lists it under its old name.
            !from.equals(to, ignoreCase = true) ||
                channel.list(SftpPaths.parent(to)).any { it.name == to.substringAfterLast('/') }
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
        val pwd = SftpPaths.normalize(channel.pwd())
        // The home directory or one above it: rather a mistake than a wish.
        if (isProtected(target, pwd)) {
            throw IOException("Refusing to delete $target")
        }
        val attributes = channel.lstat(target)
        if (!attributes.isSymlink && attributes.isDirectory) {
            val realTarget = SftpPaths.normalize(channel.realpath(target))
            val realPwd = SftpPaths.normalize(channel.realpath(pwd))
            if (isProtected(realTarget, realPwd)) {
                throw IOException("Refusing to delete $target")
            }
        }
        deleteEntry(target, recursive, attributes)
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

    /**
     * [close], but an operation that was cancelled gets up to [timeoutMs] to clean up after itself. It
     * may never end on its own, on a dead connection.
     */
    fun closeAfterCancelling(timeoutMs: Long = CLEANUP_TIMEOUT_MS) {
        cleanupScope.launch(ioDispatcher) {
            withTimeoutOrNull(timeoutMs) { mutex.withLock { } }
            close()
        }
    }

    /** Returns at once, also on the main thread; a running operation fails. */
    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        cleanupScope.launch(ioDispatcher) {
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

    private data class StagedFile(val dir: String, val file: String)

    /**
     * An empty `0600` file inside an owner-only (`0700`) staging directory next to [target], or null
     * if the server can't guarantee owner-only staging (in which case the caller overwrites in place).
     */
    private fun createStaged(target: String): StagedFile? {
        val dir = siblingOf(target, "stage")
        try {
            channel.mkdir(dir)
        } catch (e: IOException) {
            if (!lease.isConnected) throw e
            return null
        }
        var file: String? = null
        try {
            // Lock down the staging directory before creating any file inside it.
            channel.chmod(dir, OWNER_DIR_ONLY)
            val dirAttrs = channel.lstat(dir)
            if (!dirAttrs.isDirectory || dirAttrs.isSymlink || !isOwnerOnly(dirAttrs.mode)) {
                runCatching { channel.rmdir(dir) }
                return null
            }
            val staged = SftpPaths.join(dir, "upload-${UUID.randomUUID().toString().take(8)}.tmp")
            file = staged
            channel.openWrite(staged).close()
            // The file it replaces may be a secret.
            channel.chmod(staged, OWNER_ONLY)
            val fileAttrs = channel.lstat(staged)
            if (fileAttrs.isDirectory || fileAttrs.isSymlink || !isOwnerOnly(fileAttrs.mode)) {
                runCatching { channel.rm(staged) }
                runCatching { channel.rmdir(dir) }
                return null
            }
            return StagedFile(dir, staged)
        } catch (e: IOException) {
            if (!isClosed.get()) {
                file?.let { runCatching { channel.rm(it) } }
                runCatching { channel.rmdir(dir) }
            }
            if (!lease.isConnected) throw e
            return null
        }
    }

    /** As far as the server allows: only root may give files away. */
    private fun copyAccess(from: SftpAttributes, to: String) {
        if (from.uid != null && from.gid != null) {
            ignoringRefusal {
                val now = channel.lstat(to)
                if (now.uid != from.uid || now.gid != from.gid) channel.chown(to, from.uid, from.gid)
            }
        }
        // Last, as a new owner clears some of the bits.
        if (from.mode != null) ignoringRefusal { channel.chmod(to, from.mode) }
    }

    /** Moves [staged] to [target]. At any moment, one of the two versions is complete on the server. */
    private fun replace(target: String, staged: String) {
        try {
            channel.rename(staged, target)
            return
        } catch (e: IOException) {
            if (!lease.isConnected) throw e
        }
        // The server doesn't rename over existing files.
        val backup = siblingOf(target, "bak")
        channel.rename(target, backup)
        try {
            channel.rename(staged, target)
        } catch (e: IOException) {
            try {
                channel.rename(backup, target)
            } catch (_: IOException) {
                throw IOException("$target couldn't be replaced; the old file is now $backup", e)
            }
            throw e
        }
        ignoringRefusal { channel.rm(backup) }
    }

    private inline fun ignoringRefusal(operation: () -> Unit) {
        try {
            operation()
        } catch (_: IOException) {
            // The next operation reports a lost connection.
        }
    }

    private fun toEntry(dir: String, item: SftpItem, resolveSymlink: Boolean): RemoteFileEntry {
        val path = SftpPaths.join(dir, item.name)
        val own = item.attributes
        val target = if (own.isSymlink && resolveSymlink) {
            try {
                channel.stat(path)
            } catch (e: IOException) {
                if (!lease.isConnected) throw e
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

    private data class DeleteFrame(
        val path: String,
        val depth: Int,
        var expanded: Boolean = false,
        val knownAttributes: SftpAttributes? = null,
    )

    private suspend fun deleteEntry(
        root: String,
        recursive: Boolean,
        knownAttributes: SftpAttributes? = null,
    ) {
        val stack = ArrayDeque<DeleteFrame>().apply {
            addLast(DeleteFrame(root, depth = 0, knownAttributes = knownAttributes))
        }
        while (stack.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val frame = stack.last()
            if (frame.expanded) {
                stack.removeLast()
                channel.rmdir(frame.path)
                continue
            }
            // Asked again for every directory, as the listing it was found in may be outdated by now.
            val attributes = frame.knownAttributes ?: channel.lstat(frame.path)
            if (attributes.isSymlink || !attributes.isDirectory) {
                stack.removeLast()
                channel.rm(frame.path)
                continue
            }
            frame.expanded = true
            if (!recursive) continue
            if (frame.depth >= MAX_DELETE_DEPTH) {
                throw IOException("Refusing to delete past depth $MAX_DELETE_DEPTH at ${frame.path}")
            }
            val subdirs = ArrayList<String>()
            for (child in channel.list(frame.path)) {
                currentCoroutineContext().ensureActive()
                if (!isChild(child.name)) continue
                val childPath = SftpPaths.join(frame.path, child.name)
                if (child.attributes.isDirectory && !child.attributes.isSymlink) {
                    subdirs += childPath
                } else {
                    channel.rm(childPath)
                }
            }
            for (i in subdirs.lastIndex downTo 0) {
                stack.addLast(DeleteFrame(subdirs[i], frame.depth + 1))
            }
        }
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

    internal companion object {
        const val MAX_EAGER_SYMLINK_STATS = 64
        const val EXISTING_NAMES_LSTAT_LIMIT = 32

        private const val BUFFER_BYTES = 64 * 1024
        private const val CLEANUP_TIMEOUT_MS = 3_000L
        private const val MAX_DELETE_DEPTH = 256

        /** 0600 */
        private const val OWNER_ONLY = 0x180

        /** 0700 */
        private const val OWNER_DIR_ONLY = 0x1c0

        /** 0077 (group and other rwx bits) */
        private const val GROUP_OR_OTHER = 0x3f

        private fun isOwnerOnly(mode: Int?): Boolean = mode != null && (mode and GROUP_OR_OTHER) == 0

        private fun siblingOf(path: String, extension: String): String = SftpPaths.join(
            SftpPaths.parent(path),
            ".akassh-upload-${UUID.randomUUID().toString().take(8)}.$extension",
        )

        private fun isProtected(candidate: String, home: String): Boolean =
            candidate == "/" || "$home/".startsWith("$candidate/")

        /** Names with a slash are not valid, and could lead out of the directory (here or on this device). */
        private fun isChild(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name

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
        private fun completeUtf8Length(bytes: ByteArray): Int {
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
