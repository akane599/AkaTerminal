package com.ivarna.akassh.ui.screens

import com.ivarna.akassh.AppScreen
import com.ivarna.akassh.ExternalNavDecision
import com.ivarna.akassh.clearSftpQuickHostIfLocked
import com.ivarna.akassh.decideExternalNavigation
import com.ivarna.akassh.shouldRetainSftpHost
import com.ivarna.akassh.R
import com.ivarna.akassh.core.sftp.RemoteFileEntry
import com.ivarna.akassh.core.sftp.SftpAttributes
import com.ivarna.akassh.core.sftp.SftpChannelApi
import com.ivarna.akassh.core.sftp.SftpItem
import com.ivarna.akassh.core.sftp.SftpOverwritePrompt
import com.ivarna.akassh.core.sftp.SftpRepository
import com.ivarna.akassh.core.sftp.SftpSession
import com.ivarna.akassh.core.sftp.SftpSort
import com.ivarna.akassh.core.sftp.SftpTransferManager
import com.ivarna.akassh.core.sftp.SftpUploadSource
import com.ivarna.akassh.core.sftp.sanitizeSftpUploadName
import com.ivarna.akassh.core.sftp.sftpNameProblem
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
import com.ivarna.akassh.core.vault.VaultData
import com.ivarna.akassh.core.vault.VaultState
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class SftpScreenSecurityTest {

    // CONC-005

    @Test
    fun `upload overwrite prompt does not hold activeSftpTransfers before user confirms`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uiScope = CoroutineScope(dispatcher + SupervisorJob())
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val activeCountDuringWrite = AtomicInteger(-1)
            val channel = RecordingSftpChannel(
                existingNames = mutableSetOf("existing.txt"),
                onWrite = { activeCountDuringWrite.set(activeTransfers.get()) },
            )
            val transferManager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = host("web"),
                openSession = { openFakeSession(dispatcher, channel) },
                scope = uiScope,
                initialPath = "/remote",
                transferManager = transferManager,
            )

            browser.uploadSources(
                resolveSources = { listOf(SftpUploadSource(null, "existing.txt", 4L)) },
                openInput = { ByteArrayInputStream("data".toByteArray()) },
                dir = "/remote",
            )
            advanceUntilIdle()

            val prompt = browser.overwritePrompt.value
            assertNotNull("Expected overwrite confirmation prompt to be shown", prompt)
            assertEquals(
                "activeSftpTransfers must remain 0 while waiting on overwrite confirmation",
                0,
                activeTransfers.get(),
            )

            browser.respondToOverwrite(replace = true)
            advanceUntilIdle()

            assertNull(browser.overwritePrompt.value)
            assertEquals("activeSftpTransfers must be 1 during actual upload I/O", 1, activeCountDuringWrite.get())
            assertEquals("activeSftpTransfers must return to 0 after upload completes", 0, activeTransfers.get())
        } finally {
            uiScope.cancel()
            runtimeScope.cancel()
        }
    }

    @Test
    fun `cancelling during overwrite prompt leaves activeSftpTransfers untouched at zero`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uiScope = CoroutineScope(dispatcher + SupervisorJob())
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val begins = AtomicInteger(0)
            val ends = AtomicInteger(0)
            val channel = RecordingSftpChannel(existingNames = mutableSetOf("existing.txt"))
            val transferManager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { begins.incrementAndGet() },
                endTransfer = { ends.incrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = host("web"),
                openSession = { openFakeSession(dispatcher, channel) },
                scope = uiScope,
                initialPath = "/remote",
                transferManager = transferManager,
            )

            browser.uploadSources(
                resolveSources = { listOf(SftpUploadSource(null, "existing.txt", 4L)) },
                openInput = { ByteArrayInputStream("data".toByteArray()) },
                dir = "/remote",
            )
            advanceUntilIdle()

            assertNotNull(browser.overwritePrompt.value)
            assertEquals(0, begins.get())

            browser.cancelTransfer()
            advanceUntilIdle()

            assertNull(browser.overwritePrompt.value)
            assertEquals(0, begins.get())
            assertEquals(0, ends.get())
        } finally {
            uiScope.cancel()
            runtimeScope.cancel()
        }
    }

    @Test
    fun `skipping colliding files tracks activeSftpTransfers only during upload of remaining files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uiScope = CoroutineScope(dispatcher + SupervisorJob())
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val activeTransfers = AtomicInteger(0)
            val writtenNames = mutableListOf<String>()
            val channel = RecordingSftpChannel(
                existingNames = mutableSetOf("existing.txt"),
                onWrite = { path ->
                    assertEquals(1, activeTransfers.get())
                    writtenNames += path.substringAfterLast('/')
                },
            )
            val transferManager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                beginTransfer = { activeTransfers.incrementAndGet() },
                endTransfer = { activeTransfers.decrementAndGet() },
                elapsedRealtimeMs = { 0L },
            )
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = host("web"),
                openSession = { openFakeSession(dispatcher, channel) },
                scope = uiScope,
                initialPath = "/remote",
                transferManager = transferManager,
            )

            browser.uploadSources(
                resolveSources = {
                    listOf(
                        SftpUploadSource(null, "existing.txt", 4L),
                        SftpUploadSource(null, "fresh.txt", 4L),
                    )
                },
                openInput = { ByteArrayInputStream("data".toByteArray()) },
                dir = "/remote",
            )
            advanceUntilIdle()

            val prompt = browser.overwritePrompt.value
            assertNotNull(prompt)
            assertEquals(0, activeTransfers.get())

            browser.respondToOverwrite(replace = false)
            advanceUntilIdle()

            assertEquals(listOf("fresh.txt"), writtenNames)
            assertEquals(0, activeTransfers.get())
        } finally {
            uiScope.cancel()
            runtimeScope.cancel()
        }
    }

    // SEC-013

    @Test
    fun `sanitizeSftpUploadName strips backslash traversal and rejects NUL bytes`() {
        assertEquals("target.txt", sanitizeSftpUploadName("..\\..\\target.txt", null))
        assertEquals("target.txt", sanitizeSftpUploadName("dir\\sub/..\\target.txt", null))
        assertEquals("target.txt", sanitizeSftpUploadName("dir/sub\\../target.txt", null))
        assertEquals("pwn.txt", sanitizeSftpUploadName(null, "primary:..\\..\\pwn.txt"))
        assertEquals("upload", sanitizeSftpUploadName("foo\\..", null))
        assertEquals("upload", sanitizeSftpUploadName("foo\\.", null))
        assertEquals("upload", sanitizeSftpUploadName("foo\\", null))
        assertEquals("upload", sanitizeSftpUploadName("foo\u0000.txt", null))
        assertEquals("upload", sanitizeSftpUploadName("evil\u0000/safe.txt", null))
        assertEquals("normal-file_1.txt", sanitizeSftpUploadName("normal-file_1.txt", null))
    }

    @Test
    fun `sftpNameProblem rejects backslashes and NUL bytes`() {
        assertNotNull(sftpNameProblem("..\\pwn.txt"))
        assertNotNull(sftpNameProblem("a\\b"))
        assertNotNull(sftpNameProblem("foo\u0000.txt"))
        assertNotNull(sftpNameProblem("a/b"))
        assertNotNull(sftpNameProblem("."))
        assertNotNull(sftpNameProblem(".."))
        assertNotNull(sftpNameProblem("   "))
        assertNull(sftpNameProblem("report-2026.txt"))
    }

    // ARCH-002

    @Test
    fun sftpScreen_usesSharedSafFileHelperWithoutLocalPickOrForwardingShims() {
        val sftpSrc = File("src/main/kotlin/com/ivarna/akassh/ui/screens/SftpScreen.kt").readText()
        assertFalse(
            "SftpScreen must not keep local pick() wrapper duplicating SafFileHelper.launchSafPicker",
            sftpSrc.contains("fun pick("),
        )
        assertFalse(
            "SftpScreen must not keep forwarding shim for sanitizeSftpUploadName",
            sftpSrc.contains("internal fun sanitizeSftpUploadName("),
        )
        assertFalse(
            "SftpScreen must not keep forwarding shim for sftpNameProblem",
            sftpSrc.contains("internal fun sftpNameProblem("),
        )
        assertTrue(
            "SftpScreen must launch SAF pickers through core.utils.SafFileHelper",
            sftpSrc.contains("import com.ivarna.akassh.core.utils.SafFileHelper") &&
                sftpSrc.contains("SafFileHelper.launchSafPicker("),
        )
    }

    // SEC-015

    @Test
    fun `SftpTopBar dropdown menu is suppressed whenever screen is covered by VaultLockScreen`() {
        assertTrue(isSftpTopBarMenuExpanded(isMenuOpen = true, isCovered = false))
        assertFalse(isSftpTopBarMenuExpanded(isMenuOpen = false, isCovered = false))
        assertFalse(isSftpTopBarMenuExpanded(isMenuOpen = true, isCovered = true))
        assertFalse(isSftpTopBarMenuExpanded(isMenuOpen = false, isCovered = true))
    }

    // SEC-012

    @Test
    fun `SAF transfer callbacks require uncovered screen and accessible vault`() {
        assertTrue(canDispatchSafTransfer(isCovered = false, vaultAccessGate = { true }))
        assertFalse(canDispatchSafTransfer(isCovered = true, vaultAccessGate = { true }))
        assertFalse(canDispatchSafTransfer(isCovered = false, vaultAccessGate = { false }))
        assertFalse(canDispatchSafTransfer(isCovered = true, vaultAccessGate = { false }))
    }

    // SEC-006

    @Test
    fun `external intent navigation drops requests during active SFTP transfers and defers while locked`() {
        assertEquals(
            ExternalNavDecision.DROP,
            decideExternalNavigation(
                currentScreen = AppScreen.SFTP,
                target = AppScreen.HOSTS,
                isVaultUnlocked = true,
                isCovered = false,
                activeSftpTransferCount = 1,
            ),
        )
        assertEquals(
            ExternalNavDecision.DROP,
            decideExternalNavigation(
                currentScreen = AppScreen.SFTP,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = true,
                activeSftpTransferCount = 1,
            ),
        )
        assertEquals(
            ExternalNavDecision.DEFER,
            decideExternalNavigation(
                currentScreen = AppScreen.HOSTS,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = false,
                isCovered = false,
                activeSftpTransferCount = 0,
            ),
        )
        assertEquals(
            ExternalNavDecision.DEFER,
            decideExternalNavigation(
                currentScreen = AppScreen.HOSTS,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = true,
                activeSftpTransferCount = 0,
            ),
        )
        assertEquals(
            ExternalNavDecision.NAVIGATE,
            decideExternalNavigation(
                currentScreen = AppScreen.HOSTS,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = false,
                activeSftpTransferCount = 0,
            ),
        )
        assertEquals(
            ExternalNavDecision.NAVIGATE,
            decideExternalNavigation(
                currentScreen = AppScreen.SFTP,
                target = AppScreen.TERMINAL,
                isVaultUnlocked = true,
                isCovered = false,
                activeSftpTransferCount = 0,
            ),
        )
    }

    // DATA-001

    @Test
    fun `cached SFTP HostProfile is cleared when leaving SFTP or when vault locks`() {
        val secretHost = host("prod").copy(password = "s3cr3t", startupCommand = "export TOKEN=xyz")
        val quickHost = MutableStateFlow<HostProfile?>(secretHost)

        assertTrue(shouldRetainSftpHost(AppScreen.SFTP, isVaultUnlocked = true))
        assertFalse(shouldRetainSftpHost(AppScreen.HOSTS, isVaultUnlocked = true))
        assertFalse(shouldRetainSftpHost(AppScreen.TERMINAL, isVaultUnlocked = true))
        assertFalse(shouldRetainSftpHost(AppScreen.SFTP, isVaultUnlocked = false))

        clearSftpQuickHostIfLocked(VaultState.Unlocked(VaultData()), quickHost)
        assertEquals(secretHost, quickHost.value)

        clearSftpQuickHostIfLocked(VaultState.Locked, quickHost)
        assertNull(quickHost.value)

        quickHost.value = secretHost
        clearSftpQuickHostIfLocked(VaultState.Error("corrupt"), quickHost)
        assertNull(quickHost.value)
    }

    // BUG-007

    @Test
    fun previewCopy_capsAtShareLimitChars_andShowsTruncatedToast() {
        val context = FakePrefsContext()
        val copied = mutableListOf<Pair<String, Int>>()
        val toasts = mutableListOf<String>()

        // 512 KiB preview must be capped at TerminalClipboard.SHARE_LIMIT_CHARS (100,000) to avoid Binder overflow.
        val largeText = "a".repeat(512 * 1024)
        val largeResult = copySftpPreviewText(
            context = context,
            text = largeText,
            copyToClipboard = { _, text, res -> copied += text to res },
            showTruncatedToast = { _, msg -> toasts += msg },
        )
        assertTrue("Expected 512 KiB preview copy to be marked truncated", largeResult.wasTruncated)
        assertEquals(TerminalClipboard.SHARE_LIMIT_CHARS, largeResult.copiedText.length)
        assertEquals(largeText.take(TerminalClipboard.SHARE_LIMIT_CHARS), largeResult.copiedText)
        assertEquals(1, copied.size)
        assertEquals(TerminalClipboard.SHARE_LIMIT_CHARS, copied.single().first.length)
        assertEquals(R.string.terminal_copied, copied.single().second)
        assertEquals("Expected truncation toast when preview exceeds Binder share cap", 1, toasts.size)
        assertTrue(toasts.single().contains("download", ignoreCase = true))

        // Exact limit and smaller previews copy verbatim without a truncation toast.
        copied.clear()
        toasts.clear()
        val exactText = "b".repeat(TerminalClipboard.SHARE_LIMIT_CHARS)
        val exactResult = copySftpPreviewText(
            context = context,
            text = exactText,
            copyToClipboard = { _, text, res -> copied += text to res },
            showTruncatedToast = { _, msg -> toasts += msg },
        )
        assertFalse(exactResult.wasTruncated)
        assertEquals(exactText, exactResult.copiedText)
        assertEquals(exactText, copied.single().first)
        assertTrue("No truncation toast expected when within limit", toasts.isEmpty())

        // Surrogate pair straddling the limit must not be split into an unpaired high surrogate.
        copied.clear()
        toasts.clear()
        val emojiAtBoundary = "x".repeat(TerminalClipboard.SHARE_LIMIT_CHARS - 1) + "\uD83D\uDE00tail"
        val surrogateResult = copySftpPreviewText(
            context = context,
            text = emojiAtBoundary,
            copyToClipboard = { _, text, res -> copied += text to res },
            showTruncatedToast = { _, msg -> toasts += msg },
        )
        assertTrue(surrogateResult.wasTruncated)
        assertEquals(TerminalClipboard.SHARE_LIMIT_CHARS - 1, surrogateResult.copiedText.length)
        assertFalse(surrogateResult.copiedText.last().isHighSurrogate())
        assertEquals(1, toasts.size)
    }

    // PERF-006

    @Test
    fun browserSortByAndDeleteChildCount_avoidNetworkRefreshAndPerSymlinkStat() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uiScope = CoroutineScope(dispatcher + SupervisorJob())
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val channel = SymlinkTreeChannel(subdirSymlinkCount = 100)
            val transferManager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = host("web"),
                openSession = { openFakeSession(dispatcher, channel) },
                scope = uiScope,
                initialPath = "/remote",
                transferManager = transferManager,
            )

            browser.connect()
            advanceUntilIdle()
            assertEquals(SftpPhase.Ready, browser.phase)
            assertEquals(listOf("sub", "a-small", "b-large"), browser.entries.map { it.name })

            // Reset counters after initial directory load.
            channel.listCalls.set(0)
            channel.statCalls.set(0)

            // Switching sort order must re-sort in memory with 0 network round-trips.
            browser.sortBy(SftpSort.SIZE)
            advanceUntilIdle()
            assertEquals(listOf("sub", "b-large", "a-small"), browser.entries.map { it.name })
            assertEquals("sortBy(SIZE) must not re-list over SFTP", 0, channel.listCalls.get())
            assertEquals("sortBy(SIZE) must not stat over SFTP", 0, channel.statCalls.get())

            browser.sortBy(SftpSort.MODIFIED)
            advanceUntilIdle()
            assertEquals(listOf("sub", "a-small", "b-large"), browser.entries.map { it.name })
            assertEquals("sortBy(MODIFIED) must not re-list over SFTP", 0, channel.listCalls.get())
            assertEquals("sortBy(MODIFIED) must not stat over SFTP", 0, channel.statCalls.get())

            // Checking non-empty folder child count before recursive delete must not stat symlinks inside it.
            val subEntry = browser.entries.first { it.name == "sub" }
            browser.delete(SftpDeleteRequest(subEntry))
            advanceUntilIdle()

            assertEquals(100, browser.pendingDelete?.childCount)
            assertEquals("Delete child-count check must perform 0 per-symlink stat() calls", 0, channel.statCalls.get())
        } finally {
            uiScope.cancel()
            runtimeScope.cancel()
        }
    }

    @Test
    fun browserLazySymlinkResolution_resolvesUnresolvedEntryOnTapAndNavigatesOrSelects() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uiScope = CoroutineScope(dispatcher + SupervisorJob())
        val runtimeScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val channel = SymlinkTreeChannel(subdirSymlinkCount = 0, rootSymlinkCount = 75)
            val transferManager = SftpTransferManager(
                scope = runtimeScope,
                ioDispatcher = dispatcher,
                elapsedRealtimeMs = { 0L },
            )
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = host("web"),
                openSession = { openFakeSession(dispatcher, channel) },
                scope = uiScope,
                initialPath = "/remote",
                transferManager = transferManager,
            )

            browser.connect()
            advanceUntilIdle()
            assertEquals(SftpPhase.Ready, browser.phase)
            assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS, channel.statCalls.get())

            val fileLink = browser.entries.first { it.name == "link-071" }
            val brokenLink = browser.entries.first { it.name == "link-072" }
            val dirLink = browser.entries.first { it.name == "link-070" }
            assertTrue(browser.isUnresolvedSymlink(fileLink))
            assertTrue(browser.isUnresolvedSymlink(brokenLink))
            assertTrue(browser.isUnresolvedSymlink(dirLink))

            // 1. Tapping an unresolved symlink to a file resolves its real target size via one stat() and selects it.
            val selected = mutableListOf<RemoteFileEntry>()
            browser.onEntryClick(fileLink) { selected += it }
            advanceUntilIdle()

            assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS + 1, channel.statCalls.get())
            assertEquals(1, selected.size)
            assertEquals(900L, selected.single().sizeBytes)
            assertFalse(selected.single().isDirectory)
            assertFalse(browser.isUnresolvedSymlink(selected.single()))

            // Re-tapping the now-resolved symlink performs 0 additional stat() calls.
            browser.onEntryMore(selected.single()) { selected += it }
            advanceUntilIdle()
            assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS + 1, channel.statCalls.get())
            assertEquals(2, selected.size)

            // 2. Tapping an unresolved broken symlink resolves cleanly and opens its action sheet.
            browser.onEntryClick(brokenLink) { selected += it }
            advanceUntilIdle()
            assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS + 2, channel.statCalls.get())
            assertEquals(3, selected.size)
            assertFalse(selected.last().isDirectory)
            assertFalse(browser.isUnresolvedSymlink(selected.last()))

            // 3. Tapping an unresolved symlink to a directory resolves via one stat() and navigates into it.
            browser.onEntryClick(dirLink) { selected += it }
            advanceUntilIdle()
            assertEquals(SftpSession.MAX_EAGER_SYMLINK_STATS + 3, channel.statCalls.get())
            assertEquals("/remote/link-070", browser.path)
            assertEquals(3, selected.size)
        } finally {
            uiScope.cancel()
            runtimeScope.cancel()
        }
    }

    @Test
    fun browserRefreshAfterAChange_keepsTheFolderThatIsBeingOpened() = runTest {
        val channel = SymlinkTreeChannel(subdirSymlinkCount = 0)
        withBrowser(channel) { browser ->
            browser.rename(browser.entries.first { it.name == "a-small" }, "renamed")
            browser.open("/remote/sub")
            advanceUntilIdle()
            assertEquals("/remote/sub", browser.path)

            browser.goBack()
            advanceUntilIdle()
            channel.listCalls.set(0)
            channel.unlistable += "/remote/sub"
            browser.rename(browser.entries.first { it.name == "a-small" }, "renamed")
            browser.open("/remote/sub")
            advanceUntilIdle()
            assertEquals("/remote", browser.path)
            assertEquals("The folder that stays must show the change", 2, channel.listCalls.get())
        }
    }

    @Test
    fun browserBackWhileLoading_staysInTheCurrentFolder() = runTest {
        val channel = SymlinkTreeChannel(subdirSymlinkCount = 0)
        withBrowser(channel) { browser ->
            browser.open("/remote/sub")
            assertTrue("Back must stop the load, not leave the screen", browser.goBack())
            assertFalse(browser.isLoading)
            advanceUntilIdle()
            assertEquals("/remote", browser.path)

            // A folder that was left before Back had shown it is still there to go back to.
            browser.open("/remote/sub")
            advanceUntilIdle()
            browser.goBack()
            browser.open("/remote/sub/deep")
            advanceUntilIdle()
            assertEquals("/remote/sub/deep", browser.path)
            browser.goBack()
            advanceUntilIdle()
            assertEquals("/remote/sub", browser.path)

            // One that is gone doesn't hold up Back for good.
            channel.unlistable += "/remote"
            assertTrue(browser.goBack())
            advanceUntilIdle()
            assertEquals("/remote/sub", browser.path)
            assertFalse(browser.goBack())
        }
    }

    // BUG-006

    @Test
    fun overwritePrompt_formattingIncludesHostTitleAndDir_andPromptIsHoistedToMainActivity() {
        val single = SftpOverwritePrompt(
            hostId = "prod-id",
            hostTitle = "Prod API",
            remoteDir = "/etc/app",
            names = listOf("config.yml"),
            canSkip = false,
        )
        assertEquals("Replace config.yml?", sftpOverwritePromptTitle(single))
        assertEquals("Already on Prod API (/etc/app): config.yml.", sftpOverwritePromptMessage(single))

        val many = SftpOverwritePrompt(
            hostId = "prod-id",
            hostTitle = "Prod API",
            remoteDir = "/var/www",
            names = listOf("a", "b", "c", "d", "e", "f", "g"),
            canSkip = true,
        )
        assertEquals("Replace 7 files?", sftpOverwritePromptTitle(many))
        assertEquals(
            "Already on Prod API (/var/www): a, b, c, d, e and 2 more.",
            sftpOverwritePromptMessage(many),
        )

        val mainSrc = File("src/main/kotlin/com/ivarna/akassh/MainActivity.kt").readText()
        val unlockedBranch = mainSrc.substringAfter("vaultState is VaultState.Unlocked -> ")
        assertTrue(
            "MainActivity must hoist SftpOverwriteDialog inside the unlocked & uncovered branch alongside SshPromptHost",
            unlockedBranch.contains("SftpOverwriteDialog("),
        )

        val sftpSrc = File("src/main/kotlin/com/ivarna/akassh/ui/screens/SftpScreen.kt").readText()
        val browserContent = sftpSrc.substringAfter("private fun SftpBrowserContent(")
            .substringBefore("private fun SftpTopBar(")
        assertFalse(
            "SftpBrowserContent must not duplicate overwrite prompt rendering after hoisting to MainActivity",
            browserContent.contains("overwrite?.let"),
        )
        assertFalse(
            "SftpBrowserContent must not collect overwritePrompt directly after hoisting to MainActivity",
            browserContent.contains("browser.overwritePrompt.collectAsState()"),
        )
    }

    private suspend fun TestScope.withBrowser(channel: SftpChannelApi, block: suspend (SftpBrowser) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        try {
            val browser = SftpBrowser(
                context = FakePrefsContext(),
                host = host("web"),
                openSession = { openFakeSession(dispatcher, channel) },
                scope = scope,
                initialPath = "/remote",
                transferManager = SftpTransferManager(scope, dispatcher, elapsedRealtimeMs = { 0L }),
            )
            browser.connect()
            block(browser)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun openFakeSession(
        dispatcher: CoroutineDispatcher,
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
        val repo = SftpRepository(connector, dispatcher) { _, _ -> channel }
        return repo.open(host("web"), FakeLookup(), FakeInteraction())
    }

    private class RecordingSftpChannel(
        private val existingNames: MutableSet<String>,
        private val onWrite: (String) -> Unit = {},
    ) : SftpChannelApi {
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
        private val fileAttrs = SftpAttributes(
            isDirectory = false,
            isSymlink = false,
            sizeBytes = 10,
            modifiedEpochSec = 1000,
            permissionsString = "-rw-r--r--",
            mode = 0x1a4,
            uid = 1000,
            gid = 1000,
        )

        override fun pwd(): String = "/remote"

        override fun list(path: String): List<SftpItem> =
            listOf(SftpItem(".", dirAttrs), SftpItem("..", dirAttrs)) +
                existingNames.map { SftpItem(it, fileAttrs) }

        override fun stat(path: String): SftpAttributes {
            if (path == "/remote") return dirAttrs
            val name = path.removePrefix("/remote/")
            if (name in existingNames) return fileAttrs
            throw FileNotFoundException(path)
        }

        override fun lstat(path: String): SftpAttributes = stat(path)
        override fun realpath(path: String): String = path
        override fun openRead(path: String): InputStream = ByteArrayInputStream("content".toByteArray())

        override fun openWrite(path: String): OutputStream {
            onWrite(path)
            existingNames += path.removePrefix("/remote/")
            return ByteArrayOutputStream()
        }

        override fun mkdir(path: String) = Unit
        override fun rename(oldPath: String, newPath: String) {
            existingNames.remove(oldPath.removePrefix("/remote/"))
            existingNames += newPath.removePrefix("/remote/")
        }

        override fun chmod(path: String, mode: Int) = Unit
        override fun chown(path: String, uid: Int, gid: Int) = Unit
        override fun rm(path: String) {
            existingNames.remove(path.removePrefix("/remote/"))
        }

        override fun rmdir(path: String) = Unit
        override fun close() = Unit
    }

    private class SymlinkTreeChannel(
        private val subdirSymlinkCount: Int,
        private val rootSymlinkCount: Int = 0,
    ) : SftpChannelApi {
        val listCalls = AtomicInteger(0)
        val statCalls = AtomicInteger(0)
        val unlistable = mutableSetOf<String>()

        private val dirAttrs = SftpAttributes(
            isDirectory = true,
            isSymlink = false,
            sizeBytes = 0,
            modifiedEpochSec = 100,
            permissionsString = "drwxr-xr-x",
        )
        private val smallFileAttrs = SftpAttributes(
            isDirectory = false,
            isSymlink = false,
            sizeBytes = 10,
            modifiedEpochSec = 500,
            permissionsString = "-rw-r--r--",
        )
        private val largeFileAttrs = SftpAttributes(
            isDirectory = false,
            isSymlink = false,
            sizeBytes = 900,
            modifiedEpochSec = 200,
            permissionsString = "-rw-r--r--",
        )
        private val symlinkAttrs = SftpAttributes(
            isDirectory = false,
            isSymlink = true,
            sizeBytes = 8,
            modifiedEpochSec = 50,
            permissionsString = "lrwxrwxrwx",
        )

        override fun pwd(): String = "/remote"

        override fun list(path: String): List<SftpItem> {
            listCalls.incrementAndGet()
            if (path in unlistable) throw IOException("$path: Permission denied")
            return when (path) {
                "/remote" -> listOf(
                    SftpItem(".", dirAttrs),
                    SftpItem("..", dirAttrs),
                    SftpItem("sub", dirAttrs),
                    SftpItem("a-small", smallFileAttrs),
                    SftpItem("b-large", largeFileAttrs),
                ) + (1..rootSymlinkCount).map { SftpItem("link-%03d".format(it), symlinkAttrs) }
                "/remote/sub" -> listOf(SftpItem(".", dirAttrs), SftpItem("..", dirAttrs)) +
                    (1..subdirSymlinkCount).map { SftpItem("child-%03d".format(it), symlinkAttrs) }
                else -> listOf(SftpItem(".", dirAttrs), SftpItem("..", dirAttrs))
            }
        }

        override fun stat(path: String): SftpAttributes {
            statCalls.incrementAndGet()
            return when {
                path == "/remote" || path == "/remote/sub" -> dirAttrs
                path.endsWith("link-070") -> dirAttrs
                path.endsWith("link-071") -> largeFileAttrs
                path.endsWith("link-072") -> throw FileNotFoundException(path)
                path.startsWith("/remote/link-") -> smallFileAttrs
                path.startsWith("/remote/sub/child-") -> smallFileAttrs
                path == "/remote/a-small" -> smallFileAttrs
                path == "/remote/b-large" -> largeFileAttrs
                else -> throw FileNotFoundException(path)
            }
        }

        override fun lstat(path: String): SftpAttributes = when {
            path.startsWith("/remote/link-") || path.startsWith("/remote/sub/child-") -> symlinkAttrs
            else -> stat(path)
        }

        override fun realpath(path: String): String = path
        override fun openRead(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun openWrite(path: String): OutputStream = ByteArrayOutputStream()
        override fun mkdir(path: String) = Unit
        override fun rename(oldPath: String, newPath: String) = Unit
        override fun chmod(path: String, mode: Int) = Unit
        override fun chown(path: String, uid: Int, gid: Int) = Unit
        override fun rm(path: String) = Unit
        override fun rmdir(path: String) = Unit
        override fun close() = Unit
    }

    @Test
    fun errorText_isCleanedUp() {
        val text = IOException("Session expired.\nType your password at \u202Egnp.exe" + "A".repeat(200_000)).readable()
        assertTrue(text, text.startsWith("Session expired.Type your password at gnp.exeAAA"))
        assertEquals(512, text.length)
        assertEquals("IOException", IOException("\n").readable())
    }
}
