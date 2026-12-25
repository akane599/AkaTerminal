package com.ivarna.akassh.core.sftp

/**
 * @property path absolute path on the server
 * @property isDirectory also true for a symlink to a directory
 * @property sizeBytes for a symlink, the size of its target; the same goes for [modifiedEpochSec]
 * @property permissionsString as `ls -l` shows them, e.g. `drwxr-xr-x`; for a symlink, its own
 */
data class RemoteFileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val permissionsString: String,
)

/** @property totalBytes negative if unknown */
data class TransferProgress(val bytesTransferred: Long, val totalBytes: Long)

/** Directories always come first, and are sorted by name for [SIZE]. */
enum class SftpSort {
    NAME,

    /** Largest first. */
    SIZE,

    /** Newest first. */
    MODIFIED,
}

/** One step of a path: [label] to show, [path] to go to. */
data class SftpBreadcrumb(val label: String, val path: String)

/** Works on the text of remote paths only: symlinks are not looked at, so `link/..` is the link's own parent. */
object SftpPaths {

    /** Removes `.`, `..`, repeated and trailing slashes. An empty path is the current directory, `.`. */
    fun normalize(path: String): String {
        val isAbsolute = path.startsWith('/')
        val parts = ArrayList<String>()
        for (part in path.split('/')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part != ".." -> parts += part
                parts.isNotEmpty() && parts.last() != ".." -> parts.removeAt(parts.lastIndex)
                // Nothing is above the root, but there is something above a relative path.
                !isAbsolute -> parts += part
            }
        }
        val joined = parts.joinToString("/")
        return if (isAbsolute) "/$joined" else joined.ifEmpty { "." }
    }

    /** [name] below [dir], also if it starts with a slash. */
    fun join(dir: String, name: String): String = normalize("${dir.ifEmpty { "." }}/$name")

    /** The root is its own parent. */
    fun parent(path: String): String = join(path, "..")

    /** The steps from the root (or the start of a relative path) to [path], which comes last. */
    fun breadcrumbs(path: String): List<SftpBreadcrumb> {
        val normalized = normalize(path)
        val crumbs = ArrayList<SftpBreadcrumb>()
        if (normalized.startsWith('/')) crumbs += SftpBreadcrumb("/", "/")
        for (part in normalized.split('/').filter { it.isNotEmpty() }) {
            val before = crumbs.lastOrNull()?.path.orEmpty()
            crumbs += SftpBreadcrumb(part, if (before.isEmpty() || before == "/") "$before$part" else "$before/$part")
        }
        return crumbs
    }
}
