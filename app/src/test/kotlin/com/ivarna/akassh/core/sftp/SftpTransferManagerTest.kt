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
import com.ivarna.akassh.core.utils.FakePrefsContext
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.ui.screens.SftpBrowser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class SftpTransferManagerTest {

    @Test
    fun `download completes, tracks active transfer count, reports progress, and emits completion event`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val payload = "hello sftp download".toByteArray()
            val activeTransfers = AtomicInteger(0)
            val activeDuringRead = AtomicInteger(-1)
            val clock = AtomicLong(1_000L)
            val channel = FakeSftpChannel(
                files = mutableMapOf("report.txt" to payload),
                onRead = { activeDuringRead.set(activeTransfers.get()) },
            )
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { clock.addAndGet(200L) },
            )
            val events = mutableListOf<SftpTransferEvent>()
            val collector = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                manager.events.collect { events += it }
            }
            val observedStates = mutableListOf<SftpTransferState?>()
            val stateCollector = launch(dispatcher) { manager.transferState.collect { observedStates += it } }
            val output = ByteArrayOutputStream()
            var targetDeleted = false

            val started = manager.downloadToStream(
                hostId = "web",
                hostTitle = "web",
                remotePath = "/remote/report.txt",
                openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                openOutput = { output },
                deleteTarget = { targetDeleted = true },
            )
            assertTrue(started)
            advanceUntilIdle()

            assertArrayEquals(payload, output.toByteArray())
            assertFalse(targetDeleted)
            assertEquals(1, activeDuringRead.get())
            assertEquals(0, activeTransfers.get())
            assertNull(manager.transferState.value)
            assertTrue(observedStates.any { it != null && !it.isUpload && it.name == "report.txt" })
            assertEquals(
                listOf(
                    SftpTransferEvent.Completed(
                        hostId = "web",
                        isUpload = false,
                        uploadDir = null,
                        message = "Downloaded report.txt",
                    ),
                ),
                events,
            )
            assertTrue(channel.closed.get())
            collector.cancel()
            stateCollector.cancel()
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `upload completes with multiple deduplicated files and emits completion event`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val channel = FakeSftpChannel()
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val events = mutableListOf<SftpTransferEvent>()
            val collector = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                manager.events.collect { events += it }
            }

            val started = manager.uploadSources(
                hostId = "web",
                hostTitle = "web",
                dir = "/remote",
                openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                resolveSources = {
                    listOf(
                        SftpUploadSource(null, "note.txt", 3L),
                        SftpUploadSource(null, "note.txt", 4L),
                    )
                },
                openInput = { source ->
                    if (source.name == "note.txt") ByteArrayInputStream("one".toByteArray())
                    else ByteArrayInputStream("two!".toByteArray())
                },
            )
            assertTrue(started)
            advanceUntilIdle()

            assertEquals("one", channel.files["note.txt"]?.decodeToString())
            assertEquals("two!", channel.files["note (1).txt"]?.decodeToString())
            assertEquals(0, activeTransfers.get())
            assertNull(manager.transferState.value)
            assertEquals(
                listOf(
                    SftpTransferEvent.Completed(
                        hostId = "web",
                        isUpload = true,
                        uploadDir = "/remote",
                        message = "Uploaded 2 files",
                    ),
                ),
                events,
            )
            collector.cancel()
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `active transfer survives UI detach, browser close, and reattach`() = runBlocking {
        val runtimeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val uiScope1 = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val uiScope2 = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val readStarted = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val payload = "survives navigation and rotation".toByteArray()
            val channel = FakeSftpChannel(
                files = mutableMapOf("archive.tar" to payload),
                customReadStream = { pausedReadStream(payload, readStarted, releaseRead) },
            )
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = Dispatchers.IO,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val profile = host("web")
            val openSession: suspend () -> SftpSession = {
                openFakeSession(Dispatchers.IO, runtimeScope, channel)
            }
            val browser1 = SftpBrowser(
                context = FakePrefsContext(),
                host = profile,
                openSession = openSession,
                scope = uiScope1,
                initialPath = "/remote",
                transferManager = manager,
            )
            val output = ByteArrayOutputStream()

            manager.downloadToStream(
                hostId = profile.id,
                hostTitle = profile.displayTitle,
                remotePath = "/remote/archive.tar",
                openSession = openSession,
                openOutput = { output },
            )
            assertTrue("Download did not enter active read I/O", readStarted.await(5, TimeUnit.SECONDS))

            // Active transfer is in flight during actual download I/O and counted.
            assertEquals(1, activeTransfers.get())
            assertEquals("archive.tar", browser1.transferState.value?.name)

            // Simulate navigating away from SftpScreen or an unhandled config change recreating Activity.
            browser1.close()
            uiScope1.cancel()

            // Transfer MUST remain alive in process-scoped SftpTransferManager.
            assertEquals(1, activeTransfers.get())
            assertNotNull(manager.transferState.value)
            assertEquals("archive.tar", manager.transferState.value?.name)

            // Reattach a fresh SftpBrowser on a new UI scope and observe completion.
            val browser2 = SftpBrowser(
                context = FakePrefsContext(),
                host = profile,
                openSession = { openFakeSession(Dispatchers.IO, runtimeScope, channel) },
                scope = uiScope2,
                initialPath = "/remote",
                transferManager = manager,
            )
            assertEquals("archive.tar", browser2.transferState.value?.name)

            val completedEvent = uiScope2.async(start = CoroutineStart.UNDISPATCHED) {
                manager.events.first()
            }

            releaseRead.countDown()
            val event = withTimeout(5_000L) { completedEvent.await() }
            withTimeout(5_000L) { manager.transferState.first { it == null } }

            assertArrayEquals(payload, output.toByteArray())
            assertNull(browser2.transferState.value)
            assertEquals(0, activeTransfers.get())
            assertTrue(event is SftpTransferEvent.Completed)
        } finally {
            uiScope1.cancel()
            uiScope2.cancel()
            runtimeScope.cancel()
        }
    }

    @Test
    fun `cancelling active download closes session, deletes partial target, resets active count, and emits event`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
            try {
                val activeTransfers = AtomicInteger(0)
                var deletedPartial = false
                lateinit var manager: SftpTransferManager
                val channel = FakeSftpChannel(
                    files = mutableMapOf("movie.bin" to ByteArray(128 * 1024) { 0x42 }),
                    customReadStream = {
                        object : InputStream() {
                            private var chunks = 0
                            override fun read(): Int = -1
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                chunks++
                                if (chunks == 1) {
                                    b[off] = 1
                                    return 1
                                }
                                manager.cancelTransfer()
                                b[off] = 2
                                return 1
                            }
                        }
                    },
                )
                manager = SftpTransferManager(
                    scope = runtimeScope,
                    ioDispatcher = dispatcher,
                    beginTransfer = { activeTransfers.incrementAndGet() },
                    endTransfer = { activeTransfers.decrementAndGet() },
                    elapsedRealtimeMs = { 0L },
                )
                val events = mutableListOf<SftpTransferEvent>()
                val collector = launch(dispatcher) { manager.events.collect { events += it } }

                manager.downloadToStream(
                    hostId = "web",
                    hostTitle = "web",
                    remotePath = "/remote/movie.bin",
                    openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                    openOutput = { ByteArrayOutputStream() },
                    isTargetEmpty = { false },
                    deleteTarget = { deletedPartial = true },
                )
                advanceUntilIdle()

                assertTrue("Partial downloaded file must be deleted on cancel", deletedPartial)
                assertTrue("Transfer session channel must be closed on cancel", channel.closed.get())
                assertNull(manager.transferState.value)
                assertEquals(0, activeTransfers.get())
                assertEquals(
                    listOf(
                        SftpTransferEvent.Cancelled(
                            hostId = "web",
                            isUpload = false,
                            uploadDir = null,
                            message = "Download cancelled",
                        ),
                    ),
                    events,
                )
                collector.cancel()
            } finally {
                runtimeScope.cancel()
            }
        }

    @Test
    fun `cancelling active upload mid-stream closes session, resets active count, and emits event`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            lateinit var manager: SftpTransferManager
            val channel = FakeSftpChannel()
            manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val events = mutableListOf<SftpTransferEvent>()
            val collector = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                manager.events.collect { events += it }
            }

            manager.uploadSources(
                hostId = "web",
                hostTitle = "web",
                dir = "/remote",
                openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                resolveSources = { listOf(SftpUploadSource(null, "huge.bin", 200_000L)) },
                openInput = {
                    object : InputStream() {
                        private var reads = 0
                        override fun read(): Int = -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            reads++
                            if (reads == 1) {
                                assertEquals(1, activeTransfers.get())
                                b[off] = 7
                                return 1
                            }
                            manager.cancelTransfer()
                            b[off] = 8
                            return 1
                        }
                    }
                },
            )
            advanceUntilIdle()

            assertTrue(channel.closed.get())
            assertNull(manager.transferState.value)
            assertEquals(0, activeTransfers.get())
            assertEquals(
                listOf(
                    SftpTransferEvent.Cancelled(
                        hostId = "web",
                        isUpload = true,
                        uploadDir = "/remote",
                        message = "Upload cancelled. A new or replaced file may be incomplete on the server.",
                    ),
                ),
                events,
            )
            collector.cancel()
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `overwrite prompt does not hold activeSftpTransfers prior to confirmation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val activeDuringWrite = AtomicInteger(-1)
            val channel = FakeSftpChannel(
                files = mutableMapOf("config.yml" to "old".toByteArray()),
                onWrite = { activeDuringWrite.set(activeTransfers.get()) },
            )
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )

            manager.uploadSources(
                hostId = "web",
                hostTitle = "web",
                dir = "/remote",
                openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                resolveSources = { listOf(SftpUploadSource(null, "config.yml", 3L)) },
                openInput = { ByteArrayInputStream("new".toByteArray()) },
            )
            advanceUntilIdle()

            val prompt = manager.overwritePrompt.value
            assertNotNull(prompt)
            assertEquals(listOf("config.yml"), prompt!!.names)
            assertFalse(prompt.canSkip)
            assertEquals(0, activeTransfers.get())

            // Skip must be rejected when canSkip is false.
            assertFalse(manager.respondToOverwrite(replace = false))
            assertNotNull(manager.overwritePrompt.value)

            assertTrue(manager.respondToOverwrite(replace = true))
            advanceUntilIdle()

            assertNull(manager.overwritePrompt.value)
            assertNull(manager.transferState.value)
            assertEquals(1, activeDuringWrite.get())
            assertEquals(0, activeTransfers.get())
            assertEquals("new", channel.files["config.yml"]?.decodeToString())
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `cancelPendingOverwrite cancels waiting prompt on vault lock or cover without affecting active IO`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val begins = AtomicInteger(0)
            val ends = AtomicInteger(0)
            val channel = FakeSftpChannel(files = mutableMapOf("secret.env" to "old".toByteArray()))
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { begins.incrementAndGet() },
                endTransfer = { ends.incrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )

            // 1. Upload paused at overwrite prompt: vault lock/cover must cancel it without touching active count.
            manager.uploadSources(
                hostId = "web",
                hostTitle = "web",
                dir = "/remote",
                openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                resolveSources = { listOf(SftpUploadSource(null, "secret.env", 3L)) },
                openInput = { ByteArrayInputStream("new".toByteArray()) },
            )
            advanceUntilIdle()

            assertNotNull(manager.overwritePrompt.value)
            assertEquals(0, begins.get())

            assertTrue(manager.cancelPendingOverwrite())
            advanceUntilIdle()

            assertNull(manager.overwritePrompt.value)
            assertNull(manager.transferState.value)
            assertEquals(0, begins.get())
            assertEquals(0, ends.get())
            assertEquals("old", channel.files["secret.env"]?.decodeToString())

            // 2. Active download running with no overwrite prompt: vault cover must NOT cancel it.
            val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            try {
                val ioBegins = AtomicInteger(0)
                val ioEnds = AtomicInteger(0)
                val readStarted = CountDownLatch(1)
                val releaseRead = CountDownLatch(1)
                val downloadPayload = "ok".toByteArray()
                val downloadChannel = FakeSftpChannel(
                    files = mutableMapOf("backup.bin" to downloadPayload),
                    customReadStream = { pausedReadStream(downloadPayload, readStarted, releaseRead) },
                )
                val ioManager = SftpTransferManager(
                    scope = ioScope,
                    ioDispatcher = Dispatchers.IO,
                    beginTransfer = { ioBegins.incrementAndGet() },
                    endTransfer = { ioEnds.incrementAndGet() },
                    elapsedRealtimeMs = { 0L },
                )
                val out = ByteArrayOutputStream()
                ioManager.downloadToStream(
                    hostId = "web",
                    hostTitle = "web",
                    remotePath = "/remote/backup.bin",
                    openSession = { openFakeSession(Dispatchers.IO, ioScope, downloadChannel) },
                    openOutput = { out },
                )
                assertTrue("Download did not enter active read I/O", readStarted.await(5, TimeUnit.SECONDS))

                assertEquals(1, ioBegins.get())
                assertEquals(0, ioEnds.get())
                assertFalse("Active I/O transfer must survive vault cover", ioManager.cancelPendingOverwrite())
                assertNotNull(ioManager.transferState.value)

                releaseRead.countDown()
                runBlocking { withTimeout(5_000L) { ioManager.transferState.first { it == null } } }

                assertEquals("ok", out.toByteArray().decodeToString())
                assertEquals(1, ioBegins.get())
                assertEquals(1, ioEnds.get())
                assertNull(ioManager.transferState.value)
            } finally {
                ioScope.cancel()
            }
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `overwrite prompt is rejected immediately if vault locked before directory list completed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val begins = AtomicInteger(0)
            val ends = AtomicInteger(0)
            val overwriteAllowed = AtomicBoolean(true)
            val listGate = CompletableDeferred<Unit>()
            val channel = FakeSftpChannel(files = mutableMapOf("clash.txt" to "old".toByteArray()))
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { begins.incrementAndGet() },
                endTransfer = { ends.incrementAndGet() },
                isTransferAllowed = { overwriteAllowed.get() },
                elapsedRealtimeMs = { 0L },
            )

            manager.uploadSources(
                hostId = "web",
                hostTitle = "web",
                dir = "/remote",
                openSession = {
                    listGate.await()
                    openFakeSession(dispatcher, runtimeScope, channel)
                },
                resolveSources = { listOf(SftpUploadSource(null, "clash.txt", 3L)) },
                openInput = { ByteArrayInputStream("new".toByteArray()) },
            )
            advanceUntilIdle()

            // Vault locks while session is opening / listing.
            overwriteAllowed.set(false)
            listGate.complete(Unit)
            advanceUntilIdle()

            assertNull(manager.overwritePrompt.value)
            assertNull(manager.transferState.value)
            assertEquals(0, begins.get())
            assertEquals(0, ends.get())
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `cancelAll aborts active transfer for AppExit and resets active count`() = runBlocking {
        val runtimeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val readStarted = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val payload = "select 1".toByteArray()
            val channel = FakeSftpChannel(
                files = mutableMapOf("dump.sql" to payload),
                customReadStream = { pausedReadStream(payload, readStarted, releaseRead, firstChunkSize = 1) },
            )
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = Dispatchers.IO,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )

            manager.downloadToStream(
                hostId = "web",
                hostTitle = "web",
                remotePath = "/remote/dump.sql",
                openSession = { openFakeSession(Dispatchers.IO, runtimeScope, channel) },
                openOutput = { ByteArrayOutputStream() },
            )
            assertTrue("Download did not enter active read I/O", readStarted.await(5, TimeUnit.SECONDS))
            assertEquals(1, activeTransfers.get())

            manager.cancelAll()
            releaseRead.countDown()
            withTimeout(5_000L) { manager.transferState.first { it == null } }

            assertNull(manager.transferState.value)
            assertEquals(0, activeTransfers.get())
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun `error during download or upload cleans up state, resets active count, preserves untouched target, and allows next transfer`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
            try {
                val activeTransfers = AtomicInteger(0)
                val manager = SftpTransferManager(
                    scope = runtimeScope,
                    ioDispatcher = dispatcher,
                    beginTransfer = { activeTransfers.incrementAndGet() },
                    endTransfer = { activeTransfers.decrementAndGet() },
                    elapsedRealtimeMs = { 0L },
                )
                val events = mutableListOf<SftpTransferEvent>()
                val collector = launch(dispatcher) { manager.events.collect { events += it } }

                // 1. Download fails before opening output stream on a non-empty pre-existing target -> must NOT delete target.
                var deletedUntouched = false
                manager.downloadToStream(
                    hostId = "web",
                    hostTitle = "web",
                    remotePath = "/remote/missing.txt",
                    openSession = { throw IOException("Connection refused") },
                    openOutput = { ByteArrayOutputStream() },
                    isTargetEmpty = { false },
                    deleteTarget = { deletedUntouched = true },
                )
                advanceUntilIdle()

                assertFalse("Pre-existing non-empty file must not be deleted if never written", deletedUntouched)
                assertNull(manager.transferState.value)
                assertEquals(0, activeTransfers.get())
                assertEquals(
                    SftpTransferEvent.Failed("web", isUpload = false, uploadDir = null, message = "Connection refused"),
                    events.last(),
                )

                // 2. Upload fails when source InputStream cannot be opened -> cleans up and emits Failed.
                val channel = FakeSftpChannel()
                manager.uploadSources(
                    hostId = "web",
                    hostTitle = "web",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                    resolveSources = { listOf(SftpUploadSource(null, "broken.bin", 10L)) },
                    openInput = { null },
                )
                advanceUntilIdle()

                assertNull(manager.transferState.value)
                assertEquals(0, activeTransfers.get())
                assertTrue(events.last() is SftpTransferEvent.Failed)
                assertEquals("Couldn't read broken.bin", events.last().message)

                // 3. Manager remains healthy for subsequent transfers.
                val nextChannel = FakeSftpChannel()
                val nextStarted = manager.uploadSources(
                    hostId = "web",
                    hostTitle = "web",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, nextChannel) },
                    resolveSources = { listOf(SftpUploadSource(null, "ok.txt", 2L)) },
                    openInput = { ByteArrayInputStream("ok".toByteArray()) },
                )
                assertTrue(nextStarted)
                advanceUntilIdle()

                assertEquals("ok", nextChannel.files["ok.txt"]?.decodeToString())
                assertEquals(0, activeTransfers.get())
                assertNull(manager.transferState.value)
                collector.cancel()
            } finally {
                runtimeScope.cancel()
            }
        }

    @Test
    fun `starting a second transfer while one is active is rejected without disrupting active transfer`() = runBlocking {
        val runtimeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val readStarted = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val payload = "1234".toByteArray()
            val channel = FakeSftpChannel(
                files = mutableMapOf("first.bin" to payload),
                customReadStream = { pausedReadStream(payload, readStarted, releaseRead) },
            )
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = Dispatchers.IO,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val rejectedEvent = async(start = CoroutineStart.UNDISPATCHED) {
                manager.events.first()
            }
            val out = ByteArrayOutputStream()

            assertTrue(
                manager.downloadToStream(
                    hostId = "web",
                    hostTitle = "web",
                    remotePath = "/remote/first.bin",
                    openSession = { openFakeSession(Dispatchers.IO, runtimeScope, channel) },
                    openOutput = { out },
                ),
            )
            assertTrue("Download did not enter active read I/O", readStarted.await(5, TimeUnit.SECONDS))

            val secondStarted = manager.uploadSources(
                hostId = "db",
                hostTitle = "db",
                dir = "/tmp",
                openSession = { error("Should not open session for rejected transfer") },
                resolveSources = { listOf(SftpUploadSource(null, "second.bin", 1L)) },
                openInput = { ByteArrayInputStream(byteArrayOf(1)) },
            )
            assertFalse(secondStarted)
            val event = withTimeout(5_000L) { rejectedEvent.await() }

            assertEquals("first.bin", manager.transferState.value?.name)
            assertEquals(1, activeTransfers.get())
            assertEquals(SftpTransferEvent.Rejected("db", "Wait for the current transfer to finish"), event)

            releaseRead.countDown()
            withTimeout(5_000L) { manager.transferState.first { it == null } }

            assertEquals("1234", out.toByteArray().decodeToString())
            assertEquals(0, activeTransfers.get())
            assertNull(manager.transferState.value)
        } finally {
            runtimeScope.cancel()
        }
    }

    private fun pausedReadStream(
        payload: ByteArray,
        readStarted: CountDownLatch,
        releaseRead: CountDownLatch,
        firstChunkSize: Int = payload.size,
    ): InputStream = object : InputStream() {
        private var offset = 0
        override fun read(): Int = -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset == 0) {
                readStarted.countDown()
                assertTrue("Timed out waiting to release paused read", releaseRead.await(5, TimeUnit.SECONDS))
            }
            if (offset >= payload.size) return -1
            val limit = if (offset == 0) minOf(len, firstChunkSize, payload.size) else minOf(len, payload.size - offset)
            System.arraycopy(payload, offset, b, off, limit)
            offset += limit
            return limit
        }
    }

    @Test
    fun download_suspendedInOpenSession_doesNotIncrementActiveTransfers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val activeDuringRead = AtomicInteger(-1)
            val openSessionGate = CompletableDeferred<Unit>()
            val payload = "downloaded after ssh auth".toByteArray()
            val channel = FakeSftpChannel(
                files = mutableMapOf("secret.txt" to payload),
                onRead = { activeDuringRead.set(activeTransfers.get()) },
            )
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val output = ByteArrayOutputStream()

            assertTrue(
                manager.downloadToStream(
                    hostId = "web",
                    hostTitle = "web",
                    remotePath = "/remote/secret.txt",
                    openSession = {
                        openSessionGate.await()
                        openFakeSession(dispatcher, runtimeScope, channel)
                    },
                    openOutput = { output },
                ),
            )
            advanceUntilIdle()

            // While openSession is suspended (e.g. awaiting interactive SSH auth/TOFU prompt),
            // activeTransfers MUST remain 0 so VaultAutoLock is not blocked indefinitely (CONC-005).
            assertEquals(
                "activeTransfers must stay 0 while openSession is suspended",
                0,
                activeTransfers.get(),
            )
            assertNotNull(manager.transferState.value)

            openSessionGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("activeTransfers must be 1 during actual download I/O", 1, activeDuringRead.get())
            assertEquals(0, activeTransfers.get())
            assertArrayEquals(payload, output.toByteArray())
            assertNull(manager.transferState.value)
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun startTransfer_rejectedWhenLockedOrGraceExpired() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            var openSessionCalled = false
            var deleteTargetCalled = false
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                isTransferAllowed = { false },
                elapsedRealtimeMs = { 0L },
            )
            val events = mutableListOf<SftpTransferEvent>()
            val collector = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                manager.events.collect { events += it }
            }

            val downloadStarted = manager.downloadToStream(
                hostId = "web",
                hostTitle = "web",
                remotePath = "/remote/secret.txt",
                openSession = {
                    openSessionCalled = true
                    openFakeSession(dispatcher, runtimeScope, FakeSftpChannel())
                },
                openOutput = { ByteArrayOutputStream() },
                isTargetEmpty = { true },
                deleteTarget = { deleteTargetCalled = true },
            )
            advanceUntilIdle()

            assertFalse("Download must be rejected when vault access is denied", downloadStarted)
            assertFalse("openSession must not be called when transfer is rejected", openSessionCalled)
            assertFalse("Empty SAF target must not be deleted when transfer never started", deleteTargetCalled)
            assertEquals(0, activeTransfers.get())
            assertNull(manager.transferState.value)

            val uploadStarted = manager.uploadSources(
                hostId = "web",
                hostTitle = "web",
                dir = "/remote",
                openSession = {
                    openSessionCalled = true
                    openFakeSession(dispatcher, runtimeScope, FakeSftpChannel())
                },
                resolveSources = { listOf(SftpUploadSource(null, "new.txt", 3L)) },
                openInput = { ByteArrayInputStream("abc".toByteArray()) },
            )
            advanceUntilIdle()

            assertFalse("Upload must be rejected when vault access is denied", uploadStarted)
            assertFalse("openSession must not be called for rejected upload", openSessionCalled)
            assertEquals(0, activeTransfers.get())
            assertNull(manager.transferState.value)
            assertEquals(
                listOf(
                    SftpTransferEvent.Rejected("web", "Unlock the vault to transfer files"),
                    SftpTransferEvent.Rejected("web", "Unlock the vault to transfer files"),
                ),
                events,
            )
            collector.cancel()
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun staleCancel_doesNotCloseNextTransfersSession() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val channel1 = FakeSftpChannel(files = mutableMapOf("first.txt" to "old1".toByteArray()))
            val channel2 = FakeSftpChannel(files = mutableMapOf("second.txt" to "old2".toByteArray()))
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )
            var transfer2Started = false
            var sawFirstTransfer = false
            val starter = launch(dispatcher) {
                manager.transferState.collect { state ->
                    if (state != null) {
                        sawFirstTransfer = true
                    } else if (sawFirstTransfer && !transfer2Started) {
                        transfer2Started = true
                        // Start Transfer #2 as soon as Transfer #1's job completion clears _transferState,
                        // right inside the window before cancelInternal() closes its session.
                        manager.uploadSources(
                            hostId = "web",
                            hostTitle = "web",
                            dir = "/remote",
                            openSession = { openFakeSession(dispatcher, runtimeScope, channel2) },
                            resolveSources = { listOf(SftpUploadSource(null, "second.txt", 4L)) },
                            openInput = { ByteArrayInputStream("new2".toByteArray()) },
                        )
                    }
                }
            }

            assertTrue(
                manager.uploadSources(
                    hostId = "web",
                    hostTitle = "web",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, channel1) },
                    resolveSources = { listOf(SftpUploadSource(null, "first.txt", 4L)) },
                    openInput = { ByteArrayInputStream("new1".toByteArray()) },
                ),
            )
            assertNotNull("Transfer #1 should pause at overwrite prompt", manager.overwritePrompt.value)

            // Cancelling Transfer #1 must snapshot Transfer #1's session under lock and never close Transfer #2's session.
            manager.cancelTransfer()
            advanceUntilIdle()

            assertTrue("Transfer #2 should have started when Transfer #1 cleared state", transfer2Started)
            assertTrue("Transfer #1's channel must be closed", channel1.closed.get())
            assertFalse("Stale cancel of Transfer #1 must NOT close Transfer #2's active session", channel2.closed.get())
            assertNotNull("Transfer #2 should remain waiting on its own overwrite prompt", manager.overwritePrompt.value)

            assertTrue(manager.respondToOverwrite(replace = true))
            advanceUntilIdle()
            assertEquals("new2", channel2.files["second.txt"]?.decodeToString())
            assertNull(manager.transferState.value)
            starter.cancel()
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun cancelAfterWorkCompletes_doesNotEmitContradictoryCancelledEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val channel = FakeSftpChannel()
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )
            val events = mutableListOf<SftpTransferEvent>()
            val collector = launch(Dispatchers.Unconfined) {
                manager.events.collect { event ->
                    events += event
                    if (event is SftpTransferEvent.Completed) {
                        assertNull("transferState must be cleared before Completed is emitted", manager.transferState.value)
                        // A cancel racing right as Completed is emitted must see cleared state and no-op.
                        manager.cancelTransfer()
                    }
                }
            }

            assertTrue(
                manager.uploadSources(
                    hostId = "web",
                    hostTitle = "web",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                    resolveSources = { listOf(SftpUploadSource(null, "done.txt", 2L)) },
                    openInput = { ByteArrayInputStream("ok".toByteArray()) },
                ),
            )
            advanceUntilIdle()

            assertEquals(
                listOf(
                    SftpTransferEvent.Completed(
                        hostId = "web",
                        isUpload = true,
                        uploadDir = "/remote",
                        message = "Uploaded done.txt",
                    ),
                ),
                events,
            )
            collector.cancel()
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun uploadSingleFileIntoSymlinkHeavyDir_usesLstatWithoutListingOrStattingSymlinks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val symlinks = (1..500).map { "link-%03d".format(it) }.toSet()
            val channel = FakeSftpChannel(symlinks = symlinks)
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )

            assertTrue(
                manager.uploadSources(
                    hostId = "web",
                    hostTitle = "web",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                    resolveSources = { listOf(SftpUploadSource(null, "single.txt", 4L)) },
                    openInput = { ByteArrayInputStream("data".toByteArray()) },
                ),
            )
            advanceUntilIdle()

            assertEquals("data", channel.files["single.txt"]?.decodeToString())
            assertEquals("Single-file upload must not list the directory", 0, channel.listCalls.get())
            assertEquals("Single-file upload must check candidate existence via lstat once", 1, channel.lstatCalls.get())
            assertTrue(
                "Single-file upload must not stat unrelated symlinks (statCalls=${channel.statCalls.get()})",
                channel.statCalls.get() <= 1,
            )
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun uploadLargeBatchIntoSymlinkHeavyDir_usesSingleRawListWithoutStattingSymlinks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val symlinks = (1..500).map { "link-%03d".format(it) }.toSet()
            val channel = FakeSftpChannel(symlinks = symlinks)
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )
            val batch = (1..35).map { SftpUploadSource(null, "file-%02d.txt".format(it), 2L) }

            assertTrue(
                manager.uploadSources(
                    hostId = "web",
                    hostTitle = "web",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, channel) },
                    resolveSources = { batch },
                    openInput = { ByteArrayInputStream("ok".toByteArray()) },
                ),
            )
            advanceUntilIdle()

            assertEquals(35, channel.files.size)
            assertEquals("Batch > 32 should issue one raw channel.list()", 1, channel.listCalls.get())
            assertEquals("Batch > 32 should not issue per-file lstat() collision checks", 0, channel.lstatCalls.get())
            assertTrue(
                "Batch upload must not stat unrelated symlinks (statCalls=${channel.statCalls.get()})",
                channel.statCalls.get() <= 35,
            )
        } finally {
            runtimeScope.cancel()
        }
    }

    @Test
    fun overwritePrompt_carriesHostTitleAndNormalizedRemoteDir_andResolvesAfterSftpBrowserClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        val uiScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val openGate = CompletableDeferred<Unit>()
            val channel = FakeSftpChannel(files = mutableMapOf("config.yml" to "old".toByteArray()))
            val manager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )
            val prodHost = host("prod").copy(name = "Prod Server")
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = prodHost,
                openSession = {
                    openGate.await()
                    openFakeSession(dispatcher, runtimeScope, channel)
                },
                scope = uiScope,
                initialPath = "/remote",
                transferManager = manager,
            )

            // User starts a colliding upload on Prod Server and leaves SftpScreen while still "Preparing…".
            browser.uploadSources(
                resolveSources = {
                    listOf(
                        SftpUploadSource(null, "config.yml", 3L),
                        SftpUploadSource(null, "extra.txt", 5L),
                    )
                },
                openInput = { source ->
                    ByteArrayInputStream(if (source.name == "config.yml") "new".toByteArray() else "fresh".toByteArray())
                },
                dir = "/remote/",
            )
            advanceUntilIdle()

            // SftpScreen unmounts (browser.close() + uiScope cancel) before session.existingNames completes.
            browser.close()
            uiScope.cancel()

            openGate.complete(Unit)
            advanceUntilIdle()

            // Prompt must still be emitted on the process-scoped manager with full host/dir identity.
            val prompt = manager.overwritePrompt.value
            assertNotNull("Expected overwrite prompt after SftpBrowser closed", prompt)
            assertEquals("prod", prompt!!.hostId)
            assertEquals("Prod Server", prompt.hostTitle)
            assertEquals("/remote", prompt.remoteDir)
            assertEquals(listOf("config.yml"), prompt.names)
            assertTrue(prompt.canSkip)

            // Root-level UI (MainActivity) answers the prompt even though no SftpScreen is mounted.
            assertTrue(manager.respondToOverwrite(replace = true))
            advanceUntilIdle()

            assertNull(manager.overwritePrompt.value)
            assertNull(manager.transferState.value)
            assertEquals("new", channel.files["config.yml"]?.decodeToString())
            assertEquals("fresh", channel.files["extra.txt"]?.decodeToString())

            // Transfer slot must be clean so a subsequent transfer on another host succeeds.
            val stagingChannel = FakeSftpChannel()
            assertTrue(
                manager.uploadSources(
                    hostId = "staging",
                    hostTitle = "Staging",
                    dir = "/remote",
                    openSession = { openFakeSession(dispatcher, runtimeScope, stagingChannel) },
                    resolveSources = { listOf(SftpUploadSource(null, "next.txt", 2L)) },
                    openInput = { ByteArrayInputStream("ok".toByteArray()) },
                ),
            )
            advanceUntilIdle()
            assertEquals("ok", stagingChannel.files["next.txt"]?.decodeToString())
        } finally {
            uiScope.cancel()
            runtimeScope.cancel()
        }
    }

    @Test
    fun sanitizeSftpUploadName_stripsControlAndBidiChars_andSftpNameProblemRejectsThem() {
        assertEquals("notes[31m.txt", sanitizeSftpUploadName("notes\u001b[31m\r\n.txt", null))
        assertEquals("ab.txt", sanitizeSftpUploadName("a\u007f\u009bb.txt", null))
        assertEquals("invoicefdp.exe", sanitizeSftpUploadName("invoice\u202efdp.exe", null))
        assertEquals("taga.txt", sanitizeSftpUploadName("\ufefftag\u2066a\u2069\u200f.txt", null))
        assertEquals("line.txt", sanitizeSftpUploadName("line\u2028\u2029.txt", null))
        assertEquals("upload", sanitizeSftpUploadName("\u001b\r\n\u202e", null))
        assertEquals("upload", sanitizeSftpUploadName(".\u202e.", null))
        assertEquals("report.pdf", sanitizeSftpUploadName(null, "primary:dir/sub/report\u001b\r\n.pdf"))

        val rejectedNames = listOf(
            "notes\u001b[31m.txt",
            "line1\nline2.txt",
            "line1\rline2.txt",
            "tab\tname.txt",
            "del\u007fname.txt",
            "c1\u009bname.txt",
            "invoice\u202efdp.exe",
            "iso\u2066name\u2069.txt",
            "mark\u200fname.txt",
            "alm\u061cname.txt",
            "bom\ufeffname.txt",
            "sep\u2028name.txt",
            "para\u2029name.txt",
            "sup\uDB40\uDC01name.txt",
        )
        for (bad in rejectedNames) {
            assertNotNull("sftpNameProblem must reject disallowed chars in $bad", sftpNameProblem(bad))
        }
        assertNull(sftpNameProblem("report-2026.txt"))
        assertNull(sftpNameProblem("café 茜色.log"))
    }

    private suspend fun openFakeSession(
        dispatcher: CoroutineDispatcher,
        cleanupScope: CoroutineScope,
        channel: SftpChannelApi,
    ): SftpSession {
        val connector = object : SshConnector {
            override suspend fun acquire(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                options: SshConnectOptions,
            ): SshSessionLease = FakeLease(profile)

            override suspend fun execCommand(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                command: String,
                timeoutMs: Long,
                options: SshConnectOptions,
            ): SshExecResult = error("Not used by SFTP")
        }
        val repo = SftpRepository(connector, dispatcher, cleanupScope) { _, _ -> channel }
        return repo.open(host("web"), FakeLookup(), FakeInteraction())
    }

    private class FakeSftpChannel(
        val files: MutableMap<String, ByteArray> = mutableMapOf(),
        val symlinks: Set<String> = emptySet(),
        private val onRead: (String) -> Unit = {},
        private val onWrite: (String) -> Unit = {},
        private val customReadStream: (() -> InputStream)? = null,
    ) : SftpChannelApi {
        val closed = AtomicBoolean(false)
        val listCalls = AtomicInteger(0)
        val statCalls = AtomicInteger(0)
        val lstatCalls = AtomicInteger(0)

        private val dirAttrs = SftpAttributes(
            isDirectory = true,
            isSymlink = false,
            sizeBytes = 0,
            modifiedEpochSec = 1000,
            permissionsString = "drwxr-xr-x",
            mode = 0x1ed,
            uid = 1000,
            gid = 1000,
        )

        private val symlinkAttrs = SftpAttributes(
            isDirectory = false,
            isSymlink = true,
            sizeBytes = 10,
            modifiedEpochSec = 1000,
            permissionsString = "lrwxrwxrwx",
            mode = 0x1ff,
            uid = 1000,
            gid = 1000,
        )

        private fun fileAttrs(size: Long) = SftpAttributes(
            isDirectory = false,
            isSymlink = false,
            sizeBytes = size,
            modifiedEpochSec = 1000,
            permissionsString = "-rw-r--r--",
            mode = 0x1a4,
            uid = 1000,
            gid = 1000,
        )

        override fun pwd(): String = "/remote"

        override fun list(path: String): List<SftpItem> {
            listCalls.incrementAndGet()
            return listOf(SftpItem(".", dirAttrs), SftpItem("..", dirAttrs)) +
                files.map { (name, bytes) -> SftpItem(name, fileAttrs(bytes.size.toLong())) } +
                symlinks.map { name -> SftpItem(name, symlinkAttrs) }
        }

        override fun stat(path: String): SftpAttributes {
            statCalls.incrementAndGet()
            if (path == "/remote") return dirAttrs
            val name = path.removePrefix("/remote/")
            if (name in symlinks) return fileAttrs(10L)
            val content = files[name] ?: throw FileNotFoundException(path)
            return fileAttrs(content.size.toLong())
        }

        override fun lstat(path: String): SftpAttributes {
            lstatCalls.incrementAndGet()
            if (path == "/remote") return dirAttrs
            val name = path.removePrefix("/remote/")
            if (name in symlinks) return symlinkAttrs
            val content = files[name] ?: throw FileNotFoundException(path)
            return fileAttrs(content.size.toLong())
        }

        override fun realpath(path: String): String = path

        override fun openRead(path: String): InputStream {
            onRead(path)
            customReadStream?.let { return it() }
            val name = path.removePrefix("/remote/")
            val content = files[name] ?: throw FileNotFoundException(path)
            return ByteArrayInputStream(content)
        }

        override fun openWrite(path: String): OutputStream {
            onWrite(path)
            val name = path.removePrefix("/remote/")
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    files[name] = toByteArray()
                }
            }
        }

        override fun mkdir(path: String) {
            // Throw so SftpSession falls back to direct write in tests without staging directories.
            throw IOException("Staging disabled in unit test")
        }

        override fun rename(oldPath: String, newPath: String) {
            val oldName = oldPath.removePrefix("/remote/")
            val newName = newPath.removePrefix("/remote/")
            val content = files.remove(oldName) ?: throw FileNotFoundException(oldPath)
            files[newName] = content
        }

        override fun chmod(path: String, mode: Int) = Unit
        override fun chown(path: String, uid: Int, gid: Int) = Unit
        override fun rm(path: String) {
            files.remove(path.removePrefix("/remote/"))
        }

        override fun rmdir(path: String) = Unit
        override fun close() {
            closed.set(true)
        }
    }
}
