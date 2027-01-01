package com.ivarna.akassh.core.sftp

import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.FakeLease
import com.ivarna.akassh.core.ssh.FakeLookup
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class SftpRepositoryTest {

    private val lease = FakeLease(host("web"))
    private val remote = FakeSftp()

    // Opening and closing

    @Test
    fun `closing the session closes the channel and releases the connection once`() = runTest {
        val session = open()
        assertTrue(session.isConnected)

        session.close()
        session.close()

        assertEquals(1, remote.closeCount)
        assertEquals(1, lease.closeCount)
        assertFalse(session.isConnected)
        assertFails { session.pwd() }
    }

    @Test
    fun `close and closeAfterCancelling run teardown inside the injected cleanupScope`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cleanupScope = CoroutineScope(SupervisorJob() + dispatcher)
        val firstLease = FakeLease(host("web"))
        val firstChannel = FakeSftp()
        val firstRepo = SftpRepository(FakeConnector(firstLease), dispatcher, cleanupScope) { _, _ -> firstChannel }
        val firstSession = firstRepo.open(host("web"), FakeLookup(), FakeInteraction())

        firstSession.close()
        assertTrue("close() must launch on cleanupScope", cleanupScope.coroutineContext.job.children.any())
        assertEquals(0, firstChannel.closeCount)

        advanceUntilIdle()
        assertEquals(1, firstChannel.closeCount)
        assertEquals(1, firstLease.closeCount)

        val secondLease = FakeLease(host("web"))
        val secondChannel = FakeSftp()
        val secondRepo = SftpRepository(FakeConnector(secondLease), dispatcher, cleanupScope) { _, _ -> secondChannel }
        val secondSession = secondRepo.open(host("web"), FakeLookup(), FakeInteraction())

        secondSession.closeAfterCancelling(timeoutMs = 100L)
        assertTrue(
            "closeAfterCancelling() must launch on cleanupScope",
            cleanupScope.coroutineContext.job.children.any(),
        )
        assertEquals(0, secondChannel.closeCount)

        advanceUntilIdle()
        assertEquals(1, secondChannel.closeCount)
        assertEquals(1, secondLease.closeCount)
        cleanupScope.cancel()
    }

    @Test
    fun `a channel that doesn't open releases the connection`() = runTest {
        val repository = SftpRepository(FakeConnector(lease), UnconfinedTestDispatcher(testScheduler)) { _, _ ->
            throw IOException("SFTP is disabled")
        }

        assertFails { repository.open(host("web"), FakeLookup(), FakeInteraction()) }

        assertEquals(1, lease.closeCount)
    }

    // Listing

    @Test
    fun `directories come first, then files by name, hidden ones left out`() = runTest {
        remote.dir("/home/akane/zoo")
        remote.dir("/home/akane/Apps")
        remote.file("/home/akane/b.txt")
        remote.file("/home/akane/A.txt")
        remote.file("/home/akane/.bashrc")

        val entries = open().list("/home/akane/")

        assertEquals(listOf("Apps", "zoo", "A.txt", "b.txt"), entries.map { it.name })
        assertEquals("/home/akane/Apps", entries.first().path)
    }

    @Test
    fun `hidden files are shown on request, but never the directory itself`() = runTest {
        remote.dir("/home/akane/.ssh")
        remote.file("/home/akane/.bashrc")
        remote.file("/home/akane/a")

        assertEquals(listOf(".ssh", ".bashrc", "a"), open().list(".", showHidden = true).map { it.name })
    }

    @Test
    fun `size and date sort the largest and newest first`() = runTest {
        remote.dir("/home/akane/old", modified = 1)
        remote.dir("/home/akane/recent", modified = 9)
        remote.file("/home/akane/small", size = 1, modified = 3)
        remote.file("/home/akane/large", size = 100, modified = 2)
        remote.file("/home/akane/also small", size = 1, modified = 4)
        val session = open()

        assertEquals(
            listOf("old", "recent", "large", "also small", "small"),
            session.list(".", sortBy = SftpSort.SIZE).map { it.name },
        )
        assertEquals(
            listOf("recent", "old", "also small", "small", "large"),
            session.list(".", sortBy = SftpSort.MODIFIED).map { it.name },
        )
    }

    @Test
    fun `symlinks show what they point to`() = runTest {
        remote.dir("/data")
        remote.file("/data/big", size = 500)
        remote.link("/home/akane/z-dir", "/data")
        remote.link("/home/akane/file", "/data/big")
        remote.link("/home/akane/broken", "/nowhere")
        remote.file("/home/akane/a")

        val entries = open().list("/home/akane")

        assertEquals(listOf("z-dir", "a", "broken", "file"), entries.map { it.name })
        val byName = entries.associateBy { it.name }
        assertTrue(byName.getValue("z-dir").run { isDirectory && isSymlink })
        assertTrue(byName.getValue("file").run { !isDirectory && isSymlink && sizeBytes == 500L })
        assertTrue(byName.getValue("broken").run { !isDirectory && isSymlink })
        assertFalse(byName.getValue("a").isSymlink)
    }

    @Test
    fun `names that lead out of the directory are ignored`() = runTest {
        remote.file("/home/akane/a")
        remote.extraItems += "../../etc/passwd"

        assertEquals(listOf("a"), open().list(".").map { it.name })
    }

    @Test
    fun `losing the connection while resolving a symlink fails the listing`() = runTest {
        remote.dir("/data")
        remote.link("/home/akane/link-to-dir", "/data")
        remote.onListed = {
            lease.close()
            remote.statError = IOException("The connection was lost")
        }

        assertFails { open().list("/home/akane") }
    }

    @Test
    fun `list caps eager symlink stat round-trips on symlink-heavy directories`() = runTest {
        remote.dir("/usr")
        remote.dir("/usr/bin")
        remote.dir("/usr/share")
        remote.file("/usr/share/target", content(42))
        remote.file("/usr/bin/regular", content(10))
        for (i in 1..500) {
            remote.link("/usr/bin/link-%03d".format(i), if (i % 10 == 0) "/usr/share" else "/usr/share/target")
        }

        val entries = open().list("/usr/bin")

        assertEquals(501, entries.size)
        assertEquals(1, remote.listCalls)
        assertTrue(
            "Expected eager symlink stat() calls to be capped at <= 64, got ${remote.statCalls}",
            remote.statCalls <= 64,
        )
    }

    @Test
    fun `listWithUnresolved and resolveEntry resolve capped symlinks lazily on demand`() = runTest {
        remote.dir("/targets")
        remote.dir("/targets/sub")
        remote.file("/targets/big", content(500))
        remote.dir("/usr")
        remote.dir("/usr/bin")
        for (i in 1..80) {
            val target = when (i) {
                70 -> "/targets/sub"
                71 -> "/targets/big"
                72 -> "/targets/missing"
                else -> "/targets/big"
            }
            remote.link("/usr/bin/link-%03d".format(i), target)
        }
        val session = open()

        val listing = session.listWithUnresolved("/usr/bin")

        assertEquals(80, listing.entries.size)
        assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS, remote.statCalls)
        assertEquals(80 - SftpSession.MAX_EAGER_SYMLINK_STATS, listing.unresolvedSymlinkPaths.size)
        assertTrue("/usr/bin/link-070" in listing.unresolvedSymlinkPaths)
        assertTrue("/usr/bin/link-071" in listing.unresolvedSymlinkPaths)
        assertTrue("/usr/bin/link-072" in listing.unresolvedSymlinkPaths)

        val dirEntry = listing.entries.first { it.name == "link-070" }
        assertFalse(dirEntry.isDirectory)
        val resolvedDir = session.resolveEntry(dirEntry)
        assertTrue(resolvedDir.isDirectory && resolvedDir.isSymlink)
        assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS + 1, remote.statCalls)

        val fileEntry = listing.entries.first { it.name == "link-071" }
        val resolvedFile = session.resolveEntry(fileEntry)
        assertTrue(!resolvedFile.isDirectory && resolvedFile.isSymlink && resolvedFile.sizeBytes == 500L)

        val brokenEntry = listing.entries.first { it.name == "link-072" }
        val resolvedBroken = session.resolveEntry(brokenEntry)
        assertEquals(brokenEntry, resolvedBroken)

        // Connection loss during lazy stat must propagate IOException.
        lease.close()
        remote.statError = IOException("Connection dropped")
        assertFails { session.resolveEntry(brokenEntry) }
    }

    @Test
    fun `existingNames uses lstat for small batches and raw list for large batches without stat`() = runTest {
        remote.dir("/usr")
        remote.dir("/usr/bin")
        remote.file("/usr/bin/keep.txt", content(5))
        remote.file("/usr/bin/.env", content(5))
        remote.link("/usr/bin/broken-link", "/nowhere")
        for (i in 1..200) {
            remote.link("/usr/bin/link-%03d".format(i), "/nowhere")
        }
        val session = open()

        // Empty batch performs 0 channel calls.
        assertEquals(emptySet<String>(), session.existingNames("/usr/bin", emptyList()))
        assertEquals(0, remote.listCalls)
        assertEquals(0, remote.lstatCalls)
        assertEquals(0, remote.statCalls)

        // Small batch (<= 32): uses lstat() per unique candidate, 0 list(), 0 stat().
        val smallFound = session.existingNames(
            "/usr/bin",
            listOf("keep.txt", ".env", "broken-link", "absent.txt", "keep.txt"),
        )
        assertEquals(setOf("keep.txt", ".env", "broken-link"), smallFound)
        assertEquals(0, remote.listCalls)
        assertEquals(4, remote.lstatCalls)
        assertEquals(0, remote.statCalls)

        // Large batch (> 32): uses a single raw list(), 0 additional lstat(), 0 stat().
        remote.lstatCalls = 0
        val largeCandidates = (1..33).map { "candidate-%02d".format(it) } + listOf("keep.txt", ".env")
        val largeFound = session.existingNames("/usr/bin", largeCandidates)
        assertEquals(setOf("keep.txt", ".env"), largeFound)
        assertEquals(1, remote.listCalls)
        assertEquals(0, remote.lstatCalls)
        assertEquals(0, remote.statCalls)
    }

    @Test
    fun `childCount counts visible and hidden children without calling stat`() = runTest {
        remote.dir("/home/akane/folder")
        remote.file("/home/akane/folder/.hidden")
        for (i in 1..200) {
            remote.link("/home/akane/folder/link-%03d".format(i), "/nowhere")
        }
        remote.extraItems += "../../escape"

        val count = open().childCount("/home/akane/folder")

        assertEquals(201, count)
        assertEquals(1, remote.listCalls)
        assertEquals(0, remote.statCalls)
        assertEquals(0, remote.lstatCalls)
    }

    // Transfers

    @Test
    fun `a download arrives complete and reports its progress`() = runTest {
        val content = content(200_000)
        remote.file("/home/akane/my file", content)
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<TransferProgress>()

        open().download("my file", output) { progress += it }

        assertArrayEquals(content, output.toByteArray())
        assertEquals(listOf(0L, 65_536L, 131_072L, 196_608L, 200_000L), progress.map { it.bytesTransferred })
        assertTrue(progress.all { it.totalBytes == 200_000L })
        assertEquals(0, remote.openStreams)
    }

    @Test
    fun `an upload arrives complete and reports its progress`() = runTest {
        val content = content(100_000)
        val progress = mutableListOf<TransferProgress>()

        open().upload(ByteArrayInputStream(content), "/home/akane/new", content.size.toLong()) { progress += it }

        assertArrayEquals(content, remote.files.getValue("/home/akane/new").content)
        assertEquals(listOf(0L, 65_536L, 100_000L), progress.map { it.bytesTransferred })
        assertEquals(0, remote.openStreams)
    }

    @Test
    fun `a cancelled download stops after the current chunk`() = runTest {
        remote.file("/home/akane/large", content(1_000_000))
        val session = open()
        val output = ByteArrayOutputStream()

        val transfer = launch(UnconfinedTestDispatcher(testScheduler)) {
            session.download("large", output) { if (it.bytesTransferred > 0) cancel() }
        }
        transfer.join()

        assertTrue(transfer.isCancelled)
        assertEquals(65_536, output.size())
        assertEquals(0, remote.openStreams)
        assertEquals("/home/akane", session.pwd())
    }

    @Test
    fun `a cancelled upload stops after the current chunk`() = runTest {
        val session = open()

        val transfer = launch(UnconfinedTestDispatcher(testScheduler)) {
            session.upload(ByteArrayInputStream(content(1_000_000)), "new") { if (it.bytesTransferred > 0) cancel() }
        }
        transfer.join()

        assertTrue(transfer.isCancelled)
        assertEquals(65_536, remote.files.getValue("/home/akane/new").content.size)
        assertEquals(0, remote.openStreams)
    }

    @Test
    fun `an upload that fails or is cancelled leaves the existing file alone`() = runTest {
        val old = content(10)
        remote.file("/home/akane/notes", old)
        val session = open()

        val broken = object : InputStream() {
            var isFirst = true
            override fun read(): Int = error("Too slow")
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (isFirst) len.also { isFirst = false } else throw IOException("The network is gone")
        }
        assertFails { session.upload(broken, "notes") }
        val cancelled = launch(UnconfinedTestDispatcher(testScheduler)) {
            session.upload(ByteArrayInputStream(content(1_000_000)), "notes") { if (it.bytesTransferred > 0) cancel() }
        }
        cancelled.join()
        remote.closeError = IOException("Disk full")
        remote.closeErrorFor = { remote.files.getValue(it).mode == 0x180 }
        assertFails { session.upload(ByteArrayInputStream(content(20)), "notes") }

        assertTrue(cancelled.isCancelled)
        assertArrayEquals(old, remote.files.getValue("/home/akane/notes").content)
        assertEquals(setOf("/", "/home", "/home/akane", "/home/akane/notes"), remote.files.keys)
        assertEquals(0, remote.openStreams)
    }

    @Test
    fun `an upload replaces a file with its permissions and owner`() = runTest {
        remote.file("/home/akane/run.sh", content(10), mode = 0x1ed, uid = 33)

        open().upload(ByteArrayInputStream(content(20)), "run.sh")

        val replaced = remote.files.getValue("/home/akane/run.sh")
        assertArrayEquals(content(20), replaced.content)
        assertEquals(0x1ed, replaced.mode)
        assertEquals(33, replaced.uid)
        assertEquals(4, remote.files.size)
    }

    @Test
    fun `an upload to a symlink replaces the file it points to`() = runTest {
        remote.dir("/data")
        remote.file("/data/bashrc", content(10))
        remote.link("/home/akane/.bashrc", "/data/bashrc")

        open().upload(ByteArrayInputStream(content(20)), ".bashrc")

        assertEquals("/data/bashrc", remote.files.getValue("/home/akane/.bashrc").linkTarget)
        assertArrayEquals(content(20), remote.files.getValue("/data/bashrc").content)
        assertEquals(6, remote.files.size)
    }

    @Test
    fun `an upload works on servers that don't rename over a file`() = runTest {
        remote.file("/home/akane/a", content(10))
        remote.canRename = { _, to -> to !in remote.files }

        open().upload(ByteArrayInputStream(content(20)), "a")

        assertArrayEquals(content(20), remote.files.getValue("/home/akane/a").content)
        assertEquals(4, remote.files.size)
    }

    @Test
    fun `the old file comes back when the new one can't be moved into place`() = runTest {
        remote.file("/home/akane/a", content(10))
        remote.canRename = { from, _ -> !from.endsWith(".tmp") }

        assertFails { open().upload(ByteArrayInputStream(content(20)), "a") }

        assertArrayEquals(content(10), remote.files.getValue("/home/akane/a").content)
        assertEquals(4, remote.files.size)
    }

    @Test
    fun `an upload writes to the file itself where the directory takes no others`() = runTest {
        remote.file("/home/akane/a", content(10))
        remote.canCreate = { false }

        open().upload(ByteArrayInputStream(content(20)), "a")

        assertArrayEquals(content(20), remote.files.getValue("/home/akane/a").content)
    }

    @Test
    fun `an upload that fails while it overwrites a file in place says so`() = runTest {
        remote.file("/home/akane/a", content(10))
        remote.canCreate = { false }
        val input = object : InputStream() {
            override fun read(): Int = error("Too slow")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("Read failed")
        }

        val failure = runCatching { open().upload(input, "a") }.exceptionOrNull()

        assertEquals("Read failed. /home/akane/a was overwritten in place and may be incomplete.", failure?.message)
    }

    @Test
    fun `an upload does not downgrade a 0600 file when chmod is refused`() = runTest {
        remote.file("/home/akane/secret", "old".encodeToByteArray(), mode = 0x180)
        remote.canChmod = { false }

        open().upload(ByteArrayInputStream("new-secret".encodeToByteArray()), "secret")

        val updated = remote.files.getValue("/home/akane/secret")
        assertArrayEquals("new-secret".encodeToByteArray(), updated.content)
        assertEquals(0x180, updated.mode)
        assertEquals(setOf("/", "/home", "/home/akane", "/home/akane/secret"), remote.files.keys)
    }

    @Test
    fun `an upload does not downgrade a 0600 file when chmod is silently ignored`() = runTest {
        remote.file("/home/akane/secret", "old".encodeToByteArray(), mode = 0x180)
        remote.ignoreChmod = true

        open().upload(ByteArrayInputStream("new-secret".encodeToByteArray()), "secret")

        val updated = remote.files.getValue("/home/akane/secret")
        assertArrayEquals("new-secret".encodeToByteArray(), updated.content)
        assertEquals(0x180, updated.mode)
        assertEquals(setOf("/", "/home", "/home/akane", "/home/akane/secret"), remote.files.keys)
    }

    @Test
    fun `a staged upload creates its temp file only inside an owner-only staging directory`() = runTest {
        remote.file("/home/akane/secret", "old".encodeToByteArray(), mode = 0x180)
        val observed = mutableListOf<Triple<String, Int, Int>>() // (path, parentMode, fileModeWhenWritten)
        remote.onWriteCommit = { path, size ->
            val parentMode = remote.files.getValue(SftpPaths.parent(path)).mode
            val fileMode = remote.files.getValue(path).mode
            observed += Triple(path, parentMode, if (size > 0) fileMode else -1)
        }

        open().upload(ByteArrayInputStream("new-secret".encodeToByteArray()), "secret")

        assertTrue("expected staged writes", observed.isNotEmpty())
        for ((path, parentMode, writtenMode) in observed) {
            assertTrue("staged file $path must live inside a staging subdir, not directly in /home/akane",
                SftpPaths.parent(path) != "/home/akane")
            assertEquals("parent staging dir must be 0700 before file creation", 0, parentMode and 0x3f)
            if (writtenMode >= 0) {
                assertEquals("staged file must be 0600 before payload write", 0, writtenMode and 0x3f)
            }
        }
        val updated = remote.files.getValue("/home/akane/secret")
        assertArrayEquals("new-secret".encodeToByteArray(), updated.content)
        assertEquals(0x180, updated.mode)
        assertEquals(setOf("/", "/home", "/home/akane", "/home/akane/secret"), remote.files.keys)
    }

    @Test
    fun `an upload doesn't replace a directory`() = runTest {
        remote.dir("/home/akane/a")
        assertFails { open().upload(ByteArrayInputStream(content(20)), "a") }
        assertTrue(remote.files.getValue("/home/akane/a").isDirectory)
    }

    @Test
    fun `an upload the server rejects at the end has failed`() = runTest {
        remote.closeError = IOException("Disk full")

        assertFails { open().upload(ByteArrayInputStream(content(10)), "new") }
    }

    @Test
    fun `a directory can't be downloaded`() = runTest {
        assertFails { open().download("/home/akane", ByteArrayOutputStream()) }
    }

    // Changes

    @Test
    fun `mkdir and rename work relative to the home directory`() = runTest {
        val session = open()

        session.mkdir("a dir/")
        session.rename("a dir", "/home/b")

        assertTrue(remote.files.getValue("/home/b").isDirectory)
        assertFalse("/home/akane/a dir" in remote.files)
    }

    @Test
    fun `rename doesn't replace anything`() = runTest {
        remote.file("/home/akane/a", content(1))
        remote.file("/home/akane/b", content(2))

        assertFails { open().rename("a", "b") }

        assertEquals(2, remote.files.getValue("/home/akane/b").content.size)
    }

    @Test
    fun `rename changes the case of a name on a server that ignores it`() = runTest {
        remote.ignoresCase = true
        remote.file("/home/akane/report.TXT", content(1))

        open().rename("report.TXT", "report.txt")

        assertEquals(setOf("/", "/home", "/home/akane", "/home/akane/report.txt"), remote.files.keys)
    }

    @Test
    fun `rename doesn't replace a file whose name differs only in case`() = runTest {
        remote.file("/home/akane/report.TXT", content(1))
        remote.file("/home/akane/report.txt", content(1))

        assertFails { open().rename("report.TXT", "report.txt") }

        assertEquals(5, remote.files.size)
    }

    @Test
    fun `a recursive delete removes symlinks but not what they point to`() = runTest {
        remote.dir("/data")
        remote.file("/data/precious")
        remote.dir("/home/akane/project")
        remote.dir("/home/akane/project/src")
        remote.file("/home/akane/project/src/main.kt")
        remote.file("/home/akane/project/.hidden")
        remote.link("/home/akane/project/data", "/data")
        remote.link("/home/akane/project/broken", "/nowhere")

        open().delete("/home/akane/project", recursive = true)

        assertEquals(setOf("/", "/home", "/home/akane", "/data", "/data/precious"), remote.files.keys)
    }

    @Test
    fun `deleting a symlink to a directory only removes the link`() = runTest {
        remote.dir("/data")
        remote.file("/data/precious")
        remote.link("/home/akane/data", "/data")

        // The slash would make the server follow it.
        open().delete("/home/akane/data/", recursive = true)

        assertFalse("/home/akane/data" in remote.files)
        assertTrue("/data/precious" in remote.files)
    }

    @Test
    fun `a directory that turns into a symlink during the delete is not followed`() = runTest {
        remote.dir("/data")
        remote.file("/data/precious")
        remote.dir("/home/akane/project")
        remote.dir("/home/akane/project/sub")
        remote.onListed = { path ->
            if (path == "/home/akane/project") {
                remote.files.remove("/home/akane/project/sub")
                remote.link("/home/akane/project/sub", "/data")
            }
        }

        open().delete("project", recursive = true)

        assertTrue("/data/precious" in remote.files)
        assertFalse("/home/akane/project" in remote.files)
    }

    @Test
    fun `only empty directories are deleted without recursion`() = runTest {
        remote.dir("/home/akane/empty")
        remote.dir("/home/akane/full")
        remote.file("/home/akane/full/a")
        val session = open()

        session.delete("empty")
        assertFails { session.delete("full") }

        assertFalse("/home/akane/empty" in remote.files)
        assertTrue("/home/akane/full/a" in remote.files)
    }

    @Test
    fun `the home directory and those above it are not deleted`() = runTest {
        remote.file("/home/akane/a")
        val session = open()

        for (path in listOf("", " ", ".", "/", "/home", "/home/akane/", "..", "x/..")) {
            assertFails { session.delete(path, recursive = true) }
        }

        assertTrue("/home/akane/a" in remote.files)
    }

    @Test
    fun `the home directory and its ancestors are not deleted through an intermediate symlink`() = runTest {
        remote.file("/home/akane/a")
        remote.link("/home/akane/parent", "/home")
        remote.link("/home/akane/root", "/")
        remote.link("/home/akane/to-home", "/home/akane")
        val session = open()

        assertFails { session.delete("/home/akane/parent/akane", recursive = true) }
        assertFails { session.delete("/home/akane/root/home", recursive = true) }
        assertFails { session.delete("/home/akane/root/home/akane", recursive = true) }
        assertTrue("/home/akane/a" in remote.files)

        // Deleting a symlink itself that points to home or root removes only the symlink.
        session.delete("/home/akane/to-home", recursive = true)
        session.delete("/home/akane/root", recursive = true)
        assertFalse("/home/akane/to-home" in remote.files)
        assertFalse("/home/akane/root" in remote.files)
        assertTrue("/home/akane/a" in remote.files)
    }

    @Test
    fun `recursive delete stops with IOException instead of overflowing stack on endless nesting`() = runTest {
        val dirAttrs = SftpAttributes(
            isDirectory = true,
            isSymlink = false,
            sizeBytes = 0,
            modifiedEpochSec = 0,
            permissionsString = "drwxr-xr-x",
        )
        val endless = object : SftpChannelApi {
            override fun pwd() = "/home/akane"
            override fun list(path: String) = listOf(SftpItem("sub", dirAttrs))
            override fun stat(path: String) = dirAttrs
            override fun lstat(path: String) = dirAttrs
            override fun realpath(path: String) = path
            override fun openRead(path: String) = error("unused")
            override fun openWrite(path: String) = error("unused")
            override fun mkdir(path: String) = error("unused")
            override fun rename(oldPath: String, newPath: String) = error("unused")
            override fun chmod(path: String, mode: Int) = error("unused")
            override fun chown(path: String, uid: Int, gid: Int) = error("unused")
            override fun rm(path: String) = error("unused")
            override fun rmdir(path: String) = error("unused")
            override fun close() = Unit
        }
        val session = SftpRepository(FakeConnector(lease), UnconfinedTestDispatcher(testScheduler)) { _, _ -> endless }
            .open(host("web"), FakeLookup(), FakeInteraction())

        assertFails { session.delete("/tmp/loop", recursive = true) }
    }

    // Preview

    @Test
    fun `a preview stops at half a megabyte`() = runTest {
        remote.file("/home/akane/log", ByteArray(5_000_000) { 'x'.code.toByte() })

        val text = open().readTextPreview("log")

        assertEquals(512 * 1024, text.length)
        assertTrue("read ${remote.bytesRead}", remote.bytesRead <= 512 * 1024)
        assertEquals(0, remote.openStreams)
    }

    @Test
    fun `a preview doesn't end in half a character`() = runTest {
        remote.file("/home/akane/text", "aé日😀".encodeToByteArray()) // 1 + 2 + 3 + 4 bytes
        val session = open()

        val expected = listOf("", "a", "a", "aé", "aé", "aé", "aé日", "aé日", "aé日", "aé日", "aé日😀", "aé日😀")
        assertEquals(expected, expected.indices.map { session.readTextPreview("text", maxBytes = it) })
    }

    private suspend fun TestScope.open(): SftpSession =
        SftpRepository(FakeConnector(lease), UnconfinedTestDispatcher(testScheduler)) { _, _ -> remote }
            .open(host("web"), FakeLookup(), FakeInteraction())

    private suspend fun assertFails(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
            return
        }
        fail("Expected an IOException")
    }

    private fun content(size: Int) = ByteArray(size) { (it * 31).toByte() }

    private class FakeConnector(private val lease: SshSessionLease) : SshConnector {
        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease = lease

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult = error("Not used by SFTP")
    }

    private class Node(
        val isDirectory: Boolean = false,
        val linkTarget: String? = null,
        var content: ByteArray = ByteArray(0),
        val size: Long? = null,
        val modified: Long = 0,
        var mode: Int = 0x1a4,
        var uid: Int = 1000,
    ) {
        fun attributes() = SftpAttributes(
            isDirectory = isDirectory,
            isSymlink = linkTarget != null,
            sizeBytes = size ?: content.size.toLong(),
            modifiedEpochSec = modified,
            permissionsString = "",
            mode = mode,
            uid = uid,
            gid = 100,
        )
    }

    /** A file tree by absolute path. Like a server, it follows links except in [lstat], [rm] and [rename]. */
    private class FakeSftp : SftpChannelApi {
        val files = sortedMapOf(
            "/" to Node(isDirectory = true),
            "/home" to Node(isDirectory = true),
            "/home/akane" to Node(isDirectory = true),
        )
        val extraItems = mutableListOf<String>()
        var onListed: (String) -> Unit = {}
        var statError: IOException? = null
        var closeError: IOException? = null
        var closeErrorFor: (String) -> Boolean = { true }
        var canRename: (from: String, to: String) -> Boolean = { _, _ -> true }
        var canCreate: (String) -> Boolean = { true }
        var canChmod: (String) -> Boolean = { true }
        var ignoreChmod = false
        var ignoresCase = false
        var onWriteCommit: (path: String, size: Int) -> Unit = { _, _ -> }
        var closeCount = 0
        var openStreams = 0
        var bytesRead = 0L
        var listCalls = 0
        var statCalls = 0
        var lstatCalls = 0

        fun dir(path: String, modified: Long = 0) {
            files[path] = Node(isDirectory = true, modified = modified)
        }

        fun file(
            path: String,
            content: ByteArray = ByteArray(0),
            size: Long? = null,
            modified: Long = 0,
            mode: Int = 0x1a4,
            uid: Int = 1000,
        ) {
            files[path] = Node(content = content, size = size, modified = modified, mode = mode, uid = uid)
        }

        fun link(path: String, target: String) {
            files[path] = Node(linkTarget = target)
        }

        override fun pwd() = "/home/akane"

        override fun list(path: String): List<SftpItem> {
            listCalls++
            val dir = resolvePath(path, followLast = true)
            if (!node(dir).isDirectory) throw IOException("$path is not a directory")
            val children = files.filterKeys { it != "/" && it.substringBeforeLast('/').ifEmpty { "/" } == dir }
            val items = listOf(".", "..").map { SftpItem(it, Node(isDirectory = true).attributes()) } +
                children.map { (child, node) -> SftpItem(child.substringAfterLast('/'), node.attributes()) } +
                extraItems.map { SftpItem(it, Node().attributes()) }
            onListed(path)
            return items
        }

        override fun stat(path: String): SftpAttributes {
            statCalls++
            statError?.let { throw it }
            return node(resolvePath(path, followLast = true)).attributes()
        }

        override fun lstat(path: String): SftpAttributes {
            lstatCalls++
            return node(resolvePath(path, followLast = false)).attributes()
        }

        override fun openRead(path: String): InputStream {
            val from = ByteArrayInputStream(node(resolvePath(path, followLast = true)).content)
            openStreams++
            return object : InputStream() {
                override fun read(): Int = error("Too slow")

                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    from.read(b, off, len).also { if (it > 0) bytesRead += it }

                override fun close() {
                    openStreams--
                }
            }
        }

        override fun openWrite(path: String): OutputStream {
            val target = resolvePath(path, followLast = true)
            if (target !in files && !canCreate(target)) throw IOException("$path: Permission denied")
            val node = files.getOrPut(target) { Node() }.also { it.content = ByteArray(0) }
            openStreams++
            return object : ByteArrayOutputStream() {
                override fun close() {
                    openStreams--
                    closeError?.takeIf { closeErrorFor(target) }?.let { throw it }
                    val written = toByteArray()
                    onWriteCommit(target, written.size)
                    node.content = written
                }
            }
        }

        override fun mkdir(path: String) = dir(resolvePath(path, followLast = false))

        override fun realpath(path: String) = resolvePath(path, followLast = true)

        override fun chmod(path: String, mode: Int) {
            if (!canChmod(path)) throw IOException("$path: Permission denied")
            val target = node(resolvePath(path, followLast = true))
            if (!ignoreChmod) target.mode = mode
        }

        override fun chown(path: String, uid: Int, gid: Int) {
            node(resolvePath(path, followLast = true)).uid = uid
        }

        override fun rename(oldPath: String, newPath: String) {
            val from = resolvePath(oldPath, followLast = false)
            val to = if (ignoresCase) newPath else resolvePath(newPath, followLast = false)
            if (!canRename(oldPath, newPath)) throw IOException("$newPath: Failure")
            files[to] = node(from)
            files.remove(from)
        }

        override fun rm(path: String) {
            val target = resolvePath(path, followLast = false)
            if (node(target).isDirectory) throw IOException("$path is a directory")
            files.remove(target)
        }

        override fun rmdir(path: String) {
            val target = resolvePath(path, followLast = false)
            if (!node(target).isDirectory) throw IOException("$path is not a directory")
            if (files.keys.any { it.startsWith("$target/") }) throw IOException("$path is not empty")
            files.remove(target)
        }

        override fun close() {
            closeCount++
        }

        private fun node(path: String): Node = files[path] ?: throw FileNotFoundException(path)

        private fun resolvePath(path: String, followLast: Boolean): String {
            var remaining = SftpPaths.normalize(path).split('/').filter { it.isNotEmpty() }.toMutableList()
            var current = "/"
            var hops = 0
            while (remaining.isNotEmpty()) {
                val part = remaining.removeAt(0)
                val next = if (current == "/") "/$part" else "$current/$part"
                val isLast = remaining.isEmpty()
                val linkTarget = files[next]?.linkTarget
                if (linkTarget != null && (!isLast || followLast)) {
                    if (++hops > 40) throw IOException("Too many levels of symbolic links")
                    val resolvedTarget = if (linkTarget.startsWith('/')) {
                        SftpPaths.normalize(linkTarget)
                    } else {
                        SftpPaths.join(current, linkTarget)
                    }
                    val targetParts = resolvedTarget.split('/').filter { it.isNotEmpty() }
                    remaining = (targetParts + remaining).toMutableList()
                    current = "/"
                } else {
                    current = next
                }
            }
            if (ignoresCase) return files.keys.find { it.equals(current, ignoreCase = true) } ?: current
            return current
        }
    }
}
